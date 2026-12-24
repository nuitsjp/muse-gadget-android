"""Range-response fixtures for the cache test in LocalAvatar.kt."""
import json


class AvatarPeer:
    def __init__(self, send, response):
        self.send = send
        self.response = response
        self.rev = 0
        self.pending = True

    def request(self, sid, req):
        from musegadget.noise.envelope import ApplicationResponse, Header, ServiceFrame

        assert req.verb == "GET"
        identity = "/api/gadget/identity"
        if req.path == identity:
            self.rev += 1
            url = f"{identity}/avatar?id={self.rev}"
            result = {"updated_ms": self.rev, "avatar": {"video_variants": {"idle": {"light": url}}}}
            if self.rev >= 9:
                image = "picture" if self.rev < 11 else "replacement"
                result["avatar"] = {
                    "image": {"light": f"{identity}/avatar?id=light", "dark": f"{identity}/avatar?id={image}"},
                    "still_renditions": {"sizes": [1024, 64, 512, 256], "formats": ["webp", "png"]},
                    "video_variants": {k: {"dark": f"{identity}/avatar?id={k}"}
                                       for k in ("idle", "waking", "working")},
                }
                if self.rev == 12:
                    result["avatar"].pop("image")
                    result["avatar"]["video_variants"].pop("working")
                if self.rev == 13:
                    result["avatar"]["image"] = {"light": "https://unused.invalid/x"}
            self.response(sid, json.dumps({"ok": True, "result": result}).encode())
            return
        if self.rev >= 9:
            key = req.path.removeprefix(f"{identity}/avatar?id=")
            name = key.split("&", 1)[0]
            assert name in ("picture", "replacement", "idle", "waking", "working"), key
            if name in ("picture", "replacement"):
                assert key == f"{name}&size=512&format=webp"
            tag = f'"{name}"'
            status = 200
            fields = [Header("ETag", tag)]
            body = name.encode()
            condition = [h.value for h in req.headers if h.key == "If-None-Match"]
            if self.rev == 9 and name == "picture" and self.pending:
                self.pending = False
                status, body, fields = 202, b"", [Header("Retry-After", "1")]
            elif self.rev == 11 and name == "working":
                status, body = 206, b"incomplete"
                fields.append(Header("Content-Range", "bytes 0-30/31"))
            elif self.rev > 9 and name != "replacement":
                assert condition == [tag], (key, condition)
                status, body = 304, b""
            else:
                assert not condition
            self.send(ServiceFrame.response(sid, ApplicationResponse(status=status, body=body, headers=fields, end_body=True)))
            return
        assert req.path == f"{identity}/avatar?id={self.rev}"
        asked, = [h.value for h in req.headers if h.key == "Range"]
        start, end = map(int, asked.removeprefix("bytes=").split("-"))
        assert end - start < 262144 and end < 8388608
        if self.rev == 1:
            self.response(sid, b"original")
            return
        total = {2: 8388609, 3: 7, 4: 6, 5: 7, 6: 290000, 7: 290000, 8: 8388608}[self.rev]
        if self.rev == 6 and start:
            total += 1
        end = min(end, total - 1)
        body = bytes([1 + start // 262144]) * (end - start + 1)
        tag = '"changed"' if self.rev == 7 and start else '"original"'
        headers = [Header("ETag", tag)]
        if self.rev != 4:
            first = 1 if self.rev == 5 else start
            headers.append(Header("Content-Range", f"bytes {first}-{end}/{total}"))
        if self.rev == 3:
            body = body[:-1]
        self.send(ServiceFrame.response(sid, ApplicationResponse(status=206, body=body, headers=headers, end_body=True)))
