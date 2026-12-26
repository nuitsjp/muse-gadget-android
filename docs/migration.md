# v0.1.0 からの移行

このブランチの API と既定値を記載する。取得するタグは[最新の正式 Release](https://github.com/nuitsjp/muse-gadget-android/releases/latest)で確認し、使用する全モジュールを同じ版にそろえる。

## サイドチャットで通話する

`vmId` には接続対象の VM、`threadId` にはアプリが選択したサイドチャットの ID を渡す。メインなら `null` とする。空文字や空白だけの値は拒否される。通話の `callId` や準備応答の `sessionId` をチャットの ID として使わない。

```kotlin
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.withCallSession

// アプリで録音の許可を取得してから呼ぶ。
suspend fun talk(store: GadgetStateStore, vmId: String, threadId: String?): String =
    store.withCallSession(vmId) { link ->
        AndroidMic24kCapture().use { mic ->
            AndroidPcm24kTrack().use { speaker ->
                val call = RealtimeVoiceCall(
                    session = link,
                    deviceId = link.device.nodeId,
                    threadId = threadId,
                    screen = true,
                )
                call.run(mic, speaker)
            }
        }
    }
```

- `withCallSession` は現在のペアリングを読み直し、VM が1件だけ一致した場合に通話用の接続を開く。通常のデバイス登録は行わない。通話用の `appId` は既定で `hatch-web`。指定する数値は正の符号付き64ビット整数の10進表記とする。
- 音声は指定先と準備応答の `thread_id` が一致してから `VoiceCallEvent.Ready` を通知する。未指定なら相手が割り当てた `thread_id` を `call.threadId` と終了本文に反映する。指定先が異なる場合は失敗し、別チャットへ発信しない。
- 映像は `RealtimeVideoCall(session = link, deviceId = link.device.nodeId, videoSink = decoder, threadId = threadId)` を使う。JOIN の内部、HTTP の本文、終了要求に同じ指定を使う。表示には `AndroidH264SurfaceDecoder`、Annex B 保存には `VideoStream`、同時出力には `VideoOutputs` を使う。保存完了と `error`、`dropped` を確認し、デコーダーやファイルはアプリで解放する。

## 入力と既定値

| 項目 | 移行時に確認すること |
|---|---|
| 画面と無音終了 | 音声の `screen` は既定で false。画面付き端末は true を明示する。アプリ独自の短いカウントダウンには `silenceTimer` を渡す。 |
| 期限 | 無音45秒、全体300秒、準備35秒、終了10秒。映像通話はメディア未着10秒。引数名は順に `idleTimeoutSec`、`overallTimeoutSec`、`readyTimeoutSec`、`cleanupTimeoutSec`、`mediaTimeoutSec`。 |
| PCM 入力 | 24 kHz モノラル PCM16LE。自作のマイクは `VoicePcmSource.realtime = true` を明示する。保留中のライブ音声を捨て、有限入力では待機する。入力をキューで渡す場合は残量ゼロも `backlogBytes()` で報告する。 `null` はキューなしを表す。端末固有の入出力遅延がある場合は `VoicePcmSource.inputLatencyMs` / `VoicePcmSink.outputLatencyMs`（最大 2000 ms、既定 0）または `AndroidPcm24kTrack(queueFrames, outputLatencyMs)` / `AndroidMic24kCapture(inputLatencyMs)` で指定でき、半二重の抑止と通話終了時の再生待ちに反映される。 |
| ペアリング状態 | `GadgetStateStore.pairingState()` で `GONE` / `VALID` / `INVALID` / `UNCLEAR` / `REJECTED` を区別できる。Muse 側で削除・失効されたペアリングは `reject()` により `rejected.json` へ記録され、再起動後も再接続しない。`LinkSession` の `onUnpaired` で解除通知直後に処理できる。 |
| マイク | 既定は半二重。ヘッドホン等で全二重を使う場合は `halfDuplex = false`。 `micThreshold` は 0〜32767、0 で無効。閾値を設定した場合、送信した発話の収録時点から400ミリ秒は小声も通す。保留などで送信前に破棄した発話はこの期間を延ばさない。音声の `collectMicStats = true` で `micStats` を参照できる。 |
| WAV 入力 | `WavAudio` は `data` の長さが `0xffffffff` または `0x7fffffff` の場合、入力の終端まで読み取る。このとき最後のサンプルが1バイトしかない場合や、長さが確定している入力で必要なサンプルが不足する場合、`nextFrame()` が `IllegalArgumentException` を送出する。通話中の読み取りエラーも扱う。 |
| イベント | `ResponseStarted`、`ResponseDone`、`AudioChunk` を扱う。 `PlaybackFlushed.responseIds` は破棄した応答を表す。 `AudioChunk.offset` はサンプル単位。コールバックで録音・再生を待たない。 |

起動語の待機を使う場合は `WakeWordDetector` の `listenForCalls` を明示的に実行する。感度は `WakeSensitivity`、モデルは `model` で指定し、使用前に `selfCheck()`、終了時に `close()` を呼ぶ。指定モデルのエラーはそのまま呼び出し元に返る。

起動語で通話を開始すると、誤検出でも通話が終わるまでマイク入力が送られる。待機を無効にしたときに発信準備と通話も中止できるよう、`onWake` から同じコルーチンで通話を実行し、`listenForCalls` のジョブをキャンセルして終了を待つ。

`onWake` の中で VM と所有者を再確認する。入力には `WakeWordInput.nextFrame()` と `backlogBytes()` を渡し、`wakePreRollBytes` に `preRollBytes` を指定する。起動語を除いた場合も値は 0 とする。音声通話ではプリロール後の送信音声に5秒発話がなければ `no_speech` で終了する。手動発信は `wakePreRollBytes = null`。ライブの開始待ちバッファが上限を超えた場合は `WakeWordBacklogException` となる。検出器の再待機前に通話の終了を確認する。

## 終了と接続の扱い

- 音声通話と映像通話の共通操作は `RealtimeCall` で扱える。`RealtimeVideoCall.bargeIn()` は音声通話と同じ suspend 関数になった。従来の同期呼び出しは通話に紐づくコルーチン内へ移す。映像固有の `requestKeyframe()` は引き続き `RealtimeVideoCall` で呼び出す。
- 通話インスタンスは1回限り。利用者が終了を選んだら `requestHangup()` を呼ぶ。`run` の戻り値は終了理由。準備失敗や終了未確認は例外になる。外側からキャンセルされたらキャンセルを伝播させる。
- `admissionSent` は開始要求の送信を試みたことを表す。準備通知を受け取れなかった場合も新しい通話を自動で発信しない。`endCallAcknowledged` と音声の `mediaDrainIncomplete` は別に確認する。処理中の例外に加えて終了も失敗した場合は、元の例外が送出され、`cleanupError` に終了失敗が残る。
- `onRemoteCleanupFailed` で受け取った終了本文を再送する場合は、同じ所有者と同じ VM にだけ、元のバイト列を変更せずに送る。`LinkSession.sendEndCall(body, timeoutMs)` の戻り値が `EndCallResult.ACKNOWLEDGED` のときだけ終了が確認できたと判断する。`REJECTED` は HTTP 4xx、`UNCONFIRMED` はそれ以外の確認できない応答を示す。通信失敗やキャンセルは例外として伝わる。本文や認証情報はログに残さない。
- 登録接続を複数回張るアプリでは `GadgetService` を使うか、`CommandSlots` を接続間で共有する。`device.health` は組み込み。ガイドを出さない場合は `guide = null` として `capabilities` も省略する。障害報告は任意。
- `streamHttp` では応答順序と上限を検査する。ストリームの HTTP 拒否は `HttpStatusException` の状態コードと制限付き本文を確認する。送信したチャットの成否を区別するには `sendAndWait` を使い、`ChatResult.problem` と `partial` を確認する。

## 再設定と効果音

- BLE の再設定に限り `start(force = true)` を使う。既定は現在の接続での確認。Wi-Fi 設定をアプリに委ねるときは `mode = ProvisioningMode.CONFIGURE_WIFI` と `wifiSetup` を同時に渡す。`TOKENS_ONLY` は接続確認を行わないため `SavedPairing.vmVerifiedAtSetup` が false になる。
- 独自の `SoundPlayer` は `interruptions: Long` を持ち、通話開始・消音・停止で増やす。`play(mp3, limitMs, beforeStart)` の準備完了後、再生直前に `beforeStart()` を呼ぶ。消音時は `State.MUTED` を返す。MP3 の上限は 512 KiB、ダウンロードは45秒、再生は30秒。取得が終わるまでの中断でも古い音を再生しない。
