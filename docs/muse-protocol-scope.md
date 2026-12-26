# 上流の追随範囲と検証

## 更新対象の判断

`upstream/muse-gadget-sdk.json` の `baselineCommit` はこのライブラリで検証を終えたコミットを示す。
`scopeRules` は上から最初に一致した規則を使う。ファイルを追加・移動した上流変更では、まず分類を見直す。
この文書や README に検証済みの SHA を転記しない。

| 区分 | 確認対象 |
|---|---|
| `in_scope` | Linux の BLE、Device API、Noise、Link、コマンド契約、チャット、音声、RTC、ウェイクワード、公式ベクター。Android の対応箇所とテストを更新する。 |
| `review_test` | 上流の仕様・テスト・ライセンス、CLI とサンプルの引数と既定動作、診断・ネットワーク・対話操作、ESP32 のチャット、字幕、アバターの更新、障害報告、音声の開始と再生。通信仕様や配布条件が変わる場合に該当箇所へ反映する。 |
| `excluded` | MCU 中継、Linux のプロセス制御・任意のファイル操作、端末固有の UI など。 |
| `unknown` | 既存規則に一致しないパス。内容を調べて分類してから再監査する。 |

`commands.py` と `executor.py` は定義・型・制限値の変更を見るために追跡する。
シェル実行、`file.read`、`file.write` は提供しない。`sound.play` は許可したセッションの VM 内の MP3 を取得し、メモリ上で扱う。
`device.health` は SDK に組み込む。`device.guide` はガイド指定時だけ登録し、Markdown と任意の構造化 capabilities を返す。
端末固有の処理と実行時権限の取得はアプリに置く。

## Linux の操作と Android の対応

公開 API と既定値の変更は[移行手順](migration.md)も更新する。試験ファイルと Android 側の実装・試験の対応は [FEATURES](../tools/interop/contracts.py) の同じ行で管理する。ひとつの行は同じ機能を扱う複数のファイルを含み、Linux で実施する全テストが Android でも同名で動くという意味は持たない。

| 操作・オプション | Android で利用する機能と相違点 |
|---|---|
| `pair`、`--timeout`、`--force`、`info`、`unpair` | `AndroidBlePairingServer.start`、`GadgetStateStore.loadOrCreateIdentity`、`loadPairing`、`unpairIfOwner`。広告・権限・名前の復元は Android の制約を受ける。 |
| `run`、`--run-as`、`--verbose` | `GadgetService` と登録した `Command`。実行権限はアプリの UID。プロセスのユーザー変更や Linux サービス起動は行わない。状態は `ServiceEvent` で受け取る。 |
| `doctor` | `checkCredentials`、`diagnose`、`checkAudio`、`WakeWordDetector.selfCheck`。OS のサービスマネージャーの代わりにアプリでサービスの稼働を確認する。 |
| `chat`、`send-user-msg`、`--session-id`、`--wait`、`--image` | `subscribeChat`、`LiveUsers`、`LiveReplies`、`MuseTurn`、`sendAndWait`。端末の編集・描画・履歴スクロールは利用アプリで実装する。 |
| `voice-call`、`--vm-id`、`--app-id`、`--thread-id` | `withCallSession`、`RealtimeVoiceCall`、`RealtimeVideoCall`。VM は完全一致で選ぶ。 |
| `--live`、`--in-wav`、`--out-wav`、`--full-duplex`、`--mic-threshold`、`--mic-stats`、`--idle-timeout`、`--overall-timeout` | `AndroidMic24kCapture`、`AndroidPcm24kTrack`、`WavAudio`、各通話の引数。閾値の統計は音声通話で取得する。 |
| `--wake-word`、`--wake-model`、`--wake-sensitivity`、`--wake-timeout` | `WakeWordDetector`、`listenForCalls`。起動語を使わない場合は検出器を起動しない。 |
| `--video-out`、`--video-player` | `VideoStream`、`VideoOutputs`、`AndroidH264SurfaceDecoder`。外部プレイヤーの生成・回収は行わない。 |
| Linux の例と ESP32 | 外部リングの HTTP 受信とコマンド監査のサンプルは各利用アプリの処理。投稿は `sendChat`、許可判定は `Command` のハンドラーで行う。ESP32 のチャット・効果音・アバター・起動語などの通信とデータ形式を追跡する。 |

MCU の中継、別製品のスマホアプリ、ボードごとの入出力・描画、OS ごとのインストール手順やサービス定義は配布する AAR に含めない。VM のデータに対する HTTP 要求と、Android 端末のファイル操作は別の権限を持つ。

ESP32 の起動語からの通話開始は、Android では `listenForCalls` の `onWake` 内で通話を開始する処理に対応する。通話中は再検出せず、待機を無効にするときは親のジョブをキャンセルする。端末ロック時の発信制御はアプリで行う。ボード別のエコー除去、RAM 配分、字幕用フォントは Android のモデルや推論処理には影響しない。Linux の `nmcli` の表示言語に依存しない SSID 取得も Android では使わない。

RTC は JOIN の IPv4・IPv6 で接続を開始し、同じ期限内に DNS で判明した別のアドレスも試す。映像通話では DNS が遅い場合、同一アドレスの重複、接続確定前の TCP 切断をループバックで検証する。WAV は長さが未確定な入力と途中で切れた入力についても公式 Python とフレーム単位で比較する。

## 検証手順

リポジトリ直下で JDK 17、Android SDK 35、Build Tools 36.0.0、Git、uv を使用する。
`JAVA_HOME` に JDK 17 を設定し、ホスト JVM 用の Opus JNI をビルドする C コンパイラ（Linux は `cc`、Windows は MinGW-w64 の `gcc`、明示指定は `CC`）を用意する。`MUSE_SDK_DIR` に指定する作業ツリーは読み取り専用で、対象コミットに一致し未変更であること。
上流のシェルスクリプトを実行しない。実機の認証情報は使わない。テストは合成データとループバックで実行する。

```powershell
$env:MUSE_SDK_DIR = (Resolve-Path ../muse-gadget-sdk).Path
$sha = git -C $env:MUSE_SDK_DIR rev-parse HEAD
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --diff
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --audit-tree
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --contracts-only
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --linux-reference ./build/linux-reference.json
.\gradlew.bat test lint assembleRelease
```

Linux 上で全試験を行うときは `--linux-reference` を省略する。Linux のシステムライブラリに libopus と curses が必要。別の OS で実行する場合は、同じコミットを展開した Linux 環境で次の JSON を作り、上記のパスに置く。省略した場合は Linux 専用の比較が `SKIP` となるため、配布前の合格として扱わない。

```bash
mkdir -p build
sha=$(git -C "$MUSE_SDK_DIR" rev-parse HEAD)
PYTHONPATH="$MUSE_SDK_DIR/linux/src" uv run --frozen --project tools/interop python tools/interop/linux_reference.py "$sha" > build/linux-reference.json
```

単独でクローンした場合は `MUSE_SDK_DIR` を設定せずに `verify_interop.py` を実行すると、検証対象を `.cache/muse-gadget-sdk` に取得する。
指定した上流ツリーでは自動 checkout を行わない。
上流のファイル分類だけでは、既存の API に抜けている引数を発見できない。`tools/interop/contracts.py` が公式 Python の公開関数、引数、イベント、CLI オプション、テスト名と Android の `@Test` メソッド名を抽出し、`upstream/contracts.txt` と照合する。各機能に対応する Kotlin の宣言と試験名は `FEATURES` で管理する。`--contracts-only` を使うと、同じコミットに対しても JDK なしでこの照合を実行できる。追加された Linux の試験ファイルは対応行に登録する。差分を確認し、移植または対象外の理由を記録し、実装と試験を更新してから一覧を生成し直す。名前の照合だけで動作の一致とは判定しない。

```powershell
uv run --frozen --project tools/interop python tools/interop/contracts.py $env:MUSE_SDK_DIR > upstream/contracts.txt
```

`verify_interop.py` は Kotlin/JVM 検証プロセスと公式 Python を接続し、ペアリング、VM 選択、拒否対象証明書、Noise、RTC、音声、チャットを照合する。
`link_peer.py` は模擬 VM としてローカルの WebSocket 上で登録、コマンドのエラー詳細、音の重複要求拒否、ストリームのキャンセルとペアリング解除を検証する。音声出力にはテスト用実装を使う。

- `linux_reference.py` で公式 Service の VM 起動間隔、所有者交代、再試行、接続アプリ ID を照合する。公式 `LiveUsers` と `LiveReplies` の購読結果を投稿ごとに比較し、公式 `VideoCall.run` を同じ模擬メディアサーバーに接続する。
- `voice_peer.py` で通話の指定先、準備応答、入力保留、音声と字幕の順序、通話終了とストリームの読み切りを検証する。会話先が違う場合や準備前に停止した場合も同じ応答を公式 `VoiceCall.run` に渡して比較する。
- `chat_peer.py` で親 ID のないメインの応答、新規スレッド作成、履歴照合中の追加応答、WAV と画像の送信、TTS の HTTP 404 時の切り替えを検証する。`sendAndWait` の送信状態、部分回答、空回答、タスク失敗、VM 側の履歴ページ・範囲取得・分割アップロードも確認する。2 MiB の音声・画像はそれぞれ 16 KiB 以下の断片から復元し、送信前のデータと比較する。追質問と過去ターンの除外は上流 Python とイベントごとに照合する。
- `avatar_peer.py` で Range 応答の欠落・不一致、サイズ超過、転送途中の変更が既存ファイルと更新番号を上書きしないことを確認する。
- `video_peer.py` で TCP と UDP の接続、接続中の中止、切断要求、キャンセル、相手の BYE、無音による終了を検証する。各通話についてメディアの解放と終了要求の回数を確認する。

`media-rtc/src/test/resources/vectors/` の2ファイルは公式ベクターが変わったときに同名ファイルを更新する。
それ以外のベクターは実行時に上流から直接読む。挙動が食い違う場合は対象コミットの公式ベクターと Python 実装で再現させる。

## ネイティブ再生成

JNI、ビルド設定、依存関係、モデルまたは推論処理の変更時は、該当するスクリプトを実行する。
NDK r28c (28.2.13676358) で検証。ダウンロードした依存ファイルを SHA-256 で検査し、2 ABI のライブラリを各モジュールの `src/main/jniLibs` へ出力する。

```powershell
uv run --frozen --project tools/interop python scripts/build_opus.py
uv run --frozen --project tools/interop python scripts/build_wakeword.py --commit $sha
```

`licenses/` 内の同梱文書も比較し、モデル変更時には `esp32/components/muse_wakeword/models/ATTRIBUTION.md` の変更を反映する。
再生成後は上の検証を再実行する。端末での録音・再生・デコード・BLE 通知と実際の検出精度は JVM テストの対象外。

## 発行前の確認

```powershell
.\gradlew.bat "-PreleaseVersion=v0.1.0" "-Dmaven.repo.local=$PWD/build/m2" publishToMavenLocal
```

上記のバージョンは例。別の Android プロジェクトでこのディレクトリだけから対象グループを解決し、R8 を有効にした APK を作る。
`media-rtc` が同じ版の `core` を解決し、APK に両 ABI の JNI と各モジュールのライセンスが入ることを確認する。
特に `wakeword` には推論ランタイムに加え、前処理で使う Kiss FFT の表示も必要になる。

APK を `armeabi-v7a` と `arm64-v8a` でそれぞれ起動し、実際に選択された ABI を確認する。
合成データでペアリング情報の保存と削除、公式 Pairing v5 ベクター、Noise XX の接続と送受信、
無音入力でのウェイクワード推論、Opus の符号化と復号、MP3 再生、チャットの表示文抽出を試す。
検証アプリが録音権限を宣言しない場合、APK に `RECORD_AUDIO` が含まれないことも確認する。
MP3 は再生中の重複要求、制限時間での停止、準備中と再生中の `close()`、終了後の再生拒否を確認する。
BLE は広告開始の通知、停止時と Bluetooth を無効にしてから停止した場合の再有効化後の名前を確認する。
[エミュレーターの BLE 対応](https://developer.android.com/studio/run/emulator-networking)は API 31 以降。2 台で確認する場合は、受信側でサービス UUID とメーカー情報を照合し、GATT 通知から `get_device_info` の応答を復元する。送信側の初期名が空白なら広告に端末名が含まれないことも確認する。
H.264 は 3 バイトと 4 バイトの開始コードを含む Annex B の映像を Surface に渡し、復号されたフレーム数を確認する。
実機の BLE 通知、録音、検出精度や実際の VM への接続は合成データの試験では確認できない。

上流のコミットが変わり、変更を反映して Linux での比較を含む全検証を通過したら、次のコマンドで検証済みコミットを更新する。

```powershell
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --set-baseline $sha
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target HEAD
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --linux-reference ./build/linux-reference.json
```

公開設定の変更、タグの push、JitPack での取得、利用アプリの切り替えは別作業。
