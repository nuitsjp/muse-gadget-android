"""Run under Linux with the selected SDK's linux/src on PYTHONPATH. Uses no saved state."""
import asyncio
import json
import logging
import sys
from types import SimpleNamespace
from unittest.mock import patch


async def reference(commit):
    from musegadget import config, link_client, muse_api, service

    from video_peer import verify_official_video
    video_cases = await verify_official_video()
    apps = ["hatch-web", "1", "00123", "0", "-1", "+1", "１２", "1 ", "hatch", "9223372036854775807",
            "9223372036854775808", "00000000000000000001"]
    normalized = []
    for app in apps:
        try:
            normalized.append(link_client.validate_app_id(app))
        except ValueError:
            normalized.append(None)
    attempts = [
        # second, owner, VM, HTTP status, Retry-After
        [0, "old", "a", 429, None], [29, "old", "b", 200, None], [30, "old", "b", 404, None],
        [59, "old", "a", 200, None], [60, "old", "a", 503, None], [89, "old", "a", 200, None],
        [90, "old", "a", 429, None], [209, "old", "a", 200, None], [210, "old", "a", 503, 4000],
        [629, "old", "b", 200, None], [630, "old", "b", 403, None], [1230, "old", "b", 429, 5],
        [1260, "old", "b", 429, None], [1319, "old", "b", 200, None], [1320, "old", "b", 200, None],
        [3809, "old", "a", 200, None], [3810, "old", "a", 200, None], [3811, "new", "a", 401, None],
        [3841, "new", "a", 200, None], [3842, "other", "a", 200, None],
    ]
    delays = []
    backoff = service.Backoff()
    policy = ["fail"] * 8 + ["reset", "auth", "fail", "reset", "fail"]
    for action in policy:
        if action == "reset":
            backoff.reset()
            continue
        if action == "auth":
            backoff.floor = service.AUTH_BACKOFF_MIN_S
        delays.append(int(backoff.next_delay() * 1000))
    sut = service.Service(None, None, guide=None)
    sent = []

    def wake(*unused):
        sent.append(index)
        return muse_api.WakeAnswer(status, retry)

    with (patch.object(config, "pairing_owner", lambda p: p["owner"]),
          patch.object(config, "pairing_is", lambda owner: True),
          patch.object(service, "_wake_jitter", lambda: 0),
          patch.object(service, "time", SimpleNamespace(monotonic=lambda: now)),
          patch.object(muse_api, "wake_vm", wake)):
        for index, (now, owner, vm, status, retry) in enumerate(attempts):
            sut._start_wake({"vm_id": vm}, {"owner": owner, "access_token": "synthetic"}, "https://unused.invalid")
            if sut._wake_task is not None:
                await sut._wake_task
    return {"commit": commit, "video": video_cases, "input": {"apps": apps, "attempts": attempts, "policy": policy},
            "expected": {"apps": normalized, "sent": sent, "delays": delays}}


def verify_linux(kt, commit, path):
    if path:
        ref = json.loads(path.read_text(encoding="utf-8"))
        assert ref["commit"] == commit
    elif sys.platform == "linux":
        ref = asyncio.run(reference(commit))
    else:
        print("SKIP: Linux service comparison needs Linux or --linux-reference")
        return
    assert len(ref["video"]) == 13
    print("PASS: Linux VideoCall over loopback with system libopus (13 cases)")
    result = kt.call("linux_service", ref["input"])
    assert result == ref["expected"], (result, ref["expected"])
    print("PASS: Linux Service reconnect and wake schedules across owners, 429, 503, refusals and canonical app IDs")


if __name__ == "__main__":
    logging.disable(logging.WARNING)
    print(json.dumps(asyncio.run(reference(sys.argv[1]))))
