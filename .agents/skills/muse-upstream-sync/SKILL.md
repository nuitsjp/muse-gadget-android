---
name: muse-upstream-sync
description: muse-gadget-android の上流差分を分類し、Kotlin・JNI・試験を更新して検証済みコミットを記録する。
---

1. `docs/muse-protocol-scope.md` に従い、対象 SHA で `check_upstream.py` の差分と分類を確認する。管理リポジトリの上流作業ツリーでは `MUSE_SDK_DIR` を設定し、`--no-fetch --target HEAD` を指定する。
2. 上流と同じコミットでも `verify_interop.py --commit "$TARGET_COMMIT" --contracts-only` で機能・試験の対応を確認する。`UP_TO_DATE` は上流に差分がないことだけを示す。未実装項目や実機未確認の記録は消さない。`unknown` は規則を見直し、`in_scope` と `review_test` を確認して変更を反映する。配布する JNI やモデルに変更があれば両 ABI を再生成し、帰属表示を確認する。
3. `EXCLUDED_ONLY` でもツリー監査、相互運用、単体テスト、Lint、release AAR ビルドを実行する。失敗時は検証済みコミットを進めない。
4. Linux での公式実装との比較も通過し、上流コミットが変わった場合に `--set-baseline` で更新し、差分と相互運用を再確認する。公開やタグ作成は含まない。

実機の認証情報に触れず、上流のシェルスクリプトは実行しない。
