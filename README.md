# muse-gadget-android

Wi-Fi 経由で Muse VM へ接続する Android 向け Kotlin ライブラリです。[Meta Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk) のプロトコルを実装しています。Android 11（API 30）以上を対象とし、UI や端末の操作は利用アプリで実装します。

| AAR | 機能 | 依存関係 |
|---|---|---|
| `core` | BLE Pairing v5、Device API、Noise XX、Link、コマンド、チャット、TTS、クラッシュ報告 | ネイティブ依存なし |
| `media-rtc` | リアルタイム音声、H.264 映像受信、Opus 双方向通話、アバター同期、`sound.play` | 同じ版の `core` を自動取得 |
| `wakeword` | Hey Muse 推論、24 kHz から 16 kHz への変換、プリロール | 単独で利用可能 |

`media-rtc` と `wakeword` は `armeabi-v7a` と `arm64-v8a` の JNI を同梱します。利用アプリでの JNI 再ビルドは不要です。

## 導入

[最新の正式 Release](https://github.com/nuitsjp/muse-gadget-android/releases/latest) のタグを確認し、[JitPack](https://jitpack.io/#nuitsjp/muse-gadget-android/v0.1.0) から必要なモジュールを取得します。以下は `v0.1.0` で通話とウェイクワードを利用する例です。ローカルでのビルドと検証は[発行前の確認](docs/muse-protocol-scope.md#発行前の確認)を参照してください。

```kotlin
// settings.gradle.kts の dependencyResolutionManagement 内
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io") {
        content { includeGroup("com.github.nuitsjp.muse-gadget-android") }
    }
}
```

```kotlin
// アプリの build.gradle.kts
dependencies {
    val version = "v0.1.0"
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$version")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$version")
}
```

テキスト対話だけなら `com.github.nuitsjp.muse-gadget-android:core:$version` を指定します。

以降はこのブランチの API です。正式版からの変更と通話の例は[移行手順](docs/migration.md)にまとめています。

## ペアリングと保存

- アプリ専用のバックアップ対象外ディレクトリを `GadgetStateStore` に渡します。例は `GadgetStateStore(File(context.noBackupFilesDir, "muse"))` です。保存内容は平文なので、利用者間で共有したりログに出力したりしないでください。保存先ごとに同じインスタンスを使います。
- `AndroidBlePairingServer` には Bluetooth が有効で BLE Peripheral として機能する端末が必要です。Android 12 以降では `BLUETOOTH_CONNECT` と `BLUETOOTH_ADVERTISE` をアプリから実行時に要求します。ペアリングごとにインスタンスを作成して `start()` を呼びます。読み込める登録があれば `AlreadyPairedException` になります。`store.hasUnreadablePairing()` が真なら以前の登録を読み込めないことを画面に示し、利用者の操作で `start()` を呼びます。開始時点で以前の登録は消えず、新しい登録が保存された時点で置き換わります。利用者が再設定を選択したときだけ `start(force = true)` を使用します。受付中は Bluetooth 名を一時変更します。元の名前が空の場合や変更できない場合は端末名を含めずに広告するため、アプリでの検出可否は端末とスキャン条件に依存します。終了時は `stop()` を呼びます。Bluetooth がオフなら、同じプロセスが次の有効化を受け取った時に名前を戻します。復元前のプロセス終了や権限の取り消しがあると復元できません。
- SDK トークンを使う場合は `store.saveSdkToken(...)` をペアリング開始前に実行します。トークンは `confirm_app` の確認後の暗号化ステータスに含めます。
- 直接接続の到達判定は DNS が返した IPv4・IPv6 アドレスを順に試し、成功した時点で終了します。既定の 5 秒を名前解決と候補への接続で分けます。HTTP プロキシ利用時は CONNECT の結果に従います。端末側では `onStatusUpdate` で接続、名前解決、VM 取得、認証拒否などの失敗箇所を確認できます。
- 既定の `ProvisioningMode.CURRENT_CONNECTION` は現在のネットワークで API 到達と VM 一覧を確認します。`ssid` と `password` は文字列が必須で、値は接続に使用しません。トークンだけを保存する場合は `TOKENS_ONLY` を指定し、両方とも空文字か省略とします。新しいネットワークに接続する場合は `CONFIGURE_WIFI` と `WifiSetup` を渡し、指定の認証方式を守って接続できた場合だけ `true` を返します。アプリ側で必要な権限と利用者の同意を取得してください。
- 単回使用トークンの更新には `store.refresh(pairing)`、VM 起動には `store.wake(pairing, vmId)` を使います。更新後はペアリング情報を読み直します。別プロセスや複製した保存先から同じトークンを同時に更新しないでください。

## Link での対話例

ペアリング済みの端末からサイドチャットに1件送信する例です。アプリが用意した空でないスレッド ID を `thread` に渡します。接続を維持するアプリでは `run` の終了結果（`LinkOutcome`）に応じて再接続や再認証を管理してください。

```kotlin
import jp.nuits.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject

suspend fun ask(store: GadgetStateStore, thread: String, message: String): String =
    withContext(Dispatchers.IO) {
        val pairing = checkNotNull(store.loadPairing())
        val owner = pairing.pairingId
        val (vms, status) = MuseApi.fetchVmsWithStatus(
            pairing.accessToken, ServerHosts.apiRoot(pairing.apiUrlV2)
        )
        check(status == 200)
        val vm = checkNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
        val device = DeviceDescription(
            nodeId = pairing.nodeId,
            displayName = "Desk",
            version = "1.0",
            guide = "Use desk.read to read a label.",
        )
        val read = Command("desk.read", "Read a label",
            required = mapOf("key" to Parameter(JsonType.STRING, "Label key")),
        ) { args ->
            JSONObject().put("label", args.getString("key"))
        }
        val link = LinkSession(
            noiseHost = ServerHosts.noiseHost(pairing.noiseHost),
            vmId = MuseApi.vmSessionId(vm),
            vmAuthToken = vm.vmAuthToken,
            device = device,
            ownerGuard = { store.pairingMatchesOwner(owner) },
            commands = { listOf(read) },
            crashReports = store.crashReports,
        )
        val stop = CompletableDeferred<Unit>()
        val connection = launch { link.run(stop) }
        try {
            link.waitRegistered()
            link.chat(message, sessionId = thread).joinToString("\n") { it.text }
        } finally {
            stop.complete(Unit)
            connection.join()
        }
    }
```

- `Command` のハンドラーは成功時のペイロードを返します。Muse に理由を伝える場合は `throw CommandFailure("busy", "Wait for playback to finish", JSONObject().put("retry_ms", 500))` のように指定します。`ok` が `false` の応答に `error.code`、`error.message` と任意の `payload` が入ります。これらには公開できる情報だけを含めてください。その他の例外の本文は送信しません。キャンセル可能な処理を使い、ブロッキング処理は適切なディスパッチャーで実行してください。
- 名前はドット区切りの小文字英数字と下線で、各部分は英字から始めます。全体で64文字以内です。`system.`、`file.`、`device.`、`link.` は予約されています。SDK は `device.health` を登録し、`guide` があるときに `device.guide` も登録します。
- 実行制限は1〜600,000 ms、既定30,000 ms です。登録時のみ5,000 ms を加えます。登録全体が256 KiB を超える定義は実行対象からも外し、`onCommandsOmitted` で通知します。応答全体が96 KiB を超えた場合はエラーを返します。引数は必須・任意の型を確認し、宣言した項目だけを渡します。
- `LinkSession.run` はインスタンスごとに1回だけ呼びます。送信失敗時は接続を破棄するため、再接続には新しいインスタンスを作ります。
- `LinkSession` の任意の `onCommandEvent` では操作名と結果を確認できます。要求受信時は `received`、引数の検査後にアプリの処理を呼ぶときは `started`、処理後は `ok`、応答を破棄した場合は `dropped`、拒否時はエラーコードです。登録外の操作名は `unknown` です。引数と応答本文は通知しません。独自のエラーコードには個人情報を含めず、コールバックは短時間で終了してください。
- 常時接続は `GadgetService(store, device, commands = { listOf(read) })` をアプリのコルーチンで `run()` し、終了時に `stop()` を呼びます。現在の登録済み接続は `session` で参照できます。`LinkSession` を直接作り直す場合は同一の `CommandSlots` を渡すと、切断前の実行も含めて同時4件に制限できます。
- 障害報告は任意です。常駐サービスの実行全体を `store.crashReports.trackService { ... }` で囲み、同じ `crashReports` を Link に渡します。処理から漏れた例外の回数を記録し、次の登録成功後に送ります。例外の本文やスタックは送りません。`GadgetService` では `reportCrashes = true` でこれを有効化できます。同一の起動中に終了記録を残せなかった場合は原因を推定せずに扱います。

## チャットと添付

`link.sendAndWait(ChatMessage.Text("こんにちは"), sessionId = thread)` は `ChatResult` で送信状態、送信確認、途中までの回答、タスクの結果を返します。`ChatMessage.Image` と `ChatMessage.Voice` も指定できます。`sent == ChatSendState.UNKNOWN` は送信済みの可能性があります。自動で再送しないでください。別端末からの会話も表示する場合は、購読単位で `LiveUsers` と `LiveReplies` を作り、`subscribeChat` のイベントを `feed` に渡します。自分の送信前に `LiveUsers.beginSend()`、送信後に `finishSend(receipt)`、失敗時は `finishSend(null)` を呼び、戻り値の投稿を表示してください。

- `link.chat("こんにちは")` はメインチャットで自分の `message.user` に続く返信と、送信確認 ID から親子関係をたどれる返信を返します。他の利用者が送信した後も、受信中の返信は最後まで追います。表示できる文がないままタスクが完了した場合は空のリストを返します。ウィジェットや commentary だけを受け取ってタスク完了前に購読が切れた場合や、タスクが失敗した場合は `IOException`、全体の期限切れは `TimeoutCancellationException` です。同じ接続・同じチャットでの `chat()` は順番に処理します。順番待ちも `timeoutMs` に含まれ、待機中に期限が切れた要求は送信しません。
- `sessionId` にサイドチャット ID を指定すると、最初の購読が HTTP 404 の場合だけ、1回の送信でスレッドを作成して再購読します。`link.openSideChat(id).exists` は作成せずに存在を調べます。
- サイドチャットでは `chatHistory` によりセッション、端末、送信確認 ID、`root_message_execution_id` を照合します。照合中に新しい返信が届いたら取り直し、返信が落ち着いてから5秒以内に履歴が揃わなければ `IOException` を返します。
- 送信だけなら `sendChat`、WAV 音声ノートには `sendVoice(wavBytes, message = "要約して")`、画像には `sendImage(bytes, "image/png", message = "説明して")` を使います。添付は1バイトから2 MiB までで、画像は JPEG、PNG、GIF、WebP に対応します。音声ノートの `voice` を省略すると返信形式は Muse が決めます。
- 音声での返信は `voice = true` を指定し、返信の `messageId` を `streamTts` に渡して MP3 断片を受け取ります。`/api/voice/tts-stream` が HTTP 404 の場合だけ `/voice/tts-stream` を使います。

専用サイドチャットを複数ターンにわたり購読する場合は、同じ接続・同じスレッドで1個の `ReplayScope` を共有します。`subscribeChat` の `onOpen` で購読開始を確認し、同じコルーチンで次の順に処理します。

1. ターンごとに `val turn = MuseTurn(id, ownsChat = true, replayScope = scope)` を作り、受信イベントを `turn.feed(event)` に渡します。送信後は `turn.acknowledge(receipt)` で送信確認前に届いたイベントを反映します。
2. 同じターンで追質問するときは送信前に `turn.expectFollowUp()` を呼び、受信した追加の送信確認を `turn.acknowledge(receipt, followUp = true)` に渡します。`complete()` で応答完了、`settled()` で空応答の猶予時間の経過を判定できます。
3. ターンを終了するときは `turn.retire()` を呼びます。待機中のイベントは `scope.observeIdle(event, id)`、応答を待たない送信は `scope.retireRequest(receipt)` で記録します。記録した ID を持つ再送イベントは次のターンから除外されます。

## 音声・映像・ウェイクワード

`RealtimeVoiceCall` と `RealtimeVideoCall` の `run` は `VoicePcmSource` と `VoicePcmSink` を受け取ります。アプリで `AndroidMic24kCapture` と `AndroidPcm24kTrack` を用意します。WAV ファイルなら `WavAudio(input, output)` を入力と出力の両方に指定します。音声は 24 kHz、モノラル、PCM16LE です。録音するアプリだけが、アプリ側の `AndroidManifest.xml` に `<uses-permission android:name="android.permission.RECORD_AUDIO" />` を宣言し、録音前に実行時権限を取得します。通話終了後は入力と出力を閉じます。映像は `VideoH264Sink` を実装するか、`AndroidH264SurfaceDecoder.attachSurface` を使い、終了時に `release()` を呼びます。

`AvatarSync.sync` はアプリ専用の保存先に静止画と状態別 MP4 を同期します。静止画の希望サイズは `stillEdge`、明るい配色の優先は `preferLight` で選べます。`soundPlayCommand` は同じ VM の MP3（最大512 KiB）を取得し、30秒まで再生します。成功は再生開始を示します。サービスなど、音の再生中も存続する所有者が `AndroidSoundPlayer` を保持し、`commands = { listOf(soundPlayCommand(player)) }` で登録します。ダウンロード中と再生中の要求には `busy` を返します。通話開始時は `interrupt()` で取得中の要求と再生を止めます。`close()` は準備や再生を停止するため、プレーヤーの利用を終える時に呼びます。`WakeWordDetector` には 24 kHz のモノラル音声を `ShortArray` で渡し、終了時に `close()` を呼びます。

## ビルドと検証

JDK 17、Android SDK 35、Build Tools 36.0.0 を使用します。`./gradlew test lint assembleRelease` で検証し、各モジュールの `build/outputs/aar/` に AAR を出力します。Windows では `.\gradlew.bat` を使用します。
上流追随、Python 相互運用テスト、JNI の再生成は[検証手順](docs/muse-protocol-scope.md)にまとめています。

本体は [MIT](LICENSE) です。第三者のコード、モデル、テストベクターは [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。
