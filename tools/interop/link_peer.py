"""Exercise the public Link client with a loopback VM and synthetic data."""

import json
from concurrent.futures import Future
from threading import Thread

from websockets.sync.server import serve


def verify_link(kt):
    from musegadget.noise.envelope import ApplicationResponse, BodyChunk, Header, ResetCode, ServiceFrame
    from musegadget.noise.framing import NoiseFrameDecoder, encode_noise_frames
    from musegadget.noise.noise_xx import NoiseXXResponder
    from musegadget.noise.transport import decode_request_envelope, encode_response_envelope

    from video_peer import VideoPeer
    from chat_peer import ChatPeer
    from avatar_peer import AvatarPeer

    completed = Future()
    video = VideoPeer()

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

            def response(sid, data=b"", end=True, status=200):
                send(ServiceFrame.response(sid, ApplicationResponse(status=status, body=data, end_body=end)))

            def chunk(sid, data, end=False):
                send(ServiceFrame.body_chunk(sid, BodyChunk(data, end)))

            def control(message):
                raw = json.dumps(message).encode()
                chunk(paths["/api/gadget/control"], len(raw).to_bytes(4, "little") + raw)

            sound_cases = {
                "sound.invalid": ("../x", "bad_params"),
                "sound.missing": ("missing", "not_found"),
                "sound.large": ("large", "too_large"),
                "sound.chunk": ("chunk", "too_large"),
                "sound.incomplete": ("incomplete", "download_failed"),
                "sound.empty": ("empty", "empty"),
                "sound.play": ("a b.mp3", None),
                "sound.busy": ("never-requested", "busy"),
            }
            order = iter(sound_cases)

            def play_next():
                key = next(order, None)
                if key:
                    control({"method": "link.invoke", "id": key, "command": "sound.play",
                             "params": {"path": sound_cases[key][0]}})

            avatar = AvatarPeer(send, response)
            chat = ChatPeer(response, chunk)
            paths = {}
            results = set()
            resets = []
            tts = None
            while True:
                raw = decoder.decode(rx.decrypt_with_ad(b"", ws.recv(timeout=8)))
                if raw is None:
                    continue
                frame = decode_request_envelope(raw)
                sid = frame.stream_id
                if frame.kind == "request":
                    req = frame.value
                    path = req.path
                    paths[path] = sid
                    if path == "/api/gadget/control":
                        response(sid, end=False)
                    elif path == "/api/gadget/me":
                        response(sid, b'{"result":{"muse_name":"Test"}}')
                    elif path.startswith("/api/gadget/identity"):
                        avatar.request(sid, req)
                    elif path == "/fs/raw/missing":
                        response(sid, status=404)
                    elif path in ("/fs/raw/large", "/fs/raw/incomplete"):
                        header = "bytes 0-3/524289" if path.endswith("large") else "bytes 0-3/100"
                        send(ServiceFrame.response(sid, ApplicationResponse(status=206, body=b"test", end_body=True,
                             headers=[Header("Content-Range", header)])))
                    elif path == "/fs/raw/chunk":
                        response(sid, data=bytes(524289))
                    elif path == "/fs/raw/empty":
                        response(sid)
                    elif path == "/fs/raw/a%20b.mp3":
                        assert Header("Range", "bytes=0-524287") in req.headers
                        send(ServiceFrame.response(sid, ApplicationResponse(status=206, body=b"test ",
                             headers=[Header("Content-Range", "bytes 0-9/10")])))
                        control({"method": "link.invoke", "id": "downloading", "command": "sound.play",
                                 "params": {"path": "not-downloaded"}})
                    elif path == "/api/voice/tts-stream?message_id=r%201":
                        tts = sid
                    elif path.startswith(("/api/voice/tts-stream?", "/voice/tts-stream?")):
                        chat.tts(sid, path)
                    elif path.startswith("/test/video/"):
                        video.prepare(path.rsplit("/", 1)[1])
                        response(sid)
                    elif path.startswith("/voice/"):
                        if path == "/voice/calls/media-endpoint":
                            result = video.endpoint()
                        elif path == "/voice/calls/join":
                            result = video.admit(json.loads(req.body))
                        else:
                            assert path == "/voice/end-call"
                            result = video.end(json.loads(req.body))
                        if result is not None:
                            response(sid, json.dumps({"ok": True, "result": result}).encode())
                    elif path == "/bad/early":
                        chunk(sid, b"orphan", True)
                    elif path == "/bad/duplicate":
                        response(sid, end=False)
                        response(sid)
                    elif path == "/bad/status":
                        response(sid, status=600)
                    elif path == "/half-close":
                        uploaded = bytearray()
                        ended = False
                    elif path == "/test/ice-state":
                        response(sid, status=200 if video.checking.is_set() else 202)
                    elif path in ("/timeout", "/cancelled"):
                        assert req.verb == "GET"
                    elif path == "/unpair":
                        assert len(video.ended) == 14 and len(video.checked) == 16
                        assert not chat.uploads and chat.attachments == ["file", "file", "image", "image"]
                        assert resets == [paths["/timeout"], paths["/cancelled"]]
                        response(sid)
                        notice = b'{"event":"link.unpaired"}'
                        chunk(paths["/api/gadget/control"], len(notice).to_bytes(4, "little") + notice
                              + (4 * 1024 * 1024 + 1).to_bytes(4, "little"))
                        completed.set_result(True)
                    elif path == "/chat/subscribe":
                        assert req.verb == "POST"
                    elif path == "/chat/stream":
                        chat.post(sid, req)
                    elif path.startswith("/chat/history?"):
                        chat.get_history(sid, req)
                    else:
                        raise AssertionError(path)
                elif frame.kind == "reset" and sid in (paths.get("/timeout"), paths.get("/cancelled")):
                    assert frame.value.code == ResetCode.CANCELLED
                    resets.append(sid)
                elif frame.kind == "body_chunk" and sid == paths.get("/half-close"):
                    assert not ended
                    uploaded.extend(frame.value.data)
                    if frame.value.end_body:
                        assert uploaded == b"one"
                        ended = True
                        response(sid, b"after upload")
                elif frame.kind == "reset" and sid == paths.get("/half-close"):
                    raise AssertionError("fully closed stream must not send a reset")
                elif frame.kind == "body_chunk" and sid in chat.uploads:
                    chat.upload(sid, frame.value)
                elif frame.kind == "body_chunk" and sid == paths.get("/chat/subscribe"):
                    chat.subscribe(sid, frame.value)
                elif frame.kind == "body_chunk" and sid == paths["/api/gadget/control"]:
                    data = frame.value.data
                    assert int.from_bytes(data[:4], "little") == len(data) - 4
                    msg = json.loads(data[4:])
                    if msg["method"] == "link.register":
                        assert msg["params"]["commands_v2"]["test.echo"]["timeout_ms"] == 35000
                        assert msg["params"]["commands_v2"]["sound.play"]["timeout_ms"] == 60000
                        assert "device.health" in msg["params"]["commands_v2"]
                        control({"id": msg["id"], "ok": True})
                        play_next()
                        for command, args in [("test.echo", {"text": "ok", "unknown": 1}), ("device.guide", {}), ("device.health", {}),
                                              ("file.read", {})]:
                            control({"method": "link.invoke", "id": command, "command": command, "params": args})
                    elif msg["method"] == "link.error_report":
                        assert msg["report"]["consecutive_count"] == 1 and "crash" not in results
                        results.add("crash")
                    else:
                        assert msg["method"] == "link.result"
                        cmd = msg["id"]
                        if cmd == "test.echo":
                            assert msg["payload"] == {"text": "ok"}
                        elif cmd == "device.health":
                            assert msg["ok"] and msg["payload"]["version"]
                        elif cmd == "device.guide":
                            assert msg["payload"]["capabilities"]["audio"]
                        elif cmd == "downloading":
                            assert not msg["ok"] and msg["error"]["code"] == "busy"
                            chunk(paths["/fs/raw/a%20b.mp3"], b"audio", True)
                        elif cmd in sound_cases:
                            if cmd == "sound.play":
                                assert msg["payload"] == {"queued": True, "duration_ms": 42,
                                                          "truncated": False, "bytes": 10}
                            else:
                                assert not msg["ok"] and msg["error"]["code"] == sound_cases[cmd][1], msg
                                assert msg["error"]["message"]
                            play_next()
                        else:
                            assert cmd == "file.read" and not msg["ok"]
                        results.add(cmd)
                if tts and len(results) == 6 + len(sound_cases):
                    response(tts, b"MP", False)
                    chunk(tts, b"3", True)
                    tts = None
        except Exception as exc:
            if not completed.done():
                completed.set_exception(exc)

    with serve(peer, "127.0.0.1", 0) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            try:
                actual = kt.call("local_link", {"port": server.socket.getsockname()[1]})
            except Exception:
                if completed.done() and completed.exception() is not None:
                    raise completed.exception()
                raise
            completed.result(timeout=5)
            assert len(video.ended) == 14 and len(video.checked) == 16
            assert actual == {"reply": "答え", "tts": "MP3"}, actual
        finally:
            server.shutdown()
            thread.join(timeout=5)
    print("PASS: avatar retains cached files/revision across six bad transfers and accepts exactly 8 MiB")
    print("PASS: sound.play transfers and typed errors, no second download while preparing or playing")
    print("PASS: chat EOF distinguishes widget-only, commentary-only and unfinished replies from completed or visible answers")
    print("PASS: main chat, 404 creation, concurrent history, empty/failed/stale replies, chunked WAV/image uploads and TTS fallback")
    print("PASS: 16 RTC cases: JOIN identity, admission, ICE race, Opus/SRTP, H.264 failure, RTCP-only loss and cleanup")
    print("PASS: buffered and duplex head validation, retry after cancelled EOF, half-close and response drain")
    print("PASS: timeout/cancel stream resets and unpair preceding a malformed control frame")
    print("PASS: Link registration, crash, guide, commands, sound, chat subscription/history and TTS over Noise")
