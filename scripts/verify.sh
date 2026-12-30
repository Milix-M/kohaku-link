#!/usr/bin/env bash
# One-command AI harness verification for Kohaku Link (local & CI).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "== [1/4] AI Harness Guardrails =="
python3 scripts/check-harness.py --root "$ROOT"

echo ""
echo "== [2/4] Python Script Syntax (py_compile) =="
PY_FILES=()
for f in build.py android/prepare-assets.py android/phone.py android/mobile.py android/muse/build.py scripts/check-harness.py; do
  if [ -f "$f" ]; then
    PY_FILES+=("$f")
  fi
done
if [ "${#PY_FILES[@]}" -gt 0 ]; then
  python3 -m py_compile "${PY_FILES[@]}"
  echo "PASS  py_compile (${#PY_FILES[@]} files)"
else
  echo "SKIP  no Python files matched"
fi

echo ""
echo "== [3/4] JVM Unit Tests =="
JSON_JAR="${KOHAKU_JSON_JAR:-}"
if [ -z "$JSON_JAR" ] && [ -f "$ROOT/../tooling/online-check/json.jar" ]; then
  JSON_JAR="$ROOT/../tooling/online-check/json.jar"
fi
MUSE_CACHE="${KOHAKU_MUSE_CACHE:-$HOME/kohaku-muse}"

if command -v javac >/dev/null 2>&1 && [ -n "$JSON_JAR" ] && [ -f "$JSON_JAR" ] && [ -d "$ROOT/android/tests" ]; then
  TMP_DIR="$(mktemp -d)"
  trap 'rm -rf "$TMP_DIR"' EXIT
  CP="$JSON_JAR"
  if [ -d "$ROOT/android/classes" ]; then
    CP="$CP:$ROOT/android/classes"
  fi
  if [ -d "$MUSE_CACHE" ]; then
    for j in "$MUSE_CACHE"/*.jar; do
      [ -f "$j" ] && CP="$CP:$j"
    done
  fi
  TEST_SRCS=()
  RUN_CLASSES=()
  for pair in \
    "android/src/EchoApi.java:android/tests/EchoApiTest.java:jp.kohaku.roomlink.EchoApiTest" \
    "android/src/PcTarget.java:android/tests/PcTargetTest.java:jp.kohaku.roomlink.PcTargetTest" \
    "android/src/PhoneSetupServer.java:android/tests/PhoneSetupServerTest.java:jp.kohaku.roomlink.PhoneSetupServerTest"; do
    IFS=: read -r src tst cls <<< "$pair"
    if [ -f "$src" ] && [ -f "$tst" ]; then
      TEST_SRCS+=("$src" "$tst")
      RUN_CLASSES+=("$cls")
    fi
  done
  if [ -f "android/tests/MuseSkillsTest.java" ] && [ -d "$MUSE_CACHE" ] && compgen -G "$MUSE_CACHE/*.jar" >/dev/null; then
    TEST_SRCS+=("android/tests/MuseSkillsTest.java")
    RUN_CLASSES+=("jp.kohaku.roomlink.MuseSkillsTest")
  fi
  if [ "${#RUN_CLASSES[@]}" -gt 0 ]; then
    javac -cp "$CP" -d "$TMP_DIR" "${TEST_SRCS[@]}"
    for cls in "${RUN_CLASSES[@]}"; do
      java -cp "$TMP_DIR:$CP" "$cls"
    done
    echo "PASS  JVM tests (${#RUN_CLASSES[@]} suites)"
  else
    echo "SKIP  no runnable JVM test suites found"
  fi
else
  echo "SKIP  JVM tests (set KOHAKU_JSON_JAR to run EchoApiTest/PhoneSetupServerTest/MuseSkillsTest)"
fi

echo ""
echo "== [4/4] JavaScript Unit Tests =="
if command -v node >/dev/null 2>&1; then
  JS_TESTS=()
  for f in *.test.js android/*.test.mjs; do
    [ -f "$f" ] && JS_TESTS+=("$f")
  done
  if [ -f "android/assets/chibi/worker.mjs" ]; then
    for f in android/chibi/*.test.mjs; do
      [ -f "$f" ] && JS_TESTS+=("$f")
    done
  fi
  if [ "${#JS_TESTS[@]}" -gt 0 ]; then
    if node --test "${JS_TESTS[@]}"; then
      echo "PASS  Node tests (${#JS_TESTS[@]} files)"
    else
      echo "FAIL  Node tests failed" >&2
      exit 1
    fi
  else
    echo "SKIP  no JS tests found"
  fi
else
  echo "SKIP  node not installed"
fi

echo ""
echo "HARNESS VERIFICATION COMPLETE"
