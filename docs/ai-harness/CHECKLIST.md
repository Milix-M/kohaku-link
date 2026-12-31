# こはく Link AI エージェント検証チェックリスト

PR 作成前・実機反映前にエージェントが確認する具体チェックリストです。

## 1. 変更前チェック
- [ ] 現在の作業ブランチと `git status` を確認した（`main` へ直接コミットしない）。
- [ ] 既存ローカル作業ツリーを基準にし、GitHub の旧版で上書きしていない。
- [ ] `android/release.jks` / `android/.sign` / Muse トークンの内容を表示・読み取りしない。

## 2. コード品質・UI 制約チェック（`scripts/check-harness.py` で自動検査）
- [ ] `android/kotlin/*.kt`・`android/src/*.java` に絵文字が **0 件**。
- [ ] `makeDialog(w, h)` の指定がすべて `w <= 754`・`h <= 368`（Echo Show 5 実効 `787×393 dp` 以内）。
- [ ] Live2D バストアップ構図（`Live2DView.kt`）を意図せず変更していない。
- [ ] 天気表示や「字幕」履歴ボタンを復活させていない。
- [ ] `android/native-asr/build.sh` の NEON パッチ（`integer.rs` / `softmax`）と `speech.rs` の話者名解決（`mio` / `yamato`）が維持されている。
- [ ] シェルスクリプトが LF 改行かつ `bash -n` を通過する。

## 3. 自動テスト（`scripts/verify.sh`）
- [ ] `python3 scripts/check-harness.py` が PASS。
- [ ] Python ビルドスクリプト群が `py_compile` を通過。
- [ ] 利用可能な環境で JVM 単体テスト 3 件（`EchoApiTest`, `PhoneSetupServerTest`, `MuseSkillsTest`）が PASS。

## 4. Echo Show 5 実機確認（`scripts/echo-verify.sh`）
- [ ] `adb devices -l` で接続先を確認し、`adb install -r` で上書きインストールした。
- [ ] 待機画面・メニュー・変更したダイアログのスクリーンショットを `/sdcard/` 経由で取得し、目視で見切れ・崩れがないことを確認した。
- [ ] 自動復帰を変更した場合、設定を開いて30秒後にタブを切り替え、さらに40秒後も設定が表示され、最後の操作から約1分でメニューも閉じて時計に戻ることを確認した。
- [ ] 自動復帰やスマホ設定を変更した場合、QR表示と変更確認がそれぞれ1分を過ぎても残り、変更をキャンセルした後のメニューは約1分で閉じることを確認した。
- [ ] TTS 関連を変更した場合、`adb logcat -d -s KohakuSpeech:I` で生成時間（ms）とサンプル数を確認した（発話本文はログに出さない）。
- [ ] `adb logcat -d -s AndroidRuntime:E` にクラッシュが出ていない。

## 5. コミット・PR チェック
- [ ] CRLF のみのノイズ差分をステージしていない（`git diff --ignore-cr-at-eol` で実変更を確認）。
- [ ] `echo_lan_test.go`・`*.jks`・`.sign`・`*.apk`・`*.gguf`・`android/assets/live2d/` がステージされていない。
- [ ] 報告に **実機確認済み / 模擬テスト済み / 未確認** を明記した。
