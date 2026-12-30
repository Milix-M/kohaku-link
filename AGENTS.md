# AGENTS.md — こはく Link AI Agent Harness

このリポジトリ（**こはく Link** / `jp.kohaku.roomlink`）で作業するすべての AI コーディングエージェント向けの運用ルール・不変条件・検証手順です。

## 1. プロダクト概要とターゲット実機

- **目標**: PC 不要のスタンドアロンで動く、Live2D キャラクター「こはく」付きスマートディスプレイ兼 AI コンパニオン（AI バックエンドは Muse 優先、声は端末内 `chibi-tts` の「こはく」を維持）。
- **主要ターゲット実機**:
  - Amazon Echo Show 5 第2世代（コードネーム `cronos`）
  - LineageOS 18.1 / Android 11（API 30）/ 32-bit ARMv7（`armeabi-v7a`）/ RAM 約 1 GB
  - 物理画面: **`960×480 px`**・密度 **`195 dpi`**（実効 **`787×393 dp`**）
  - 接続: ワイヤレス ADB（接続先は変わるため必ず `adb devices -l` で確認）
  - 上部マイクボタンは OS 側で電源ボタン動作のまま維持する（ユーザー判断）。

## 2. 絶対に守る不変条件（Hard Rules）

### セキュリティ・実機保護
1. **署名鍵・トークン・秘密情報の保護**:
   - `android/release.jks`、`android/.sign` の内容を **絶対に読み取り・表示・出力・コミットしない**。
   - Muse SDK トークン（`mgst_*`）、API キー、ユーザー音声・写真をログ・チャット・Git に残さない。
   - `echo_lan_test.go` はローカル検証専用ファイルであり、コミットに含めない。
2. **実機データと OS の保護**:
   - パッケージ名 `jp.kohaku.roomlink` と既存署名鍵を必ず維持し、上書きインストール（`adb install -r`）のみ行う。
   - 勝手にアンインストール・データ消去・OS 改造・root 操作・初期化を行わない（Muse ペアリング維持＋純正 Alexa 復帰可能性の保全）。
3. **安全なコマンド実行ポリシー**:
   - LLM の返答本文をそのまま端末操作コマンドとして実行しない（検証済みの `KohakuSkills` または明示パーサーのみ許可）。
   - 失敗した外部操作を自動再送しない。Muse への依頼を勝手に別 AI へ転送しない。
   - 送信前の写真確認や、待受中遠隔操作・通知・予定照会の初期オフを維持する。

### UI / UX・Live2D ルール
4. **設計原則**: 「不要なセカンダリラベルや説明を避ける。レイアウトに説明させる」
5. **絵文字禁止**: UI テキストや Kotlin / Java ソースに絵文字（`🎙` `⏱` `📷` `☀` 等）を使用しない。アイコンは `NativeUi.IconView` の Canvas ベクター描画を使う。
6. **Echo Show 5 見切れ防止**: 全ダイアログは **`754×368 dp` 以下** に収める（画面高さ `393 dp` を超えると必ず見切れる）。
7. **Live2D バストアップ構図の維持**: 待機画面のこはくは元のバストアップ比率（`scale ≈ 4.12f, offsetX ≈ 0.47f, offsetY ≈ -1.83f`）を維持し、勝手に縮小・変更しない。
8. **タイポグラフィ**: 時計・数値は `Outfit`、日本語 UI は `Zen Maru Gothic`（`android/assets/fonts/`）を使用する。
9. **不要機能の復活禁止**: 天気表示機能、メニューの「字幕」履歴ボタン、モード切替、眠そう／居眠り演出は追加・復活させない（発話と同期するライブ返答テキスト表示は維持）。

### 音声・パフォーマンスルール
10. **ネイティブ TTS / ASR 高速化の維持**:
    - `android/native-asr/build.sh` で `chibi_core::integer::Matrix` を 4 スレッド ARMv7 NEON `kohaku_linear` にルーティングし、`chibi-tts` の `softmax` も NEON `kohaku_expsum` を使用する。
    - `android/native-asr/speech.rs` では話者をインデックス決め打ちにせず名前（`"mio"` / `"yamato"`）で解決し、専用 TTS スレッドのワーカープールをチャンク間で破棄しない。
    - Echo Show 5 実機で `chibi-tts` の生成速度が実時間比 **0.5 倍以下**（目安: 11〜12 文字で 700 ms 前後）を維持すること。

### Git 運用ルール
11. **破壊的操作・無断プッシュの禁止**:
    - `git reset --hard`、`git clean` は実行しない。
    - GitHub への push や PR 作成はユーザーの依頼時にのみ行う。
    - 改行コード（CRLF）のみの差分や生成物（`dist/`, `*.apk`, `*.gguf`, `android/assets/live2d/`）をコミットに混ぜない。

## 3. リポジトリ構成（Native v2 基準）

| パス | 役割 |
| --- | --- |
| `android/kotlin/NativeApp.kt` | 画面全体・会話制御・Muse 統合・各種ダイアログ |
| `android/kotlin/NativeUi.kt` | 共通 UI 部品・フォント読込・Canvas ベクターアイコン |
| `android/kotlin/Live2DView.kt` | OpenGL ES 2.0 Live2D バストアップ描画・物理・表情・背景 |
| `android/kotlin/SpeechEngine.kt` | 先読み付き TTS 合成・`AudioTrack` 再生・口パク RMS・合図音 |
| `android/kotlin/VoiceLoop.kt` | 16 kHz ウェイクワード検出・発話終端検出 |
| `android/kotlin/KohakuPolicy.kt` | 発話チャンク分割・表情判定・ローカル定型コマンド |
| `android/kotlin/KohakuStore.kt` | タイマー・予定・買い物リストのローカル永続化 |
| `android/muse/` | `muse-gadget-android v0.4.0` 連携（`MuseLink.kt`, `MuseCall.kt`, `KohakuSkills.kt`） |
| `android/src/` | Android エントリポイント（`Main.java`）、`EchoPlatform.java`、`LocalSpeech.java`、`Live2DNative.java` 等 |
| `android/native-asr/` | Rust + ARMv7 NEON JNI（`chibi-asr`, `chibi-yomi`, `chibi-tts`） |
| `android/native-live2d/` | C++ OpenGL ES 2.0 + Cubism 4 Native Core JNI レンダラー |
| `android/tests/` | JVM 単体テスト（`EchoApiTest`, `PhoneSetupServerTest`, `MuseSkillsTest`） |
| `scripts/` | AI ハーネス検証スクリプト（`check-harness.py`, `verify.sh`, `echo-verify.sh`） |

## 4. 標準ワークフロー（ビルド・検証・実機確認）

### 静的ハーネス検査＆単体テスト（変更のたびに実行）
```bash
bash scripts/verify.sh
```

### APK ビルド（WSL / Linux 環境）
通常の Gradle ではなく `android/build-apk.sh` を使用する。ビルドスクリプト編集時は CRLF を混入させないこと。
```bash
cd android
bash build-apk.sh
```
- 出力先: `dist/Kohaku-Link-*.apk`（既存鍵で v3 署名・`apksigner verify` 済み）
- Windows PowerShell から WSL を呼ぶ場合は、`tr -d '\015' | bash -s` で CRLF を除去する。

### Echo Show 5 実機検証
```bash
bash scripts/echo-verify.sh --out /tmp/kohaku-verify
# 上書きインストール付き:
bash scripts/echo-verify.sh --install dist/Kohaku-Link-2.0.0-native.apk --out /tmp/kohaku-verify
```
- **注意（PowerShell）**: `adb exec-out screencap -p > file.png` は UTF-16LE に壊れるため禁止。必ず `adb shell screencap -p /sdcard/cap.png` → `adb pull` を使うこと。
- **注意（UI ダンプ）**: `GLSurfaceView` 連続描画中は `uiautomator dump` がアイドル待ちでタイムアウトする。視覚確認はスクリーンショット（`screencap`）と座標タップで行う。

## 5. 報告フォーマット

作業完了報告では必ず以下の 3 区分を明記する：
- **実機確認済み**: Echo Show 5 実機で動作・画面・ログ（TTS ms 等）を確認した項目
- **模擬テスト済み**: `scripts/verify.sh`・JVM/JS テスト・静的チェックで確認した項目
- **未確認**: 実機や長時間稼働で未検証の項目

詳細なチェック項目は `docs/ai-harness/CHECKLIST.md` を参照すること。
