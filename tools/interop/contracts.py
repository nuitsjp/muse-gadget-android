"""Reviewable upstream API inventory. No imports from the target tree."""
import ast
import difflib
import re
import sys
from pathlib import Path

from check_upstream import REPO_ROOT, classify_path, load_config, run_git

REVIEWED = REPO_ROOT / "upstream" / "contracts.txt"

# Linux modules and test files (without test_); Android declarations and verification entry points.
# The last row covers ESP32 asset protocols exercised by the mock VM.
FEATURES = [
    ("ble_framing ble_server ble_setup pair pairing",
     "ble_framing ble_setup pair pairing",
     "BleFraming PairingSession BleSetupController AndroidBlePairingServer ProvisioningMode AlreadyPairedException",
     "verify_pairing_v5 verify_ble_framing tokenOnlyAndCheckedPairingStayDistinctOnDisk pairingRequiresExplicitReplacementAndKeepsCredentialsUntilCommit "
     "unreadableRegistrationAllowsSetupWithoutDeletingIt lateSetupCannotOverwriteANewerPairingOrUndoUnpair"),
    ("identity config",
     "identity config",
     "GadgetIdentity GadgetStateStore SavedPairingState SavedPairingStatus",
     "newPairingKeepsItsIdentityAcrossSaveAndRefresh unpairIfOwnerRemovesOnlyMatchingPairingAcrossRotation rejectedPairingPersistsAcrossRestartsAndBlocksReconnect"),
    ("muse_api server_hosts tls network",
     "muse_api server_hosts tls network network_output network_proxy redirect_origin",
     "MuseApi ServerHosts WakeGate ApiReachability validateAppId",
     "verify_vm_select verify_linux wakeHasGlobalFloorAndSeparateVmHolds onlySuccessfulHttpTunnelsCountAndNoHeadersCarryDeviceTokens "
     "directTriesLaterAddressesAndReportsClosedPortsAndDnsSeparately dnsCannotBlockTheCallerIndefinitely "
     "diagnosisSeparatesNetworkVmAndAuthFailuresWithoutEchoingDetails"),
    ("noise",
     "",
     "NoiseTransport NoiseEnvelope NoiseFraming NoiseXX",
     "verify_noise_envelope verify_noise_xx verify_noise_framing"),
    ("link_client streaming",
     "link_client link_receive link_transport streaming stream_close",
     "LinkSession DuplexNoiseStream readNdjson HttpStatusException streamHttp",
     "verify_link badOrderAndStatusFailOnlyTheirOwnStream timedOutOrCancelledRequestResetsOnlyItsStream httpCoalescesByBytesAndEnforcesBudgetIndependently"),
    ("service cli doctor",
     "service doctor doctor_output token_rotation",
     "GadgetService ServiceEvent RotationGate AuthRejectionGate checkCredentials diagnose",
     "verify_linux rotateAtThreeHoursAndWaitFiveMinutesAfterRejection stopAndCancellationWaitAtMostEightSecondsForSave refusedAfterInterruptedRotationKeepsOnlyANote reconnectWakeAndOwnerChangesRevokeOldSessions"),
    ("device_guide commands executor",
     "command_guard commands executor",
     "Command CommandDispatcher DeviceDescription CommandSlots deviceHealth",
     "deviceHealthWorksWithoutGuide reconnectCountsOldWorkAndDiscardsCancelledQueueAndResults registrationBudgetControlsExecutionAndIncludesGrace"),
    ("error_report",
     "error_report",
     "CrashReports trackService",
     "crashIsRedactedAndClearsOnlyAfterSuccessfulSend previousServiceNeedsSameBootBeforeReportingUncleanExit ownerChangeDuringRunDoesNotReportOldFaultOnNewPairing"),
    ("muse_turn terminal_chat terminal_chat_ui",
     "muse_turn terminal_chat terminal_chat_ui send_and_wait send_user_msg spoken_turns pebble_ring_bridge",
     "LiveUsers LiveReplies MuseTurn TurnEvent ReplayScope sendChat sendImage sendVoice streamTts sendAndWait ChatResult ChatMessage openSideChat abandonReply",
     "verify_reply verify_turns live_chat boundedUserAndAssistantHistory verify_link waitsOnTheSameChatQueueWithinTheirDeadlineAndOtherChatsRemainIndependent"),
    ("voice_call voice_gate",
     "voice_call voice_cli voice_endpointing voice_events voice_gate voice_input_fence voice_lifecycle voice_lineage voice_quiet_input voice_startup voice_transport",
     "RealtimeVoiceCall ReplyGate VoiceCallEvent VoiceTurns VoicePlayback withCallSession CallAdmission isEndCallAcknowledged",
     "verify_voice retryRequiresStrictAcknowledgement handlesEverySplitIncludingMultibyteAndCrLf aliasesSettleInOrderWithoutRemovingNewerWork onlyCurrentProviderWordsAndAudioSurviveReplacement deviceOutputAndInputLatencyExtendHalfDuplexGateFlushAndDrain callsRequireOneExactMatchEvenWhenVmHasOnlyUrl"),
    ("voice_audio",
     "voice_audio",
     "VoicePcmSource VoicePcmSink AndroidPcm24kTrack WavAudio MicInput checkAudio",
     "verify_wav wavReadChecksDeclaredLength wavReadUnknownLength wavReadLargeDeclaredLengthIsNotPlaceholder wavReadNonseekableInput "
     "micThresholdIsCheckedBeforeCapture discardedSpeechDoesNotOpenOrExtendTheMicTail "
     "microphoneStatsAndFalseWakeIgnorePrerollAndEof impulseMatchesVoiceAudioAcrossOddBoundaries"),
    ("rtc video_call voice_video",
     "rtc_media_dns rtc_rtp rtc_srtp video_call",
     "RealtimeVideoCall RtcMediaSession RtcJoin AndroidH264SurfaceDecoder VideoStream VideoOutputs VideoInput",
     "rtcJoinAndStunAndH264DepacketizerWork rtpRejectsMalformedExtensionAndPaddingAndStapADropsWholeUnit mediaDnsFallbackUsesAdvertisedAddressesAndFailsWithoutThem "
     "advertisedIceCanWinWhileDnsIsBlocked stalledDnsCannotExtendIceTimeout dnsAndJoinStartOnlyOnePathPerAddress tcpLossDuringIceSetupCannotReturnADeadPath "
     "exerciseVideo verify_official_video oneBrokenSinkDoesNotStopOthers finitePcmDoesNotLoseASampleAndContinuesAfterEof videoRetainsQuietAudioAfterSentSpeech"),
    ("wakeword wakeword_input wakeword_check",
     "wakeword_catch_up wakeword_check wakeword_cli wakeword_esp32_sync wakeword_input wakeword_setup",
     "WakeWordDetector WakeWordInput PreRollFrameBuffer listenForCalls selfCheck",
     "finiteAudioPausesAtCapacityAndRetainsTheLastSecondBeforeDetection liveOverflowIsExplicitAndCannotTriggerAnotherCall "
     "disablingListeningCancelsTheWakeCallAndStopsCapture failedCleanupAndCancellationStopListeningAndNoWakeNeverInvokes"),
    ("",
     "",
     "AvatarSync soundPlayCommand AndroidSoundPlayer",
     "verify_link avatarSyncDetectsRevisionUrlMissingAndLegacyManifestChanges picksSmallestCoverOrLargestBelowAndOnlyUsableWebP onlyVmPathsAndNoQueryInjection"),
]


def inventory(root: Path) -> list[str]:
    rules = load_config()["scopeRules"]
    modules = {m for names, _, _, _ in FEATURES for m in names.split()}
    suites = {"test_" + m for _, names, _, _ in FEATURES for m in names.split()}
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
            if name.startswith("test_"):
                if name not in suites:
                    raise ValueError(f"Missing test mapping for {path}")
                suites.remove(name)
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
    if suites:
        raise ValueError(f"Missing upstream test files: {sorted(suites)}")
    return sorted(set(items))


def android_tests() -> list[str]:
    cases = []
    for path in REPO_ROOT.glob("*/src/test/**/*.kt"):
        source = path.read_text(encoding="utf-8")
        names = re.findall(r"@Test(?:\([^\n]*\))?\s+fun\s+(\w+)\s*\(", source)
        if len(names) != source.count("@Test"):
            raise AssertionError(f"Review unrecognized test declaration in {path.name}")
        module = path.relative_to(REPO_ROOT).parts[0]
        cases.extend(f"android/{module}/{path.stem}.{name}" for name in names)
    return sorted(cases)


def verify_contracts(root: Path) -> None:
    upstream = inventory(root)
    cases = android_tests()
    current = upstream + cases
    previous = REVIEWED.read_text(encoding="utf-8").splitlines()
    if previous != current:
        diff = difflib.unified_diff(previous, current, "reviewed", "current", n=1, lineterm="")
        raise AssertionError("Review changed API, options, events and tests:\n" + "\n".join(diff))
    production = "\n".join(p.read_text(encoding="utf-8") for p in REPO_ROOT.glob("*/src/main/**/*.kt"))
    tests = "\n".join(p.read_text(encoding="utf-8") for p in REPO_ROOT.glob("*/src/test/**/*.kt"))
    tests += "\n".join(p.read_text(encoding="utf-8") for p in Path(__file__).parent.glob("*.py") if p.name != "contracts.py")
    for group, _, api, checks in FEATURES:
        for symbol in api.split():
            if not re.search(r"\b(?:class|interface|object|fun)\s+(?:<[^>]+>\s+)?(?:\w+\.)?" + symbol + r"\b", production):
                raise AssertionError(f"{group}: missing Android declaration {symbol}")
        for test in checks.split():
            if not re.search(r"\b(?:fun|def)\s+(?:\w+\.)?" + test + r"\(", tests):
                raise AssertionError(f"{group}: missing test {test}")
    print(f"PASS: {len(FEATURES)} feature groups, {len(upstream)} upstream declarations/options/events/test names, {len(cases)} Android tests")


if __name__ == "__main__":
    # Print only. Updating the reviewed list requires an explicit, reviewed change.
    sys.stdout.reconfigure(encoding="utf-8")
    for item in inventory(Path(sys.argv[1])) + android_tests():
        print(item)
