# Copilot / PR Review Instructions

Follow all project invariants in `AGENTS.md` and `docs/ai-harness/CHECKLIST.md`.

Key review checks for every PR:
1. No secrets, signing keys (`*.jks`, `.sign`), Muse tokens (`mgst_*`), or `echo_lan_test.go`.
2. Zero emojis in `android/kotlin/` and `android/src/` (use Canvas vector icons in `NativeUi.kt`).
3. Every Echo Show 5 dialog stays within `754x368 dp` (physical screen `960x480 px` at `195 dpi` = `787x393 dp`).
4. Live2D bust-up framing (`Live2DView.kt`) and ARMv7 NEON TTS routing (`android/native-asr/build.sh`, `speech.rs`) remain intact.
5. `bash scripts/verify.sh` passes without errors.
