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
`device.guide` は Markdown と任意の構造化 capabilities を返す。
端末固有の処理と実行時権限の取得はアプリに置く。

## 検証手順

リポジトリ直下で JDK 17、Android SDK 35、Build Tools 36.0.0、Git、uv を使用する。
管理リポジトリの上流作業ツリーは読み取り専用で、対象コミットに一致し未変更であること。
上流のシェルスクリプトを実行しない。実機の認証情報は使わない。テストは合成データとループバックで実行する。

```powershell
$env:MUSE_SDK_DIR = (Resolve-Path ../muse-gadget-sdk).Path
$sha = git -C $env:MUSE_SDK_DIR rev-parse HEAD
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --diff
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --audit-tree
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha
.\gradlew.bat test lint assembleRelease
```

単独でクローンした場合は `MUSE_SDK_DIR` を設定せずに `verify_interop.py` を実行すると、検証対象を `.cache/muse-gadget-sdk` に取得する。
指定した上流ツリーでは自動 checkout を行わない。
上流のファイル分類だけでは、既存の API に抜けている引数を発見できない。`tools/interop/contracts.py` が公式 Python の公開関数、引数、イベント、CLI オプション、テスト名を抽出し、`upstream/contracts.txt` と照合する。各機能に対応する Kotlin の宣言と試験名は `FEATURES` で管理する。差分を確認し、移植または対象外の理由を記録し、実装と試験を更新してから一覧を生成し直す。名前の照合だけで動作の一致とは判定しない。

```powershell
uv run --frozen --project tools/interop python tools/interop/contracts.py $env:MUSE_SDK_DIR > upstream/contracts.txt
```

`verify_interop.py` は Kotlin/JVM 検証プロセスと公式 Python を接続し、ペアリング、VM 選択、拒否対象証明書、Noise、RTC、音声、チャットを照合する。
`link_peer.py` は模擬 VM としてローカルの WebSocket 上で登録、コマンドのエラー詳細、音の重複要求拒否、ストリームのキャンセルとペアリング解除を検証する。音声出力にはテスト用実装を使う。

- `voice_peer.py` で通話の指定先、準備応答、入力保留、音声と字幕の順序、通話終了とストリームの読み切りを検証する。会話先が違う場合や準備前に停止した場合も同じ応答を公式 `VoiceCall.run` に渡して比較する。
- `chat_peer.py` で親 ID のないメインの応答、新規スレッド作成、履歴照合中の追加応答、WAV と画像の送信、TTS の HTTP 404 時の切り替えを検証する。2 MiB の音声・画像はそれぞれ 16 KiB 以下の断片から復元し、送信前のデータと比較する。追質問と過去ターンの除外は上流 Python とイベントごとに照合する。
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

変更を反映して全検証を通過したら、次のコマンドで検証済みコミットを更新する。

```powershell
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --set-baseline $sha
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target HEAD
uv run --frozen --project tools/interop python tools/interop/verify_interop.py
```

公開設定の変更、タグの push、JitPack での取得、利用アプリの切り替えは別作業。
