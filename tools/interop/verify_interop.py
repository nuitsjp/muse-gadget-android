#!/usr/bin/env python3
"""Cross-language verification between Kotlin muse-gadget-android and official Python muse-gadget-sdk."""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import secrets
import subprocess
import sys
from pathlib import Path
from typing import Any

sys.dont_write_bytecode = True

if not __debug__:
    raise RuntimeError("verify_interop.py must not be run with Python optimization (-O / PYTHONOPTIMIZE)")

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

REPO_ROOT = Path(__file__).resolve().parents[2]
CONFIG_PATH = REPO_ROOT / "upstream" / "muse-gadget-sdk.json"
CACHE_SDK_DIR = REPO_ROOT / ".cache" / "muse-gadget-sdk"


def b64e(b: bytes) -> str:
    return base64.b64encode(b).decode("ascii")


def b64d(s: str) -> bytes:
    return base64.b64decode(s.encode("ascii"))


def has_commit(sdk_dir: Path, rev: str) -> bool:
    res = subprocess.run(
        ["git", "-C", str(sdk_dir), "cat-file", "-e", f"{rev}^{{commit}}"],
        capture_output=True,
        text=True,
    )
    return res.returncode == 0


def check(cond: bool, msg: str = "Interop verification check failed") -> None:
    if not cond:
        raise AssertionError(msg)


def assert_clean_worktree(sdk_dir: Path) -> None:
    dirty = subprocess.check_output(
        ["git", "-C", str(sdk_dir), "status", "--porcelain"],
        text=True,
        encoding="utf-8",
    ).strip()
    if dirty:
        raise RuntimeError(f"SDK working tree at {sdk_dir} has uncommitted changes:\n{dirty}")


def ensure_sdk(commit_override: str | None = None) -> tuple[Path, str]:
    cfg = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
    target_commit = commit_override or os.environ.get("MUSE_SDK_COMMIT") or cfg["baselineCommit"]

    env_dir = os.environ.get("MUSE_SDK_DIR")
    if env_dir:
        p = Path(env_dir)
        if not (p / "linux" / "src" / "musegadget").is_dir():
            raise RuntimeError(f"MUSE_SDK_DIR does not contain linux/src/musegadget: {p}")
        head = subprocess.check_output(["git", "-C", str(p), "rev-parse", "HEAD"], text=True).strip()
        if head != target_commit:
            raise RuntimeError(f"MUSE_SDK_DIR is at {head}, expected {target_commit}")
        assert_clean_worktree(p)
        return p, target_commit

    if not (CACHE_SDK_DIR / ".git").exists():
        CACHE_SDK_DIR.parent.mkdir(parents=True, exist_ok=True)
        print(f"Cloning {cfg['repo']} into {CACHE_SDK_DIR} ...")
        subprocess.run(
            ["git", "clone", "--filter=blob:none", cfg["repo"], str(CACHE_SDK_DIR)],
            check=True,
        )
    elif not has_commit(CACHE_SDK_DIR, target_commit):
        is_shallow = (
            subprocess.run(
                ["git", "-C", str(CACHE_SDK_DIR), "rev-parse", "--is-shallow-repository"],
                check=True,
                capture_output=True,
                text=True,
            ).stdout.strip()
            == "true"
        )
        if is_shallow:
            subprocess.run(["git", "-C", str(CACHE_SDK_DIR), "fetch", "--unshallow", "origin"], check=True)
        else:
            subprocess.run(["git", "-C", str(CACHE_SDK_DIR), "fetch", "origin", cfg["branch"]], check=True)

    subprocess.run(
        ["git", "-C", str(CACHE_SDK_DIR), "checkout", "--quiet", "--detach", target_commit],
        check=True,
    )
    assert_clean_worktree(CACHE_SDK_DIR)
    return CACHE_SDK_DIR, target_commit


class KotlinHelper:
    def __init__(self) -> None:
        cmd = [str(REPO_ROOT / "gradlew.bat")] if os.name == "nt" else ["sh", str(REPO_ROOT / "gradlew")]
        subprocess.run([*cmd, "-q", ":core:interopClasspath"], cwd=REPO_ROOT, check=True)
        subprocess.run([sys.executable, str(REPO_ROOT / "scripts/build_opus.py"), "--host"], check=True)
        cp = (REPO_ROOT / "core/build/interop-classpath.txt").read_text(encoding="utf-8")
        self.proc = subprocess.Popen(
            [str(Path(os.environ["JAVA_HOME"]) / "bin/java"), "-Dfile.encoding=UTF-8", f"-Djava.library.path={REPO_ROOT / 'downloads/opus-build-host'}", "-cp", cp, "jp.nuits.muse.protocol.InteropCliMainKt"],
            cwd=str(REPO_ROOT),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=sys.stderr,
            text=True,
            encoding="utf-8",
        )

    def call(self, op: str, payload: Any = None) -> Any:
        if self.proc.stdin is None or self.proc.stdout is None:
            raise RuntimeError("Kotlin helper stdio not initialized")
        req = {"op": op, "payload": payload if payload is not None else {}}
        self.proc.stdin.write(json.dumps(req) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if not line:
            raise RuntimeError(f"Kotlin helper exited unexpectedly on op={op}")
        resp = json.loads(line)
        if not resp.get("ok"):
            raise RuntimeError(f"Kotlin helper error on op={op}: {resp.get('error')}")
        return resp.get("data")

    def close(self) -> None:
        if self.proc.stdin:
            self.proc.stdin.close()
        self.proc.wait(timeout=10)


def verify_noise_xx(kt: KotlinHelper) -> None:
    from musegadget.noise.noise_xx import NoiseXXInitiator, NoiseXXResponder

    # 1. Kotlin Initiator <-> Python Responder
    py_resp = NoiseXXResponder(payload=b"hello-from-python-responder")
    py_resp.initialize()
    r1 = kt.call("noise_init_start")
    msg2 = py_resp.read_message1_and_write_message2(b64d(r1["msg1"]))
    r2 = kt.call("noise_init_finish", {"msg2": b64e(msg2)})
    check(b64d(r2["payload"]) == b"hello-from-python-responder", "msg2 payload mismatch")
    py_resp.read_message3(b64d(r2["msg3"]))
    check(py_resp.handshake_hash().hex() == r2["hash"], "handshake hash mismatch (Kotlin->Py)")
    py_tx, py_rx = py_resp.split()

    for i in range(3):
        pt = f"kt-to-py-{i}-日本語".encode("utf-8")
        ad = f"ad-{i}".encode("ascii")
        ct = b64d(kt.call("noise_init_encrypt", {"ad": b64e(ad), "pt": b64e(pt)})["ct"])
        dec_pt = py_rx.decrypt_with_ad(ad, ct)
        check(dec_pt == pt, "kt-to-py decrypt mismatch")

        pt2 = f"py-to-kt-{i}-応答".encode("utf-8")
        ct2 = py_tx.encrypt_with_ad(ad, pt2)
        kt_pt2 = b64d(kt.call("noise_init_decrypt", {"ad": b64e(ad), "ct": b64e(ct2)})["pt"])
        check(kt_pt2 == pt2, "py-to-kt decrypt mismatch")

    # 2. Python Initiator <-> Kotlin Responder
    py_init = NoiseXXInitiator()
    py_init.initialize()
    msg1 = py_init.write_message1()
    r3 = kt.call("noise_resp_start", {"payload": b64e(b"hello-from-kt-responder"), "msg1": b64e(msg1)})
    resp_payload = py_init.read_message2(b64d(r3["msg2"]))
    check(resp_payload == b"hello-from-kt-responder", "responder msg2 payload mismatch")
    msg3 = py_init.write_message3()
    r4 = kt.call("noise_resp_finish", {"msg3": b64e(msg3)})
    check(py_init.handshake_hash().hex() == r4["hash"], "handshake hash mismatch (Py->Kotlin)")
    py_itx, py_irx = py_init.split()

    ct = py_itx.encrypt_with_ad(b"", b"ping-from-py")
    pong_in = b64d(kt.call("noise_resp_decrypt", {"ad": "", "ct": b64e(ct)})["pt"])
    check(pong_in == b"ping-from-py", "ping decrypt mismatch")
    ct2 = b64d(kt.call("noise_resp_encrypt", {"ad": "", "pt": b64e(b"pong-from-kt")})["ct"])
    pong_out = py_irx.decrypt_with_ad(b"", ct2)
    check(pong_out == b"pong-from-kt", "pong decrypt mismatch")
    print("PASS: Noise_XX_25519_AESGCM_SHA256 (Kotlin<->Python both directions)")


def verify_noise_framing(kt: KotlinHelper) -> None:
    from musegadget.noise.framing import NoiseFrameDecoder, encode_noise_frames

    big = secrets.token_bytes(150_000)
    neg_id = -424242424242

    # Kotlin -> Python (multi-chunk + negative int64 chunk_id)
    kt_frames = [b64d(f) for f in kt.call("noise_frames_encode", {"data": b64e(big), "chunkId": neg_id})["frames"]]
    assert len(kt_frames) == 3
    py_dec = NoiseFrameDecoder()
    got = None
    for f in kt_frames:
        got = py_dec.decode(f)
    assert got == big, "Kotlin->Py chunk reassembly mismatch"

    # Python -> Kotlin (multi-chunk, reversed order)
    py_frames = encode_noise_frames(big, chunk_id=9876543210)
    assert len(py_frames) == 3
    got_kt = None
    for f in reversed(py_frames):
        res = kt.call("noise_frames_decode", {"frame": b64e(f)})
        if res["done"]:
            got_kt = b64d(res["data"])
    assert got_kt == big, "Py->Kotlin chunk reassembly mismatch"
    print("PASS: NoiseTransportFrame multi-chunk framing (Kotlin<->Python)")


def verify_noise_envelope(kt: KotlinHelper) -> None:
    from musegadget.noise.envelope import (
        ApplicationResponse,
        Header,
        ServiceFrame,
        ServiceResponse,
        ServiceType,
        decode_service_frame,
        decode_service_request,
        encode_service_frame,
        encode_service_response,
    )

    enc = kt.call("envelope_encode_request")
    sr = decode_service_request(b64d(enc["serviceRequest"]))
    assert sr.service == ServiceType.SERVICE_GADGET
    sf = decode_service_frame(sr.payload)
    assert sf.stream_id == 7 and sf.kind == "request"
    assert sf.value.verb == "POST"
    assert sf.value.path == "/api/gadget/chat"
    assert sf.value.headers[0].key == "content-type"
    assert sf.value.body == '{"hello":"世界"}'.encode("utf-8")
    assert sf.value.end_body is True

    py_sf = encode_service_frame(
        ServiceFrame.response(
            7,
            ApplicationResponse(
                status=200,
                headers=[Header("x-ok", "1")],
                body=b'{"ok":true}',
                end_body=True,
            ),
        )
    )
    py_sr = encode_service_response(ServiceResponse(payload=py_sf))
    dec = kt.call("envelope_decode_response", {"serviceResponse": b64e(py_sr)})
    assert dec["streamId"] == 7
    assert dec["status"] == 200
    assert b64d(dec["body"]) == b'{"ok":true}'
    assert dec["endBody"] is True
    print("PASS: ServiceFrame / ServiceRequest / ServiceResponse protobuf (Kotlin<->Python)")


def verify_ble_framing(kt: KotlinHelper) -> None:
    from musegadget.ble_framing import ChunkAssembler, encode_chunks

    msg = ("BLE-FRAME-TEST-" + "あいうえお" * 40).encode("utf-8")

    # Kotlin -> Python (default small MTU 23 -> 20-byte ATT payload)
    pkts = [b64d(p) for p in kt.call("ble_encode", {"data": b64e(msg), "mtu": 23})["packets"]]
    asm = ChunkAssembler()
    got = None
    for p in pkts:
        got = asm.feed(p)
    assert got == msg

    # Python -> Kotlin
    py_pkts = encode_chunks(msg, mtu=23)
    got_kt = None
    for p in py_pkts:
        res = kt.call("ble_feed", {"packet": b64e(p)})
        if res["done"]:
            got_kt = b64d(res["data"])
    assert got_kt == msg
    print("PASS: BLE 3-byte chunk framing (Kotlin<->Python)")


def verify_pairing_v5(kt: KotlinHelper, sdk_dir: Path, *, mode: str) -> None:
    from musegadget.pairing import (
        b64url_decode,
        b64url_encode,
        build_transcript,
        derive_session_keys,
        record_aad,
        record_nonce,
    )

    # 1. Official test vector (community_app_gadget_v5)
    vec_path = sdk_dir / "linux" / "tests" / "vectors" / "link_pairing_v5.json"
    vectors = json.loads(vec_path.read_text(encoding="utf-8"))["vectors"]
    vec = next(v for v in vectors if v["name"] == "community_app_gadget_v5")

    res = kt.call("pairing_vector_check", vec)
    assert res["transcript"] == vec["transcript"], "transcript mismatch"
    assert res["mobile_tx_hex"] == vec["mobile_tx_key_hex"], "mobile_tx_key mismatch"
    assert res["mobile_rx_hex"] == vec["mobile_rx_key_hex"], "mobile_rx_key mismatch"
    assert res["session_id"] == vec["session_id"], "session_id mismatch"

    # Also verify Python's own client_finished decryption matches vector
    py_tr = build_transcript(
        community=True,
        auth_epoch=0,
        policy=vec["pairing_policy"],
        device_id=vec["device_id"],
        node_id=vec["node_id"],
        mac=vec["mac"],
        firmware_version=vec["firmware_version"],
        mobile_pub=vec["mobile_pub"],
        device_pub=vec["device_pub"],
        mobile_nonce=vec["mobile_nonce"],
        device_nonce=vec["device_nonce"],
    )
    assert py_tr == vec["transcript"]

    # 2. Live handshake: Python mobile client <-> Kotlin pairing.Session
    mob_priv = ec.generate_private_key(ec.SECP256R1())
    mob_pub = mob_priv.public_key().public_bytes(
        serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint
    )
    mob_nonce = secrets.token_bytes(16)
    sdk_token = "mgst_" + "A" * 42 + "A"

    ready = kt.call(
        "pairing_hello",
        {
            "nodeId": "gadget-aabbcc",
            "deviceId": "hatch-link:02:00:00:aa:bb:cc",
            "mac": "02:00:00:aa:bb:cc",
            "firmware": "0.1.0",
            "sdkToken": sdk_token,
            "hello": {
                "action": "pairing_client_hello",
                "version": 5,
                "pairing_auth": "none",
                "pairing_policy": "confirm_app",
                "mobile_pub": b64url_encode(mob_pub),
                "mobile_nonce": b64url_encode(mob_nonce),
            },
        },
    )
    assert ready["type"] == "pairing_ready"

    dev_pub_bytes = b64url_decode(ready["device_pub"])
    dev_nonce = b64url_decode(ready["device_nonce"])
    dev_pub = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), dev_pub_bytes)
    shared = mob_priv.exchange(ec.ECDH(), dev_pub)

    tr = build_transcript(
        community=True,
        auth_epoch=0,
        policy="confirm_app",
        device_id="hatch-link:02:00:00:aa:bb:cc",
        node_id="gadget-aabbcc",
        mac="02:00:00:aa:bb:cc",
        firmware_version="0.1.0",
        mobile_pub=b64url_encode(mob_pub),
        device_pub=ready["device_pub"],
        mobile_nonce=b64url_encode(mob_nonce),
        device_nonce=ready["device_nonce"],
    )
    th = hashlib.sha256(tr.encode("utf-8")).digest()
    assert b64url_encode(th) == ready["transcript_hash"]

    m2d_key, d2m_key, sid = derive_session_keys(shared, mob_nonce, dev_nonce, th)
    sid_b64 = b64url_encode(sid)
    assert sid_b64 == ready["session_id"]

    # Encrypt pairing_client_finished (direction 0, counter 0)
    pt = json.dumps({"action": "pairing_client_finished"}).encode("utf-8")
    sealed = AESGCM(m2d_key).encrypt(record_nonce(0, 0), pt, record_aad(sid_b64, 0, 0))
    fin_env = {
        "session_id": sid_b64,
        "counter": "0",
        "ciphertext": b64url_encode(sealed[:-16]),
        "tag": b64url_encode(sealed[-16:]),
    }
    resp = kt.call("pairing_client_finished", fin_env)
    conf_env = resp["confirmed"]
    conf_ct = b64url_decode(conf_env["ciphertext"]) + b64url_decode(conf_env["tag"])
    conf_pt = AESGCM(d2m_key).decrypt(record_nonce(1, 0), conf_ct, record_aad(sid_b64, 1, 0))
    conf_obj = json.loads(conf_pt.decode("utf-8"))
    assert conf_obj["status"] == "pairing_confirmed"
    assert conf_obj["sdk_token"] == sdk_token
    provision = {"action": "provision_v2", "token_type": "device", "access_token": "synthetic-access",
                 "refresh_token": "synthetic-refresh"}
    if mode != "TOKENS_ONLY":
        provision.update(ssid="test network", password="synthetic", auth="psk")
    sealed = AESGCM(m2d_key).encrypt(record_nonce(0, 1), json.dumps(provision).encode(), record_aad(sid_b64, 0, 1))
    envelope = {"action": "pairing_encrypted", "session_id": sid_b64, "counter": "1",
                "ciphertext": b64url_encode(sealed[:-16]), "tag": b64url_encode(sealed[-16:])}
    response = kt.call("provision", {"envelope": envelope, "mode": mode})
    token_only = mode == "TOKENS_ONLY"
    assert response["saved"] and response["wifi"] == ("optional" if token_only else "")
    assert response["tokenOnly"] == token_only and response["checks"] == int(not token_only)
    assert response["connects"] == int(mode == "CONFIGURE_WIFI")
    statuses = []
    for i, env in enumerate(response["statuses"], start=1):
        ct = b64url_decode(env["ciphertext"]) + b64url_decode(env["tag"])
        status = json.loads(AESGCM(d2m_key).decrypt(record_nonce(1, i), ct, record_aad(sid_b64, 1, i)))
        assert "sdk_token" not in status
        statuses.append(status["status"])
    assert statuses == (["wifi_connecting", "wifi_connected", "auth_ok"] if not token_only else ["auth_ok"])
    print(f"PASS: Pairing v5 official vector, live handshake and encrypted provisioning ({mode})")


def verify_vm_select(kt: KotlinHelper, sdk_dir: Path) -> None:
    vec_path = sdk_dir / "protocols" / "test-vectors" / "vm-select-v1.json"
    cases = json.loads(vec_path.read_text(encoding="utf-8"))["cases"]
    for c in cases:
        got = kt.call("vm_select_check", {"vms": c["vms"], "preferred": c["preferred"]})
        assert got == c["expect"], f"vm-select case {c['name']!r}: got {got}, want {c['expect']}"
    print(f"PASS: VM selection official vectors ({len(cases)} cases)")


def verify_extra(kt, sdk_dir: Path) -> None:
    from cryptography.x509 import load_pem_x509_certificates

    roots = load_pem_x509_certificates((sdk_dir / "linux/tests/vectors/distrusted_roots.pem").read_bytes())
    from musegadget import tls
    assert len(roots) == len(tls.DISTRUSTED_ROOTS)
    for cert, entry in zip(roots, tls.DISTRUSTED_ROOTS):
        der = cert.public_bytes(serialization.Encoding.DER)
        check(tls.distrusted_name(der) == entry[0], entry[0])
        is_distrusted = kt.call("distrusted_root", b64e(der))
        check(is_distrusted == (entry in tls.COMPROMISED_ROOTS), entry[0])
    print("PASS: distrusted roots")
    for path in ("linux/tests/vectors/link_pairing_v5.json", "protocols/test-vectors/vm-select-v1.json"):
        bundled = REPO_ROOT / "media-rtc/src/test/resources/vectors" / Path(path).name
        assert bundled.read_text(encoding="utf-8") == (sdk_dir / path).read_text(encoding="utf-8"), path
    print("PASS: bundled vectors")

    from unittest.mock import patch
    from musegadget.rtc import join, stun, srtp
    from musegadget.voice_gate import ReplyGate

    key = secrets.token_bytes(30)
    rtp = bytes.fromhex("80600001000000020000000311223344")
    rtcp = bytes.fromhex("81ce00020000000100000002")
    out = kt.call("rtc", {"key": b64e(key), "rtp": b64e(rtp), "rtcp": b64e(rtcp)})
    session = srtp.SrtpSession(key)
    unp_rtp = session.unprotect_rtp(b64d(out["rtp"]))
    unp_rtcp = session.unprotect_rtcp(b64d(out["rtcp"]))
    check(unp_rtp == rtp, "SRTP unprotect mismatch")
    check(unp_rtcp == rtcp, "SRTCP unprotect mismatch")
    with patch.object(stun.os, "urandom", return_value=b64d(out["id"])):
        expected_stun = stun.binding_request("server:client", "password", 1234, 5678)[0]
    check(expected_stun == b64d(out["stun"]), "STUN binding request mismatch")
    reader = join._Reader(b64d(out["join"]))
    hdr_struct = reader.struct()
    check(hdr_struct == {1: out["sid"].encode(), 3: out["transaction"]}, "JOIN header mismatch")
    body = reader.struct()[1]
    check(body[3][1] == out["key"].encode() and body[6] == b"edge.example:443", "JOIN key/edge mismatch")
    check(body[12] == join.VIDEO_TRACK_ASSISTANT and body[13] == join.ENDPOINT_TYPES["HATCH"], "JOIN track/endpoint mismatch")
    check(body[16] == join.session_params("thread"), "JOIN session_params mismatch")
    print("PASS: SRTP, SRTCP, STUN and JOIN")

    from musegadget.voice_audio import Pcm48To24, _upsample24_to_48
    import struct
    samples = [((i * 1097) % 65536) - 32768 for i in range(1923)]
    audio = struct.pack(f"<{len(samples)}h", *samples)
    converted = kt.call("resample", {"pcm": b64e(audio)})
    # JVM and Python libm / summation can round half-samples in opposite directions.
    fmt = f"<{len(samples) // 2}h"
    actual = struct.unpack(fmt, b64d(converted["down"]))
    expected = struct.unpack(fmt, Pcm48To24().feed(audio))
    assert max(abs(x - y) for x, y in zip(actual, expected)) <= 1
    assert b64d(converted["up"]) == struct.pack(f"<{2 * len(samples)}h", *_upsample24_to_48(samples, 0))
    print("PASS: streaming 48/24 kHz PCM (downsample within 1 LSB, upsample exact)")

    def run_py_voice(events: list[dict[str, Any]]) -> dict[str, Any]:
        g = ReplyGate()
        w_out = []
        a_out = []
        f_out = []
        for ev in events:
            g.event(ev)
            a_out.append(g.audio(ev) if ev.get("type") == "continuous_audio_video.delta" else -1)
            w_out.append(g.words())
            fp, fw = g.take_flush()
            f_out.append([fp, fw])
        return {"words": w_out, "audio": a_out, "flushes": f_out}

    voice = json.loads((sdk_dir / "linux/tests/vectors/realtime_voice.json").read_text(encoding="utf-8"))
    py_official = run_py_voice(voice["events"])
    kt_official = kt.call("voice", voice)
    check(
        kt_official == {"rate": voice["audio_format"]["rate"], **py_official},
        f"official voice vector mismatch: {kt_official} != {py_official}",
    )

    fencing_events = [
        {"type": "response.created", "response": {"id": "r0"}},
        {"type": "continuous_audio_video.delta", "response_id": "p0"},
        {"type": "input_audio_buffer.speech_started", "item_id": "u1"},
        {"type": "continuous_audio_video.delta", "response_id": "p0"},
        {"type": "response.created", "response": {"id": "r1"}},
        {"type": "continuous_audio_video.delta", "response_id": "p1"},
        {"type": "hatch.voice.turn_started", "item_id": "u1", "submission_message_id": "sub1"},
        {"type": "continuous_audio_video.delta", "response_id": "p1"},
        {"type": "input_audio_buffer.speech_started", "item_id": "u2"},
        {"type": "response.created", "response": {"id": "r2"}},
        {"type": "continuous_audio_video.delta", "response_id": "p2"},
        {"type": "hatch.voice.turn_started", "item_id": "u-foreign", "submission_message_id": "sub-f"},
        {"type": "continuous_audio_video.delta", "response_id": "p2"},
        {"type": "input_audio_buffer.speech_started", "item_id": "u3"},
        {"type": "hatch.voice.input_suppressed", "item_id": "u3"},
        {"type": "response.created", "response": {"id": "r3"}},
        {"type": "continuous_audio_video.delta", "response_id": "p3"},
    ]
    py_fencing = run_py_voice(fencing_events)
    kt_fencing = kt.call("voice", {"events": fencing_events})
    check(set(py_fencing["words"]) == {0, 1, 2}, f"expected DROP/HOLD/PLAY coverage in words: {py_fencing['words']}")
    check(set(py_fencing["audio"]) >= {0, 1, 2}, f"expected DROP/HOLD/PLAY coverage in audio: {py_fencing['audio']}")
    check(
        kt_fencing == {"rate": voice["audio_format"]["rate"], **py_fencing},
        f"fencing voice gate mismatch: {kt_fencing} != {py_fencing}",
    )
    print("PASS: realtime voice reply gate (official + play/hold/drop/interrupt) and sample rate")


def verify_reply(kt: KotlinHelper, sdk_dir: Path) -> None:
    from musegadget.muse_turn import MuseTurn
    path = sdk_dir / "protocols/test-vectors/reply-text-v1.json"
    cases = json.loads(path.read_text(encoding="utf-8"))["cases"]
    for case in cases:
        turn = MuseTurn()
        turn.acknowledge({"message_id": "note"})
        events = [dict(event, type="event") for event in case["events"]]
        for event in events:
            turn.feed(event)
        expected = {"texts": [r.text for r in turn.replies.values()],
                    "done": all(r.done for r in turn.replies.values())}
        check(expected == {"texts": case["replies"], "done": True}, case["name"])
        actual = kt.call("reply", {"events": events})
        check(actual == expected, f"{case['name']}: {actual} != {expected}")
    print(f"PASS: reply-text-v1 Python and Kotlin ({len(cases)} cases)")


def verify_turns(kt: KotlinHelper) -> None:
    from musegadget.muse_turn import AgentStatus, MuseTurn, ReplayScope, Reply
    import time

    def live(name, mid=None, parent=None, op="event", **fields):
        payload = {"session_id": "side", "message_id": mid, "parent_message_id": parent, **fields}
        return {"op": op, "value": {"type": "event", "event": name, "payload": payload}}

    steps = [
        {"op": "open"}, live("delta.message_done", "r1", "u1", content="One"),
        {"op": "ack", "ack": "u1"}, live("task.status", parent="u1", status="completed"),
        {"op": "expect"}, live("task.status", task_id="detail", status="running"),
        live("message.assistant", "r2", "u2", display_text="Two"),
        live("task.status", task_id="detail", status="completed"),
        {"op": "ack", "ack": "u2", "follow_up": True}, {"op": "retire"},
        live("delta.message_done", "late", op="idle", content="Idle"),
        {"op": "stop", "ack": "stop"}, {"op": "open"},
        live("delta.message_done", "assistant-msg-r1", content="Replay"),
        {"op": "ack", "ack": "u3"}, live("message.assistant", "late", display_text="Replay"),
        live("delta.message_done", "new", "stop", content="Stopped"),
        live("task.status", task_id="detail", status="running"),
        live("task.status", task_id="root", status="running"),
        live("task.status", task_id="sub", status="running"),
        live("task.status", task_id="sub", status="cancelled"),
        live("delta.message_start", "r3", "u3"), live("delta.text_append", "r3", "r3", text="Three"),
        live("message.assistant", "assistant-msg-r3", "u3", display_text="Three!"),
        live("task.status", task_id="root", status="completed"),
        {"op": "retire"}, {"op": "open", "ignore": 10000},
        live("agent.status", parent="u4", activity_code="thinking", activity_text="考え\x00中"),
        {"op": "ack", "ack": "u4"}, live("delta.text_append", "late4", text="old"),
        live("delta.message_done", "assistant-msg-late4", "u4", display_text="old"),
        live("delta.text_append", "r4", "u4", text="draft"),
        {"op": "abandon", "message_id": "assistant-msg-r4"},
        live("agent.status", parent="u4", activity_code="online"),
        live("message.assistant", "assistant-msg-r4", "u4", display_text="fixed"),
        live("message.assistant", "r4", "u4", display_text=""),
        live("task.status", parent="u4", status="completed"),
    ]
    scope = ReplayScope()
    expected = []
    for step in steps:
        op = step["op"]
        ack = {"message_id": step.get("ack"), "is_thread": True, "session_id": "side"}
        changes = []
        if op == "open":
            turn = MuseTurn("side", owns_chat=True, replay_scope=scope,
                            ignore_parentless_until=time.monotonic() + step.get("ignore", 0) / 1000)
        elif op == "event":
            changes = turn.feed(step["value"])
        elif op == "abandon":
            turn.abandon_reply(step["message_id"])
        elif op == "ack":
            changes = turn.acknowledge(ack, follow_up=step.get("follow_up", False))
        elif op == "expect":
            turn.expect_follow_up()
        elif op == "retire":
            turn.retire()
        elif op == "idle":
            scope.observe_idle(step["value"], "side")
        elif op == "stop":
            scope.retire_request(ack)
        events = [["reply", e.message_id] if isinstance(e, Reply) else
                  ["status", e.activity_code, e.activity_text] if isinstance(e, AgentStatus) else ["finished"]
                  for e in changes]
        expected.append({"replies": [[key, r.text, r.done, r.bound, r.streamed] for key, r in turn.replies.items()],
                         "events": events,
                         "complete": turn.complete(turn.last_activity), "terminal": turn.task_finished})

    actual = kt.call("turns", {"steps": steps})["states"]
    for i, (got, want) in enumerate(zip(actual, expected, strict=True)):
        check(got == want, f"turn step {i} {steps[i]}: {got} != {want}")
    print(f"PASS: ReplayScope and follow_up matched Python after each of {len(steps)} steps")


def verify_wav(kt):
    import asyncio
    import io
    import struct
    import tempfile
    import wave
    from musegadget.voice_audio import WavAudio
    for rate, channels, width in ((24000, 1, 2), (16000, 1, 2), (24000, 2, 2), (24000, 1, 1)):
        pcm = bytes(range(251)) * 16
        data = io.BytesIO()
        with wave.open(data, "wb") as out:
            out.setparams((channels, width, rate, 0, "NONE", "not compressed"))
            out.writeframes(pcm)
        result = kt.call("wav", {"data": b64e(data.getvalue())})
        if (rate, channels, width) == (24000, 1, 2):
            assert result["sizes"] == [1920, 1920, 176]
            with wave.open(io.BytesIO(b64d(result["output"])), "rb") as wav:
                assert wav.readframes(10000) == pcm
                assert wav.getparams()[:4] == (1, 2, 24000, 2008)
            assert kt.call("wav", {"data": b64e(data.getvalue()[:-1])})["invalid"]
        else:
            assert result["invalid"]

    async def read_frames(source, output):
        audio = WavAudio(source, output)
        try:
            return [frame async for frame in audio.frames()]
        finally:
            audio.close()

    # Compare both streamed and declared sizes, including their adjacent 32-bit values.
    with tempfile.TemporaryDirectory() as directory:
        source, output = Path(directory) / "input.wav", Path(directory) / "out.wav"
        fmt = struct.pack("<4sIHHIIHH", b"fmt ", 16, 1, 1, 24000, 48000, 2, 16)
        prefix = b"RIFF" + struct.pack("<I", 0xFFFFFFFF) + b"WAVE" + fmt + b"JUNK\x01\0\0\0x\0data"
        for length in (1926, 0xFFFFFFFF, 0x7FFFFFFF, 0xFFFFFFFE, 0x7FFFFFFE):
            for size in (0, 1920, 1921, 1926):
                data = prefix + struct.pack("<I", length) + pcm[:size]
                source.write_bytes(data)
                actual = kt.call("wav", {"data": b64e(data)})
                try:
                    frames = asyncio.run(read_frames(source, output))
                except ValueError as exc:
                    assert str(exc) == "truncated input WAV" and actual.get("invalid"), (length, size, exc)
                else:
                    assert actual["sizes"] == list(map(len, frames)), (length, size)
                    with wave.open(io.BytesIO(b64d(actual["output"])), "rb") as wav:
                        assert wav.readframes(10000) == b"".join(frames)
    print("PASS: WAV formats and 20 streamed, declared and truncated inputs matched Python")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--commit", default=None, help="Override upstream SDK commit to verify against")
    ap.add_argument("--contracts-only", action="store_true", help="Check reviewed interfaces and test mappings without a JVM")
    ap.add_argument("--linux-reference", type=Path, help="Output of linux_reference.py for this commit")
    args = ap.parse_args()

    sdk_dir, target_commit = ensure_sdk(args.commit)
    print(f"Verifying Kotlin implementation against Python SDK ({target_commit[:12]}) at {sdk_dir}")
    from contracts import verify_contracts
    verify_contracts(sdk_dir)
    if args.contracts_only:
        return
    sys.path.insert(0, str(sdk_dir / "linux" / "src"))
    kt = KotlinHelper()
    try:
        verify_noise_xx(kt)
        verify_noise_framing(kt)
        verify_noise_envelope(kt)
        verify_ble_framing(kt)
        for mode in ("CURRENT_CONNECTION", "CONFIGURE_WIFI", "TOKENS_ONLY"):
            verify_pairing_v5(kt, sdk_dir, mode=mode)
        verify_vm_select(kt, sdk_dir)
        from linux_reference import verify_linux
        verify_linux(kt, target_commit, args.linux_reference)
        verify_extra(kt, sdk_dir)
        verify_wav(kt)
        verify_reply(kt, sdk_dir)
        verify_turns(kt)
        from link_peer import verify_link
        verify_link(kt)
        from voice_peer import verify_voice
        verify_voice(kt)
    finally:
        kt.close()
    if args.linux_reference or sys.platform == "linux":
        print("ALL CROSS-LANGUAGE INTEROP CHECKS PASSED")
    else:
        print("PARTIAL: host checks passed, Linux reference checks were skipped")


if __name__ == "__main__":
    main()
