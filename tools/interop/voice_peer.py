"""Run RealtimeVoiceCall against a loopback Noise responder."""
import asyncio
import base64
import json
from concurrent.futures import Future
from datetime import datetime
from threading import Thread

from websockets.sync.server import serve


def verify_voice(kt):
    from musegadget.noise.envelope import ApplicationResponse, BodyChunk, ServiceFrame
    from musegadget.noise.framing import NoiseFrameDecoder, encode_noise_frames
    from musegadget.noise.noise_xx import NoiseXXResponder
    from musegadget.noise.transport import decode_request_envelope, encode_response_envelope

    names = """assigned main side missing wrong blank wrong-type bad-session wrong-call duplicate
               truncated flush-observer ready-observer bad-hold no-hold number-hold bad-kind bad-error
               early-sound early-stop keepalive advisory fatal stop stop-tail bad-ack no-ack original
               cancel drain timeout overall idle no-speech sink-failure held finite threshold replies new-owner""".split()
    cases = [{"name": n, **({"thread": "side-α"} if n in ("side", "missing", "wrong", "bad-ack") else {})}
             for n in names]
    open_cases = {"cancel", "drain", "timeout", "overall", "idle", "no-speech", "held", "finite", "threshold"}
    inputs = {name: [] for name in open_cases}
    by_name = {}
    reference = asyncio.run(reference_calls(cases, open_cases))
    completed = Future()
    calls, ends, offers, half_closed = {}, {}, set(), set()

    def peer(ws):
        try:
            handshake = NoiseXXResponder()
            handshake.initialize()
            ws.send(handshake.read_message1_and_write_message2(ws.recv(timeout=5)))
            handshake.read_message3(ws.recv(timeout=5))
            tx, rx = handshake.split()
            decoder = NoiseFrameDecoder()

            def send(frame):
                for piece in encode_noise_frames(encode_response_envelope(frame)):
                    ws.send(tx.encrypt_with_ad(b"", piece))

            def reply(sid, data, end=True):
                send(ServiceFrame.response(sid, ApplicationResponse(status=200, body=data, end_body=end)))

            streams, paths = {}, {}
            for record in ws:
                raw = decoder.decode(rx.decrypt_with_ad(b"", record))
                if raw is None:
                    continue
                f = decode_request_envelope(raw)
                sid = f.stream_id
                if f.kind == "request":
                    paths[sid] = f.value.path
                    if f.value.path.startswith("/release-"):
                        name = f.value.path.removeprefix("/release-")
                        assert not inputs[name]
                        send(ServiceFrame.body_chunk(by_name[name], BodyChunk(line(hold(False)), False)))
                        reply(sid, b"{}")
                        continue
                    if f.value.path != "/voice/end-call":
                        continue
                    body = json.loads(f.value.body)
                    name = calls[body["call_id"]]["device_id"]
                    assert name not in ends, name
                    ends[name] = body
                    assert datetime.fromisoformat(body["call_ended_at"]) > datetime.fromisoformat(body["call_started_at"])
                    if name != "no-ack":
                        reply(sid, json.dumps(ack(name)).encode())
                    if name in open_cases - {"drain", "held", "finite", "threshold"}:
                        send(ServiceFrame.body_chunk(by_name[name], BodyChunk(b"", True)))
                if f.kind != "body_chunk":
                    continue
                if f.value.end_body:
                    half_closed.add(streams[sid])
                if not f.value.data:
                    continue
                event = json.loads(f.value.data)
                if event["type"] == "hatch.voice.call.start":
                    cid = event["call_id"]
                    name = streams[sid] = event["device_id"]
                    assert cid not in calls and paths[sid] == "/voice/realtime?call_id=" + cid
                    calls[cid] = event
                    by_name[name] = sid
                    data = records(name, cid)
                    split = data.index(b"\xce") + 1 if b"\xce" in data else min(1, len(data))
                    reply(sid, data[:split], False)
                    if data:
                        send(ServiceFrame.body_chunk(sid, BodyChunk(data[split:], name not in open_cases)))
                elif event["type"] == "hatch.voice.capability.offer":
                    assert event["end_call_stop"] == 1
                    offers.add(streams[sid])
                elif event["type"] == "input_audio_buffer.append":
                    name = streams[sid]
                    if name in inputs:
                        audio = base64.b64decode(event["audio"], validate=True)
                        assert 0 < len(audio) <= 1920 and type(event["send_timestamp_ms"]) is int
                        inputs[name].append(audio)
                        if name in ("held", "finite", "threshold") and not any(audio) and (
                                name != "threshold" or len(inputs[name]) == 5):
                            send(ServiceFrame.body_chunk(sid, BodyChunk(b"", True)))
            completed.set_result(None)
        except BaseException as error:
            completed.set_exception(error)

    with serve(peer, "127.0.0.1", 0) as server:
        Thread(target=server.serve_forever, daemon=True).start()
        actual = kt.call("local_voice", {"port": server.socket.getsockname()[1], "cases": cases})
        completed.result(timeout=5)
    assert len(calls) == len(cases) and offers == set(names), (offers, actual)
    assert set(ends) == set(names) - {"new-owner"}, ends.keys()
    starts = {start["device_id"]: start for start in calls.values()}
    for spec in cases:
        name = spec["name"]
        res, start = actual[name], starts[name]
        assert start.get("thread_id") == spec.get("thread"), start
        assert start["call_media_type"] == "audio" and start["proactive_greeting_enabled"] is False
        if name == "side":
            assert "screen" not in start and start["device"] == "test-1" and start["timezone"] == "Asia/Tokyo"
        else:
            assert start["screen"] is False and "device" not in start and "timezone" not in start
        assert res["flushes"] >= 1, (name, res)
        if name in reference:
            expected = reference[name]
            assert res.get("reason") == expected["reason"], (name, res, expected)
            assert res.get("session") == expected["session"], (name, res, expected)
            assert res.get("thread") == expected["thread"], (name, res, expected)
            assert res["errors"] == expected["errors"], (name, res, expected)
            assert res["output"] == expected["output"], (name, res, expected)
            assert ends[name].get("thread_id") == expected["thread"], (name, ends[name])
            assert (expected["reason"] is None) == ("error" in res), (name, res)
        failed = name in ("bad-ack", "no-ack", "original", "new-owner")
        assert res["ack"] == (not failed), (name, res)
        assert res["drain"] == (name == "drain"), (name, res)
        if failed:
            assert "error" in res and "cleanup" in res and name not in half_closed, (name, res)
            if name != "new-owner":
                assert res["retry"] == ends[name], (name, res)
            else:
                assert "retry" not in res, res
        else:
            assert name in half_closed and "retry" not in res, (name, res)
        if name in ("wrong", "missing", "blank", "wrong-type", "bad-session", "wrong-call", "early-sound", "early-stop"):
            assert "Ready" not in res["events"], (name, res)
    assert "observer" in actual["ready-observer"]["error"]
    assert "observer" in actual["flush-observer"]["cleanup"]
    assert "NDJSON" in actual["flush-observer"]["error"]
    assert "sink" in actual["sink-failure"]["error"]
    assert "hold" in actual["original"]["error"]
    assert "user cancel" in actual["cancel"]["error"]
    assert "timed out" in actual["timeout"]["error"], actual["timeout"]
    assert actual["overall"]["reason"] == "overall_timeout"
    assert actual["idle"]["reason"] == "idle_timeout"
    assert actual["no-speech"]["reason"] == "no_speech"
    assert actual["threshold"]["muted"] == actual["threshold"]["sent"] == 4 * 960
    assert all(not any(frame) for frame in inputs["threshold"])
    assert [frame[0] for frame in inputs["held"] if any(frame)] == [4], actual["held"]
    assert [frame[0] for frame in inputs["finite"] if any(frame)] == [1, 2, 3, 4], actual["finite"]
    assert actual["replies"]["events"] == [
        "Ready", "ResponseStarted(responseId=r1)", "WorkingChanged(working=true)",
        "TranscriptDelta(responseId=r1, text=hello)", "audio:r1:0", "ResponseDone(responseId=r1, status=completed)",
        "ResponseStarted(responseId=r2)", "audio:r1:1", "WorkingChanged(working=false)",
    ], actual["replies"]
    print(f"PASS: {len(cases)} voice calls over Noise, {len(reference)} also ran through Python VoiceCall.run")


def line(event):
    return json.dumps(event, ensure_ascii=False).encode() + b"\n"


def ack(name):
    return {"ok": True, "result": {"ok": "true" if name in ("original", "bad-ack") else True}}


def hold(value):
    return {"type": "hatch.voice.switch_input_hold", "held": value}


def records(name, cid):
    if name in ("timeout", "overall"):
        return b""
    ready = dict(type="hatch.voice.session", call_id=cid, session_id="voice-session")
    if name in ("side", "assigned", "bad-ack", "wrong", "blank", "wrong-type"):
        ready["thread_id"] = {"wrong": "other", "blank": " ", "wrong-type": 42}.get(name, "side-α")
    if name == "bad-session":
        ready["session_id"] = 42
    if name == "wrong-call":
        ready["call_id"] = "foreign"
    stop = dict(type="conversation.item.added", item=dict(type="session_control", name=" stop ", call_id="control"))
    sound = dict(type="continuous_audio_video.delta", response_id="provider", audio_delta={"audio_frames": "AAI="})
    if name == "replies":
        return b"".join(map(line, [
            ready, dict(type="input_audio_buffer.speech_started", item_id="in"),
            dict(type="response.created", response=dict(id="r1")),
            dict(type="response.output_audio_transcript.delta", delta="hello"), sound,
            dict(type="hatch.voice.turn_started", submission_message_id="a", item_id="in"),
            dict(type="response.done", response=dict(id="r1", status="completed")),
            dict(type="response.created", response=dict(id="r2")), sound,
            dict(type="hatch.voice.turn_settled", response_message_id="a", async_handoffs_pending=0),
        ]))
    first = {"early-stop": stop, "early-sound": sound,
             "keepalive": dict(type="response.audio.delta", delta="AAA="),
             "held": hold(True), "finite": hold(True)}
    last = {"duplicate": ready, "bad-hold": hold("false"), "original": hold("true"),
            "number-hold": hold(1), "no-hold": {"type": hold(True)["type"]},
            "bad-kind": {"type": 3}, "bad-error": {"type": "error"},
            "advisory": dict(type="error", error={"code": "backend_error"}),
            "fatal": dict(type="error", error={"code": "session_dead"}),
            "stop": stop, "stop-tail": stop, "flush-observer": sound}
    data = (line(first[name]) if name in first else b"") + line(ready)
    if name in last:
        data += line(last[name])
    if name in ("truncated", "flush-observer", "stop-tail"):
        data += b'{"type":"truncated'
    return data


async def reference_calls(cases, open_cases):
    """Use exactly the same response records with the upstream public call."""
    from musegadget.voice_call import VoiceCall

    class Peer:
        async def stream_request(self, *args, **kwargs):
            return self

        async def send_body(self, data, check=None, **kwargs):
            if check is not None:
                check()
            if json.loads(data)["type"] == "hatch.voice.call.start":
                self.start = json.loads(data)

        async def wait_response(self):
            pass

        async def __aiter__(self):
            if not hasattr(self, "end"):
                yield records(self.start["device_id"], self.start["call_id"])

        async def request(self, method, path, body, **kwargs):
            self.end = json.loads(body)
            return {"ok": True, "response": ack(self.start["device_id"])}

        async def half_close(self):
            pass

        async def aclose(self):
            pass

    class Sink:
        def write(self, data):
            output.append(base64.b64encode(data).decode())
            return 0

        def flush(self):
            return 0

    async def empty():
        for item in ():
            yield item

    results = {}
    for spec in cases:
        name = spec["name"]
        if name in open_cases or name in ("no-ack", "ready-observer", "flush-observer", "sink-failure", "new-owner"):
            continue
        peer = Peer()
        output = []
        call = VoiceCall(peer, device_id=name, thread_id=spec.get("thread"), on_event=lambda event: None)
        try:
            reason = await call.run(empty(), Sink())
        except (ConnectionError, ValueError):
            reason = None
        assert peer.end.get("thread_id") == call.thread_id and peer.end["call_id"] == peer.start["call_id"]
        results[name] = dict(reason=reason, session=call.session_id, thread=call.thread_id,
                             errors=call.advisory_error_count, output=output)
    return results
