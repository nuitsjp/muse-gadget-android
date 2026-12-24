"""Synthetic chat sessions exercised by LocalLink.kt over the encrypted loopback transport."""

import base64
import json


class ChatPeer:
    def __init__(self, response, chunk):
        self.response, self.chunk = response, chunk
        self.side = self.subscription = None
        self.sent = []
        self.history = []
        self.quiet = False
        self.legacy = False
        self.attachments = []
        self.uploads = {}
        self.waits = set()

    def subscribe(self, sid, frame):
        data = json.loads(frame.data)
        assert frame.end_body and (not data or list(data) == ["session_id"])
        self.side = side = data.get("session_id")
        self.subscription = sid
        if ((side is None and self.quiet) or side in ("missing", "still-missing") or
                (side == "wait-fresh" and side not in self.waits) or
                (side == "fresh" and side not in self.sent)):
            self.response(sid, status=404)
        elif side == "denied":
            self.response(sid, status=403)
        else:
            self.response(sid, end=False)
            if side == "wait-fresh":
                self.events([("message.assistant", "r", {"display_text": "new"}),
                             ("task.status", None, {"status": "completed"})])
            if side == "fresh":
                self.events([("message.assistant", "first", {"display_text": "first"}),
                             ("task.status", None, {"status": "completed"})])
            if side == "events":
                self.events([("message.assistant", "once", {"display_text": "こんにちは"})], end=True)

    def events(self, rows, end=False):
        data = b"".join(json.dumps({"type": "event", "event": name, "payload": {
            "message_id": mid, "session_id": self.side or "main", **p}}, ensure_ascii=False).encode() + b"\n"
                        for name, mid, p in rows)
        self.chunk(self.subscription, data, end)

    def post(self, sid, req):
        assert req.verb == "POST"
        if not req.end_body:
            assert not req.body and sid not in self.uploads
            self.uploads[sid] = bytearray()
            return
        assert len(req.body) <= 65536, f"oversized inline chat request: {len(req.body)} bytes"
        self.posted(sid, req.body)

    def upload(self, sid, part):
        assert 0 < len(part.data) <= 16384
        self.uploads[sid].extend(part.data)
        if part.end_body:
            data = self.uploads.pop(sid)
            assert len(data) > 65536
            self.posted(sid, data)

    def posted(self, sid, data):
        body = json.loads(data)
        assert body.pop("device_id") == "gadget-123456"
        if body.get("session_id", "").startswith("wait-"):
            self.wait(sid, body)
            return
        if "items" in body:
            self.attachment(sid, body)
            return
        side = self.side
        assert body.pop("session_id", None) == side
        assert body.pop("output_modality") == ("voice" if side == "thread" else "text")
        if body["message"].startswith("eof-"):
            assert side is None
            widget = ("message.assistant", "r", {"display_text": "[[hatch_widget:x]]"})
            completed = ("task.status", None, {"status": "completed"})
            rows = {
                "eof-widget": [widget],
                "eof-commentary": [("message.assistant", "r", {"recipient": "commentary", "display_text": "hidden"})],
                "eof-draft": [("delta.text_append", "r", {"text": "unfinished"}), completed],
                "eof-empty": [widget, completed],
                "eof-no-rows": [completed],
                "eof-visible": [("message.assistant", "r", {"display_text": "answer"})],
            }[body["message"]]
            self.response(sid, b'{"message_id":"note","session_id":"main"}')
            self.events([("message.user", "note", {}), *rows], end=True)
            return
        if body == {"message": "quiet"}:
            assert side is None and not self.quiet
            self.quiet = True
            self.response(sid, b'{"message_id":"u2","session_id":"main"}')
            self.events([("message.user", "u2", {}),
                         ("task.status", None, {"status": "running", "task_id": "live"}),
                         ("message.assistant", "r2", {"display_text": "No terminal status"}),
                         ("agent.status", None, {"activity_code": "idle"})])
            return
        assert body == {"message": {None: "main", "thread": "Hello"}.get(side, side)}
        assert side not in self.sent and side not in ("missing", "denied")
        self.sent.append(side)
        if side is None:
            self.events([("message.assistant", "old", {"display_text": "unrelated"}),
                         ("message.user", "u1", {}), ("delta.message_start", "r1", {}),
                         ("delta.text_append", "r1", {"parent_message_id": "r1", "text": "Four."}),
                         ("delta.message_done", "r1", {}), ("task.status", None, {"status": "completed"})])
            self.response(sid, b'{"result":{"session_id":"main","message_id":"u1"}}')
            return
        ack = json.dumps({"result": {"session_id": side, "message_id": "note", "is_thread": True}}).encode()
        if side == "thread":
            events = [
                ("delta.message_start", {"reply_to_message_id": "note"}),
                ("delta.text_append", {"text": "draft"}),
                ("delta.message_done", {"display_text": "答え"}),
                ("task.status", {"status": "completed", "reply_to_message_id": "note"}),
            ]
            data = b"".join(json.dumps({"type": "event", "event": name, "payload": {
                "message_id": "r 1", "session_id": "thread", **payload}},
                ensure_ascii=False).encode() + b"\n" for name, payload in events)
            cut = data.index("答".encode()) + 1
            self.chunk(self.subscription, data[:cut])
            self.response(sid, ack)
            self.chunk(self.subscription, data[cut:])
            return
        self.response(sid, ack)
        if side in ("failed", "empty", "stale"):
            text = "visible" if side == "stale" else "[[hatch_widget:x]]"
            status = "failed" if side == "failed" else "completed"
            self.events([("message.user", "note", {}), ("message.assistant", "blank", {"display_text": text}),
                         ("task.status", None, {"status": status})])
        else:
            assert side in ("fresh", "still-missing")

    def wait(self, sid, body):
        side = body.get("session_id")
        assert side == self.side and side not in self.waits, body
        self.waits.add(side)
        if side == "wait-unknown":
            return  # No ACK, never resend.
        if side == "wait-refused":
            self.response(sid, status=403)
            return
        if side == "wait-mismatch":
            self.response(sid, b'{"message_id":"u","session_id":"main"}')
            return
        if side == "wait-image":
            assert body["items"][0] == {"type": "text", "text": "caption"}
            assert body["items"][1]["data_base64"] == base64.b64encode(b"PNG").decode()
        if side == "wait-wav":
            assert "output_modality" not in body and body["items"][0]["mime_type"] == "audio/wav"
        ack = json.dumps({"message_id": "u", "session_id": side, "is_thread": True}).encode()
        if side == "wait-fresh":
            self.response(sid, ack)
            return
        if side == "wait-limit":
            self.events([("delta.text_append", "r", {"text": "a"})] * 65)
            return
        rows = [("message.user", "u", {})]
        if side not in ("wait-empty", "wait-failed"):
            rows += [("agent.status", None, {"activity_code": "working", "activity_text": "Thinking",
                                             "parent_message_id": "u"}),
                     ("delta.text_append", "r", {"text": "draft"})]
        if side not in ("wait-closed", "wait-timeout", "wait-empty", "wait-failed"):
            rows += [("message.assistant", "assistant-msg-r", {"display_text": "corrected"}),
                     ("message.assistant", "second", {"display_text": "answer"})]
        if side not in ("wait-closed", "wait-timeout"):
            rows.append(("task.status", None, {"status": "failed" if side == "wait-failed" else "completed"}))
        self.events(rows, end=side == "wait-closed")
        self.response(sid, ack)

    def get_history(self, sid, req):
        side = self.side
        assert req.verb == "GET" and req.path == f"/chat/history?session_id={side}&limit=100"
        assert side in ("fresh", "thread", "stale"), side
        self.history.append(side)
        shared = {"session_id": side, "is_thread": True, "chat_context": {"device_id": "gadget-123456"},
                  "metadata": {"root_message_execution_id": "root"}}
        rows = [{"payload": dict(shared, role="user", message_id="note")}]

        def add(mid, text):
            rows.append({"payload": dict(shared, role="assistant", message_id=mid, status="completed",
                                         display_text_ready=True, display_text=text)})

        if side == "thread":
            add("r 1", "答え [[hatch_widget:x]]")
        elif side == "fresh":
            add("first", "one")
            # Queue more live events before returning a valid but already out-of-date snapshot.
            if self.history.count(side) == 1:
                self.events([("delta.message_start", "late", {}),
                             ("delta.message_done", "late", {"display_text": "late"})])
            elif self.history.count(side) >= 3:
                add("assistant-msg-late", "two")
        self.response(sid, json.dumps({"result": {"chat_events": rows}}).encode())

    def attachment(self, sid, body):
        items = body.pop("items")
        item = items.pop()
        data = base64.b64decode(item.pop("data_base64"), validate=True)
        if not self.attachments:
            assert body == {"message": ""}
            assert data == b"RIFF" and not items
            assert item == {"type": "file", "filename": "voice_note.wav", "mime_type": "audio/wav"}
        elif len(self.attachments) == 1:
            assert body == {"message": "note", "session_id": "s", "output_modality": "voice",
                            "device": "mcu-wearable"}
            assert data == bytes(i % 256 for i in range(2 * 1024 * 1024))
            assert items == [{"type": "text", "text": "note"}]
            assert item == {"type": "file", "filename": "voice_note.wav", "mime_type": "audio/wav"}
        elif len(self.attachments) == 2:
            assert body == {"message": "caption", "session_id": "s", "output_modality": "text"}
            assert data == b"PNG" and items == [{"type": "text", "text": "caption"}]
            assert item == {"type": "image", "mime_type": "image/png", "filename": "note.png"}
        else:
            assert len(self.attachments) == 3 and body == {"message": "", "output_modality": "text"}
            assert not items and item == {"type": "image", "mime_type": "image/jpeg"}
            assert data == bytes(2 * 1024 * 1024)
        self.attachments.append(item["type"])
        self.response(sid, b'{"session_id":"s","is_thread":true,"message_id":"a","reply_to_message_id":"b"}')

    def tts(self, sid, path):
        if path == "/api/voice/tts-stream?message_id=old%2F%3F":
            assert not self.legacy
            self.legacy = True
            self.response(sid, b"not audio", status=404)
        elif path == "/voice/tts-stream?message_id=old%2F%3F":
            assert self.legacy
            self.legacy = False
            self.response(sid, b"legacy")
        else:
            assert path == "/api/voice/tts-stream?message_id=unavailable"
            self.response(sid, status=503)
