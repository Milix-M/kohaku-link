# こはく Link AI エージェント検証チェックリスト

PR 作成前・実機反映前にエージェントが確認する具体チェックリストです。

## 1. 変更前チェック
- [ ] 現在の作業ブランチと `git status` を確認した（`main` へ直接コミットしない）。
- [ ] 既存ローカル作業ツリーを基準にし、GitHub の旧版で上書きしていない。
- [ ] `android/release.jks` / `android/.sign` / Muse トークンの内容を表示・読み取りしない。

## 2. コード品質・UI 制約チェック
- [ ] Android の Kotlin・Java ソースに絵文字が **0 件**。
- [ ] `makeDialog(w, h)` の指定がすべて `w <= 754`・`h <= 368`（Echo Show 5 実効 `787×393 dp` 以内）。
- [ ] Live2D の基本構図（拡大率 4.12、X 0.47、Y −1.83）を維持している。
- [ ] パッケージ名と API 30 対応を維持し、バックアップ・平文通信・コンポーネントの公開範囲を広げていない。
- [ ] 天気表示や「字幕」履歴ボタンを復活させていない。
- [ ] `android/native-asr/build.sh` の NEON パッチ（`integer.rs` / `softmax`）と `speech.rs` の話者名解決（`mio` / `yamato`）が維持されている。
- [ ] シェルスクリプトが LF 改行かつ `bash -n` を通過する。

## 3. 自動テスト

リポジトリのルートで `bash scripts/verify.sh` を実行する。Git、Python 3、JDK 17（`javac` と `java`）、Node.js 22 または 24 が必要。基本検査はオフラインで動作し、必要なツールが欠けている場合は失敗する。

| ローカルでの再現方法 | 確認範囲 |
| --- | --- |
| `bash scripts/verify.sh static` | UI・音声・Manifest の制約、Git 管理ファイル、秘密情報のパターン、Bash・Python の構文、検査自体の回帰テスト |
| `bash scripts/verify.sh jvm` | `PcTargetTest`、`PhoneSetupServerTest`、`AmbientLightTest`、`android/test_wake.py`。実際の PC への送信やマイク入力は不要 |
| `bash scripts/verify.sh js` | JS 構文、スマホ設定、音声ゲート、発話・ウェイクワードなど。CI は Node 22 と 24 で実行 |
| `bash scripts/verify-android.sh` | Java・Kotlin のコンパイル、DEX、AAPT2、スマホ設定の生成、`MuseSkillsTest`、`VoiceLifecycleTest`、`KohakuPolicyTest`、`FamilyWakeTest`、`HomeLayoutTest` |
| `bash scripts/verify-native.sh` | ARMv7 ビルド、JNI 型・公開関数、QEMU 上の5話者合成と16 kHz 再認識、WebAssembly Worker |

下の2本は Linux x86_64 / WSL 用。依存ファイルの取得にネットワークを使用する。署名鍵、Muse アカウント、Cubism Core、実機は不要。Android の検査は共通の `android/build-base.sh` まで実行し、署名やインストールは行わない。

```bash
# ANDROID_HOME は Android SDK のルート。SDK Platform 35 と Build Tools 35.0.0 を使用
# ローカルで繰り返し検証する場合は CI 専用のキャッシュを指定できる
export KOHAKU_CI_MUSE_CACHE="$HOME/.cache/kohaku-ci/muse"
bash scripts/verify-android.sh

# NDK r28b、Rust 1.95.0、qemu-user が必要
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.1.13356709"
export RUSTUP_TOOLCHAIN=1.95.0
rustup toolchain install "$RUSTUP_TOOLCHAIN" --profile minimal --target armv7-linux-androideabi
bash scripts/verify-native.sh
```

### GitHub Actions

[AI Harness Checks](../../.github/workflows/harness-ci.yml) は PR、マージキュー、`main` への push、手動実行で各項目を並列検査する。毎週月曜 05:17（日本時間）の実行では Muse と音声モデルのキャッシュを使わず、取得元とハッシュを再確認する。通常実行でも使用前にハッシュを検証する。

- [ ] `harness` が成功した。集約対象に失敗・キャンセル・スキップがある場合は、該当ジョブのログを確認する。
- [ ] ワークフロー変更時は actionlint、シェルは ShellCheck、Python は Ruff の結果も確認する。条件とバージョンはワークフローの `static` ジョブにある。
- [ ] 静的検査はコード上の数値を確認する。実際の描画、実機での音声生成速度、Muse への接続は次の実機確認で扱う。

## 4. Echo Show 5 実機確認（`scripts/echo-verify.sh`）
- [ ] `adb devices -l` で接続先を確認し、`adb install -r` で上書きインストールした。
- [ ] 待機画面・メニュー・変更したダイアログのスクリーンショットを `/sdcard/` 経由で取得し、目視で見切れ・崩れがないことを確認した。
- [ ] 自動復帰を変更した場合、設定を開いて30秒後にタブを切り替え、さらに40秒後も設定が表示され、最後の操作から約1分でメニューも閉じて時計に戻ることを確認した。
- [ ] 自動復帰やスマホ設定を変更した場合、QR表示と変更確認がそれぞれ1分を過ぎても残り、変更をキャンセルした後のメニューは約1分で閉じることを確認した。
- [ ] スマホ設定の「ホーム」で配置を変え、本体確認前は反映されず、保存後に時計・メニューと最大4枠が画面に収まることを確認した。Muse の内容が設定ページや診断に含まれないことを確認した。
- [ ] 空のホームから「手帳」「音楽」「4分割」を試し、縦長の左右入れ替えと横長への変更で他の枠を上書きしないことを確認した。初期配置に戻した後も日付とメニューが見えることを確認した。
- [ ] 時刻付きの予定、終日予定を含む文章、長いリストで表示を確認し、ホームに収まらない部分もタップして全文を読めることを確認した。
- [ ] 予定などの自動更新が初期オフで、設定した枠だけが指定間隔で更新される。手動更新、失敗時の前回表示、表示消去、通話の優先、おやすみ中の停止、連携解除後の無効化を確認した。
- [ ] 音声通話で冒頭と後続文の順序、割り込み、読み上げオフの字幕を確認した。単発質問で途中の間が長い発話と短い発話も試した。
- [ ] 端末で声の登録・テスト・再起動後の検知・標準への切り替えを試し、登録中に発信しないことを確認した。
- [ ] 音声・ビデオ通話で接続待ちの発話が冒頭から一度だけ届き、取り消しやミュート後に次の通話へ持ち越されない。双方の字幕と通話上限での終話も確認した。
- [ ] 暗室と点灯時の待受表示、タップでの一時復帰、Android の明るさ設定が変化しないことを確認した。
- [ ] TTS 関連を変更した場合、`adb logcat -d -s KohakuSpeech:I` で生成時間（ms）とサンプル数を確認した（発話本文はログに出さない）。
- [ ] `adb logcat -d -s AndroidRuntime:E` にクラッシュが出ていない。

## 5. コミット・PR チェック
- [ ] CRLF のみのノイズ差分をステージしていない（`git diff --ignore-cr-at-eol` で実変更を確認）。
- [ ] `echo_lan_test.go`・`*.jks`・`.sign`・`*.apk`・`*.gguf`・`android/assets/live2d/` がステージされていない。
- [ ] 報告に **実機確認済み / 模擬テスト済み / 未確認** を明記した。
