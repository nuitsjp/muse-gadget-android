"""Run under Linux with the selected SDK's linux/src on PYTHONPATH. Uses no saved state."""
import asyncio
import json
import logging
import sys
from types import SimpleNamespace
from unittest.mock import patch


def live_chat():
    from musegadget.terminal_chat import LiveReplies, LiveUsers

    def event(name, mid, seq, **fields):
        return {"type": "event", "event": name, "seq": seq, "payload": {"message_id": mid, **fields}}

    steps = [
        event("message.user", "other", 1001, session_id="elsewhere", display_text="other"),
        event("message.user", "web", 101, content="Hello\x1b"),
        event("message.user", "web", 102, content="repeat"),
        {"type": "begin"},
        event("message.user", "local", 103, text="same"),
        event("message.user", "phone", 104, display_text="same"),
        event("message.user", "alias", 105, text="same"),
        event("message.user", "missing", 106, display_text_ready=False, content="draft"),
        {"type": "finish", "ack": "local", "alias": "alias"},
        event("message.user", "missing", 107, content="final"),
        event("message.user", "late", 100, text="out of order"),
        event("delta.message_start", "r", 45, parent_message_id="phone"),
        event("delta.text_append", "r", 46, text="partial"),
        event("delta.text_append", "r", 46, text="repeat"),
        event("message.assistant", "s", 5, content="row"),
        event("delta.message_done", "r", 47, content="answer"),
        event("message.assistant", "assistant-msg-r", 6, display_text="corrected"),
        event("message.assistant", "r", 7, display_text=""),
        event("delta.message_done", "r", 48, content="stale"),
        event("message.assistant", "s", 8, display_text_ready=False, content="draft"),
        {"type": "begin"}, event("message.user", "tablet", 109, content="other"), {"type": "finish"},
    ]
    users, replies = LiveUsers("chat"), LiveReplies("chat")
    states = []
    for step in steps:
        shown = []
        if step["type"] == "begin":
            users.sending = True
        elif step["type"] == "finish":
            receipt = {"message_id": step["ack"], "reply_to_message_id": step["alias"]} if "ack" in step else None
            shown = users.finish_send(receipt)
        else:
            shown = users.feed(step)
            replies.feed(step)
        states.append({"users": shown, "replies": [[r.message_id, r.text, r.streamed, r.done]
                                                     for r in replies.messages.values()]})
    return {"steps": steps, "states": states}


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
    return {"commit": commit, "video": video_cases, "live": live_chat(), "input": {"apps": apps, "attempts": attempts, "policy": policy},
            "expected": {"apps": normalized, "sent": sent, "delays": delays}}


def verify_linux(kt, commit, path):
    if path:
        ref = json.loads(path.read_text(encoding="utf-8"))
        assert ref["commit"] == commit
    elif sys.platform == "linux":
        ref = asyncio.run(reference(commit))
    else:
        print("SKIP: service, live chat and official video comparisons need Linux or --linux-reference")
        return
    live = ref["live"]
    actual = kt.call("live", {"steps": live["steps"]})["states"]
    for i, (got, want) in enumerate(zip(actual, live["states"], strict=True)):
        assert got == want, (i, got, want)
    print(f"PASS: Linux LiveUsers and LiveReplies ({len(actual)} subscription steps)")
    assert len(ref["video"]) == 13
    print("PASS: Linux VideoCall over loopback with system libopus (13 cases)")
    result = kt.call("linux_service", ref["input"])
    assert result == ref["expected"], (result, ref["expected"])
    print("PASS: Linux Service reconnect and wake schedules across owners, 429, 503, refusals and canonical app IDs")


if __name__ == "__main__":
    logging.disable(logging.WARNING)
    print(json.dumps(asyncio.run(reference(sys.argv[1]))))
