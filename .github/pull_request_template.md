## 概要

<!-- 変更の目的と内容を簡潔に記載 -->

## 確認結果

### 実機確認済み（Echo Show 5）
- [ ] `adb install -r` による上書きインストール・起動（Muse ペアリング維持）
- [ ] 待機画面・変更ダイアログのスクリーンショット目視確認（見切れ・文字崩れなし）
- [ ] TTS / 音声応答の確認（必要時: `KohakuSpeech` の生成 ms を記録）

### 模擬テスト済み
- [ ] `bash scripts/verify.sh`（静的検査・JVM・ウェイクワード・JavaScript）が通過
- [ ] GitHub Actions の `harness`（Android・Muse・ARMv7 音声を含む）が成功

<!-- 個別ジョブの再現手順は docs/ai-harness/CHECKLIST.md を参照 -->

### 未確認
- <!-- 未検証の項目があれば明記 -->

## ハーネス・セキュリティチェック
- [ ] 署名鍵（`release.jks` / `.sign`）・トークン・`echo_lan_test.go`・ビルド生成物が含まれていない
- [ ] UI コードに絵文字が含まれていない
- [ ] 変更したダイアログが `754×368 dp` 以内に収まっている
