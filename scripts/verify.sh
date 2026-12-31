#!/usr/bin/env bash
# Offline checks. Each group is also an independent GitHub Actions job.
set -euo pipefail
cd "$(dirname "$0")/.."

verify_static() {
  python3 scripts/check-harness.py --strict
  python3 -m py_compile ./*.py android/*.py android/{muse,chibi}/*.py scripts/*.py
  python3 -m unittest discover -s scripts -p 'test_*.py' -v
}

verify_jvm() (
  # These tests use only the JDK. Never gate them on org.json or an APK build.
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  javac -encoding UTF-8 -d "$tmp" \
    android/src/{AmbientLight,PcTarget,PhoneSetupServer}.java \
    android/tests/{AmbientLightTest,PcTargetTest,PhoneSetupServerTest}.java
  for suite in AmbientLightTest PcTargetTest PhoneSetupServerTest; do
    java -ea -cp "$tmp" "jp.kohaku.roomlink.$suite"
  done
  python3 android/test_wake.py
)

verify_js() {
  for file in ./*.js android/*.js android/muse/*.js android/chibi/*.mjs; do
    node --check "$file"
  done
  node --test ./*.test.js gatecheck.js android/*.test.mjs
}

case "${1:-all}" in
  static) verify_static ;;
  jvm) verify_jvm ;;
  js) verify_js ;;
  all)
    verify_static
    verify_jvm
    verify_js
    if [[ -f android/assets/chibi/worker.mjs ]]; then
      node --test android/chibi/worker.test.mjs
    fi
    ;;
  *) echo "Usage: bash scripts/verify.sh [all|static|jvm|js]" >&2; exit 2 ;;
esac
