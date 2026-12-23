"""Reviewable upstream API inventory. No imports from the target tree."""
import ast
import difflib
import re
import sys
from pathlib import Path

from check_upstream import REPO_ROOT, classify_path, load_config, run_git

REVIEWED = REPO_ROOT / "upstream" / "contracts.txt"

# Upstream modules, Android entry points and tests that must stay reachable.
# One row can cover several files implementing the same protocol.
FEATURES = [
    ("ble_framing ble_server ble_setup pair pairing", "BleFraming PairingSession BleSetupController AndroidBlePairingServer", "verify_pairing_v5 bleFramingChunksAndReassembles"),
    ("identity config", "GadgetIdentity GadgetStateStore", "newPairingKeepsItsIdentityAcrossSaveAndRefresh"),
    ("muse_api server_hosts tls network", "MuseApi ServerHosts WakeGate ApiReachability validateAppId", "verify_vm_select verify_linux wakeHasGlobalFloorAndSeparateVmHolds onlySuccessfulHttpTunnelsCountAndNoHeadersCarryDeviceTokens"),
    ("noise", "NoiseTransport NoiseEnvelope NoiseFraming NoiseXX", "verify_noise_envelope verify_noise_xx"),
    ("link_client streaming", "LinkSession DuplexNoiseStream readNdjson HttpStatusException", "verify_link badOrderAndStatusFailOnlyTheirOwnStream timedOutOrCancelledRequestResetsOnlyItsStream"),
    ("service cli doctor", "RotationGate AuthRejectionGate", "rotationJournalTracksOnlyUncertainAttemptsAndRefusalStopsRetries"),
    ("device_guide commands executor", "Command CommandDispatcher DeviceDescription", "registrationBudgetControlsExecutionAndIncludesGrace"),
    ("error_report", "CrashReports", "crashIsRedactedAndClearsOnlyAfterSuccessfulSend"),
    ("muse_turn terminal_chat terminal_chat_ui", "MuseTurn ReplayScope sendChat sendImage sendVoice streamTts", "verify_reply verify_turns"),
    ("voice_call voice_gate", "RealtimeVoiceCall ReplyGate VoiceCallEvent VoiceTurns VoicePlayback withCallSession", "verify_voice handlesEverySplitIncludingMultibyteAndCrLf aliasesSettleInOrderWithoutRemovingNewerWork onlyCurrentProviderWordsAndAudioSurviveReplacement"),
    ("voice_audio", "VoicePcmSource VoicePcmSink AndroidPcm24kTrack WavAudio MicInput", "verify_wav microphoneStatsAndFalseWakeIgnorePrerollAndEof impulseMatchesVoiceAudioAcrossOddBoundaries"),
    ("rtc video_call voice_video", "RealtimeVideoCall RtcMediaSession RtcJoin AndroidH264SurfaceDecoder", "rtcJoinAndStunAndH264DepacketizerWork exerciseVideo"),
    ("wakeword wakeword_input wakeword_check", "WakeWordDetector WakeWordInput PreRollFrameBuffer listenForCalls", "finiteAudioPausesAtCapacityAndRetainsTheLastSecondBeforeDetection liveOverflowIsExplicitAndCannotTriggerAnotherCall preRollFrameBufferDiscardsWakeWordAndChimeBleedAndBoundsOverflow"),
    ("", "AvatarSync soundPlayCommand", "avatarSyncDetectsRevisionUrlMissingAndLegacyManifestChanges onlyVmPathsAndNoQueryInjection"),
]


def inventory(root: Path) -> list[str]:
    rules = load_config()["scopeRules"]
    modules = {m for names, _, _ in FEATURES for m in names.split()}
    items = []
    for path in run_git(root, "ls-files", "linux/src", "linux/tests").splitlines():
        if not path.endswith(".py") or classify_path(path, rules)["category"] == "excluded":
            continue
        name = Path(path).stem
        tests = path.startswith("linux/tests/")
        if not tests and name != "__init__" and path.split("/")[3].split(".")[0] not in modules:
            raise ValueError(f"Missing Android mapping for {path}")
        tree = ast.parse((root / path).read_text(encoding="utf-8"))
        if tests:
            cases = sorted(n.name for n in ast.walk(tree) if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))
                           and n.name.startswith("test_"))
            items.extend(f"{name}.{case}" for case in cases)
            continue
        module = path.removeprefix("linux/src/musegadget/").removesuffix(".py")
        for node in tree.body:
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and not node.name.startswith("_"):
                items.append(f"{module}.{node.name}({ast.unparse(node.args)})")
            elif isinstance(node, ast.ClassDef) and not node.name.startswith("_"):
                for method in node.body:
                    if isinstance(method, (ast.FunctionDef, ast.AsyncFunctionDef)):
                        if method.name == "__init__" or not method.name.startswith("_"):
                            items.append(f"{module}.{node.name}.{method.name}({ast.unparse(method.args)})")
                fields = [n.target.id for n in node.body if isinstance(n, ast.AnnAssign) and isinstance(n.target, ast.Name)]
                items.append(f"{module}.{node.name}: {', '.join(fields)}".rstrip())
        for node in ast.walk(tree):
            if isinstance(node, ast.Constant) and isinstance(node.value, str):
                if re.fullmatch(r"(--[\w-]+|(?:hatch\.voice|response|conversation|input_audio_buffer|link|task|agent|delta|message)\.[\w.]+)", node.value):
                    items.append(f"{module} {node.value}")
    return sorted(set(items))


def verify_contracts(root: Path) -> None:
    current = inventory(root)
    previous = REVIEWED.read_text(encoding="utf-8").splitlines()
    if previous != current:
        diff = difflib.unified_diff(previous, current, "reviewed", "upstream", n=1, lineterm="")
        raise AssertionError("Review changed API, options, events and tests:\n" + "\n".join(diff))
    production = "\n".join(p.read_text(encoding="utf-8") for p in REPO_ROOT.glob("*/src/main/**/*.kt"))
    tests = "\n".join(p.read_text(encoding="utf-8") for p in REPO_ROOT.glob("*/src/test/**/*.kt"))
    tests += "\n".join(p.read_text(encoding="utf-8") for p in Path(__file__).parent.glob("*.py") if p.name != "contracts.py")
    for group, api, checks in FEATURES:
        for symbol in api.split():
            if not re.search(r"\b(?:class|interface|object|fun)\s+(?:<[^>]+>\s+)?(?:\w+\.)?" + symbol + r"\b", production):
                raise AssertionError(f"{group}: missing Android declaration {symbol}")
        for test in checks.split():
            if not re.search(r"\b(?:fun|def)\s+(?:\w+\.)?" + test + r"\(", tests):
                raise AssertionError(f"{group}: missing test {test}")
    print(f"PASS: {len(FEATURES)} feature groups, {len(current)} upstream declarations/options/events/test names")


if __name__ == "__main__":
    # Print only. Updating the reviewed list requires an explicit, reviewed change.
    sys.stdout.reconfigure(encoding="utf-8")
    for item in inventory(Path(sys.argv[1])):
        print(item)
