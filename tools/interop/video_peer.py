"""Loopback media endpoint for the synthetic Link client. No camera or microphone."""
import base64
import errno
import hashlib
import hmac
import random
import select
import socket
import struct
import time
from concurrent.futures import Future
from threading import Event, Thread

from musegadget.rtc import join, rtp, srtp, stun


class VideoPeer:
    def __init__(self):
        self.ended = set()
        self.checked = set()
        self.call = None

    def prepare(self, name):
        assert self.call is None and name not in self.checked
        self.case = name
        self.checking = Event()
        self.checked.add(name)
        self.side = None if name in ("user_hangup", "cancel") else "side-映像"
        self.udp = self.tcp = None

    def endpoint(self):
        if self.case == "bad_endpoint":
            return {"host": "127.0.0.1", "port": "8080", "vip_type": "HATCH"}
        if self.case == "endpoint_timeout":
            return None
        if self.case == "race":
            # Windows can reserve different port ranges for UDP and TCP. Keep both
            # sockets bound to the same loopback port throughout the ICE race.
            for attempt in range(16):
                self.tcp = socket.socket()
                self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                port = random.randrange(49152, 65536)
                try:
                    self.tcp.bind(("127.0.0.1", port))
                    self.udp.bind(("127.0.0.1", port))
                    break
                except OSError as exc:
                    self.tcp.close()
                    self.udp.close()
                    if attempt == 15 or exc.errno not in (errno.EACCES, errno.EADDRINUSE):
                        raise
            self.tcp.listen()
        elif self.case in ("user_hangup", "cancel", "ice_cancel", "ice_timeout"):
            self.tcp = socket.socket()
            self.tcp.bind(("127.0.0.1", 0))
            self.tcp.listen()
            port = self.tcp.getsockname()[1]
        else:
            self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self.udp.bind(("127.0.0.1", 0))
            port = self.udp.getsockname()[1]
        return {"host": "127.0.0.1", "port": port, "vip_type": "HATCH", "enable_media_to_cosmos": True}

    def admit(self, request):
        assert request["call_media_type"] == "video" and request["enable_media_to_cosmos"] is True
        assert request.get("thread_id") == self.side and ("thread_id" in request) == bool(self.side)
        self.call = request["call_id"]
        r = join._Reader(base64.b64decode(request["payload_b64"]))
        r.struct()
        offer = r.struct()[1]
        assert offer[16] == join.session_params(self.side)
        self.done = Future()
        self.hangup = Event()
        if self.case in ("join_timeout", "bad_join"):
            self.udp.close()
            self.done.set_result(True)
            return None if self.case == "join_timeout" else {"payload_b64": 123}
        w = join._Writer()
        w.begin(2)
        w.binary(1, offer[2])
        w.binary(2, "127.0.0.1")
        w.end()
        answer = b"\0" + bytes(w.out) + b"\0"
        Thread(target=self._media, args=(offer[3],), daemon=True).start()
        return {"payload_b64": base64.b64encode(answer).decode()}

    def _media(self, credentials):
        session = srtp.SrtpSession(base64.b64decode(credentials[1]))
        conn = inp = None
        tcp, udp = self.tcp, self.udp
        checks = {}
        nominated = set()
        audio = []
        last_report = 0
        bye = bytes.fromhex("81cb0001000000c9")

        def response(packet):
            header = struct.pack("!HHI", stun.BINDING_SUCCESS, 24, stun.MAGIC) + packet[8:20]
            return header + stun._attr(stun.MESSAGE_INTEGRITY, hmac.new(credentials[3], header, hashlib.sha1).digest())

        def send(sock, data):
            if sock is self.udp:
                sock.sendto(data, addr)
            else:
                sock.sendall(len(data).to_bytes(2, "big") + data)

        try:
            sockets = [s for s in (self.tcp, self.udp) if s]
            deadline = time.monotonic() + 5
            while not self.hangup.is_set():
                assert time.monotonic() < deadline, f"No end-call for {self.case}"
                if self.case == "bye" and self.udp in sockets and nominated and time.monotonic() - last_report > 0.03:
                    send(self.udp, session.protect_rtcp(bye))
                    last_report = time.monotonic()
                if not sockets:
                    self.hangup.wait(0.02)
                    continue
                for sock in select.select(sockets, [], [], 0.02)[0]:
                    if sock is self.tcp:
                        conn, _ = sock.accept()
                        conn.settimeout(2)
                        inp = conn.makefile("rb", buffering=0)
                        sockets.remove(sock)
                        sockets.append(conn)
                        continue
                    if sock is self.udp:
                        try:
                            packet, addr = sock.recvfrom(4096)
                        except ConnectionResetError:
                            # Windows reports a late reply to the caller's closed UDP port here.
                            if not nominated and not checks:
                                raise
                            sockets.remove(sock)
                            continue
                    else:
                        def read_exact(n):
                            data = bytearray()
                            while len(data) < n:
                                try:
                                    piece = inp.read(n - len(data))
                                except ConnectionResetError:
                                    return b""
                                if not piece:
                                    return b""
                                data.extend(piece)
                            return bytes(data)
                        packet = read_exact(int.from_bytes(read_exact(2), "big"))
                        if not packet:
                            sockets.remove(conn)
                            continue
                    if stun.is_stun(packet):
                        self.checking.set()
                        if self.case in ("ice_cancel", "ice_timeout"):
                            continue
                        if self.case == "race" and len(checks) < 2:
                            checks[sock] = packet
                            if len(checks) == 2:
                                for path, probe in checks.items():
                                    send(path, response(probe))
                            continue
                        if stun._attr(stun.USE_CANDIDATE, b"") not in packet[20:]:
                            send(sock, response(packet))
                            continue
                        nominated.add(sock)
                        if self.case in ("media", "live_error", "finite_error"):
                            for index in range(2):
                                unit = rtp.build_rtp(127, index, index * 3600, 201, b"\x65\x01\x02", True)
                                send(sock, session.protect_rtp(unit))
                            # Short Opus silence, out-of-order audio and a bad packet exercise separate counters.
                            for index in (1, 3, 2, 4):
                                opus = rtp.build_rtp(111, index, index * 960, 200, b"\xf8\xff\xfe")
                                send(sock, session.protect_rtp(opus))
                            send(sock, opus + bytes(10))
                    elif not rtp.is_rtcp(packet):
                        incoming = rtp.parse_rtp(session.unprotect_rtp(packet))
                        assert incoming.ssrc == 100 and incoming.payload_type == 111 and incoming.payload
                        if audio:
                            assert incoming.seq == (audio[-1].seq + 1) % 65536
                            assert incoming.timestamp == (audio[-1].timestamp + 960) % (2**32)
                        audio.append(incoming)
            if self.case == "race":
                assert len(checks) == 2 and len(nominated) == 1
            if self.case == "media":
                assert len(audio) >= 4, len(audio)
            if self.case == "bye":
                assert last_report > 0
            self.done.set_result(True)
        except Exception as exc:
            self.done.set_exception(exc)
        finally:
            for resource in (inp, conn, tcp, udp):
                if resource:
                    resource.close()

    def end(self, request):
        assert request["call_id"] == self.call and self.call not in self.ended
        assert request.get("thread_id") == self.side and ("thread_id" in request) == bool(self.side)
        assert request["call_started_at"] < request["call_ended_at"]
        self.hangup.set()
        self.done.result(timeout=5)
        self.ended.add(self.call)
        self.call = None
        return {"ok": "true" if self.case == "bad_ack" else True}


async def verify_official_video():
    """Repeat the wire and failure cases using the Linux VideoCall and system libopus."""
    import asyncio
    import json
    from musegadget.video_call import VideoCall

    peer = VideoPeer()
    cases = ["bye", "idle_timeout", "media", "race", "join_timeout", "ice_timeout", "bad_ack",
             "bad_join", "bad_endpoint", "endpoint_timeout", "overall_timeout", "live_error", "finite_error"]

    class Session:
        async def request(self, verb, path, body=None, **kwargs):
            if path == "/voice/calls/media-endpoint":
                result = peer.endpoint()
            elif path == "/voice/calls/join":
                result = peer.admit(json.loads(body))
            else:
                assert path == "/voice/end-call"
                result = await asyncio.to_thread(peer.end, json.loads(body))
            if result is None:
                await asyncio.Future()
            return {"ok": True, "status": 200, "response": {"ok": True, "result": result}}

    class Sink:
        def __init__(self):
            self.units = self.writes = 0

        def write_unit(self, unit):
            self.units += 1
            if case == "media":
                raise OSError("display")

        def write(self, pcm):
            self.writes += 1
            if case.endswith("_error"):
                raise OSError("output")

        def flush(self):
            pass

    async def frames():
        if case == "media":
            yield bytes([5]) * 982
        else:
            await asyncio.Future()

    for case in cases:
        peer.prepare(case)
        sink = Sink()
        call = VideoCall(Session(), device_id="synthetic", video_output=sink, thread_id=peer.side,
                         ready_timeout=0.4 if case in ("ice_timeout", "join_timeout") else 3,
                         overall_timeout=0.5 if case in ("endpoint_timeout", "overall_timeout") else 5,
                         media_timeout=0.3 if case == "bye" else 3,
                         idle_timeout=0.35 if case in ("idle_timeout", "media", "race", "live_error", "bad_ack") else 5)
        try:
            reason = await call.run(frames(), sink, realtime_input=case == "live_error")
        except TimeoutError:
            assert case in ("join_timeout", "ice_timeout", "endpoint_timeout"), case
        except OSError:
            assert case in ("bad_ack", "bad_endpoint", "bad_join", "finite_error"), case
        else:
            if case == "bye":
                assert reason == "media_lost" and call.media.stats.rtcp > 1
            elif case == "overall_timeout":
                assert reason == case
            else:
                assert case in ("idle_timeout", "media", "race", "live_error") and reason == "idle_timeout", case
        if case == "media":
            stats = call.media.stats
            assert call.video_stopped and sink.units == 1 and sink.writes == 3, (stats, sink.writes)
            assert stats.rtp_audio == 4 and stats.rtp_video == stats.video_frames == 2
            assert stats.late_audio == stats.srtp_errors == 1 and not stats.decode_errors
        if case == "live_error":
            assert sink.writes > 1
        assert call.end_call_acknowledged == (case not in ("bad_ack", "bad_endpoint", "endpoint_timeout")), case
    assert len(peer.ended) == len(cases) - 2
    return cases
