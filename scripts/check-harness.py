#!/usr/bin/env python3
"""Deterministic AI harness guardrail checks for Kohaku Link.

Zero external dependencies (Python 3 stdlib only). Adapts cleanly whether run
on legacy main or native v2 branches, failing fast on invariant regressions.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import subprocess
import sys

EMOJI_RE = re.compile(r"[\U0001F300-\U0001FAFF\u2600-\u27BF\u25A0-\u25FF]")
MAKE_DIALOG_RE = re.compile(r"makeDialog\s*\(\s*([^,\)]+?)\s*(?:,\s*([^\)]+?)\s*)?\)")
INT_RE = re.compile(r"\b(\d+)\b")
LIVE2D_SCALE_RE = re.compile(r"val\s+scale\s*=\s*([0-9]+(?:\.[0-9]+)?)f")

FORBIDDEN_PATHS = (
    "release.jks",
    ".sign",
    "echo_lan_test.go",
    "live2dcubismcore",
    "assets/live2d/",
)
FORBIDDEN_BINARY_EXTS = (".apk", ".so", ".a")

SECRET_PATTERNS = (
    ("Muse SDK token", re.compile(r"mgst_[A-Za-z0-9_-]{16,}")),
    ("Private key block", re.compile(r"BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY")),
    ("OpenAI-style key", re.compile(r"sk-(?!key-for-|local-|dummy-|test-)[A-Za-z0-9_-]{24,}")),
)


class Reporter:
    def __init__(self) -> None:
        self.errors: list[str] = []
        self.passed: list[str] = []
        self.skipped: list[str] = []

    def ok(self, msg: str) -> None:
        self.passed.append(msg)
        print(f"PASS  {msg}")

    def skip(self, msg: str) -> None:
        self.skipped.append(msg)
        print(f"SKIP  {msg}")

    def fail(self, msg: str) -> None:
        self.errors.append(msg)
        print(f"FAIL  {msg}", file=sys.stderr)


def check_no_emojis(root: pathlib.Path, rep: Reporter) -> None:
    targets: list[pathlib.Path] = []
    for sub in ("android/kotlin", "android/src"):
        d = root / sub
        if d.is_dir():
            targets.extend(sorted(p for p in d.iterdir() if p.is_file() and p.suffix in (".kt", ".java")))
    if not targets:
        rep.skip("emoji check (no android/kotlin or android/src files)")
        return
    hits: list[str] = []
    for p in targets:
        text = p.read_text(encoding="utf-8", errors="ignore")
        for lineno, line in enumerate(text.splitlines(), 1):
            found = EMOJI_RE.findall(line)
            if found:
                hits.append(f"{p.relative_to(root)}:{lineno}: {''.join(found)}")
    if hits:
        rep.fail("emoji found in Android UI/source:\n  " + "\n  ".join(hits))
    else:
        rep.ok(f"zero emojis in Android Kotlin/Java ({len(targets)} files)")


def check_dialog_bounds(root: pathlib.Path, rep: Reporter) -> None:
    kt_dir = root / "android/kotlin"
    if not kt_dir.is_dir():
        rep.skip("Echo Show 5 dialog bounds (android/kotlin not present)")
        return
    violations: list[str] = []
    checked = 0
    for p in sorted(kt_dir.glob("*.kt")):
        text = p.read_text(encoding="utf-8", errors="ignore")
        for lineno, line in enumerate(text.splitlines(), 1):
            if "fun makeDialog" in line:
                continue
            for m in MAKE_DIALOG_RE.finditer(line):
                checked += 1
                w_expr, h_expr = m.group(1), m.group(2)
                for n_str in INT_RE.findall(w_expr):
                    w = int(n_str)
                    if w > 754:
                        violations.append(f"{p.relative_to(root)}:{lineno}: width {w}dp > 754dp")
                if h_expr:
                    for n_str in INT_RE.findall(h_expr):
                        h = int(n_str)
                        if h > 368:
                            violations.append(f"{p.relative_to(root)}:{lineno}: height {h}dp > 368dp")
    if violations:
        rep.fail("Echo Show 5 dialog clipping risk:\n  " + "\n  ".join(violations))
    else:
        rep.ok(f"Echo Show 5 dialog bounds <= 754x368dp ({checked} makeDialog calls)")


def check_native_invariants(root: pathlib.Path, rep: Reporter) -> None:
    l2d = root / "android/kotlin/Live2DView.kt"
    if l2d.is_file():
        text = l2d.read_text(encoding="utf-8", errors="ignore")
        m = LIVE2D_SCALE_RE.search(text)
        if not m:
            rep.fail("Live2DView.kt: could not find bust-up scale definition")
        else:
            scale = float(m.group(1))
            if not (3.8 <= scale <= 4.6):
                rep.fail(f"Live2DView.kt: bust-up scale {scale} outside expected 3.8..4.6 range")
            else:
                rep.ok(f"Live2D bust-up framing scale={scale}f")
    else:
        rep.skip("Live2D bust-up check (android/kotlin/Live2DView.kt not present)")

    speech_rs = root / "android/native-asr/speech.rs"
    build_sh = root / "android/native-asr/build.sh"
    if speech_rs.is_file() and build_sh.is_file():
        s_txt = speech_rs.read_text(encoding="utf-8", errors="ignore")
        b_txt = build_sh.read_text(encoding="utf-8", errors="ignore")
        errs = []
        if '"mio"' not in s_txt or '"yamato"' not in s_txt:
            errs.append("speech.rs must resolve voice index by name ('mio' / 'yamato')")
        if "core/src/integer.rs" not in b_txt:
            errs.append("native-asr/build.sh missing integer.rs NEON routing patch for chibi-tts/yomi")
        if "tts/src/ops.rs" not in b_txt:
            errs.append("native-asr/build.sh missing tts/src/ops.rs NEON softmax patch")
        if errs:
            rep.fail("native TTS invariants:\n  " + "\n  ".join(errs))
        else:
            rep.ok("native NEON TTS routing (integer.rs + softmax) and voice name resolution intact")
    else:
        rep.skip("native TTS invariants (android/native-asr/speech.rs not present)")


def check_shell_scripts(root: pathlib.Path, rep: Reporter) -> None:
    scripts = sorted(
        p
        for pat in ("android/*.sh", "android/native-*/*.sh", "scripts/*.sh")
        for p in root.glob(pat)
        if p.is_file()
    )
    if not scripts:
        rep.skip("shell script checks (no target scripts)")
        return
    crlf_hits: list[str] = []
    syntax_hits: list[str] = []
    for p in scripts:
        raw = p.read_bytes()
        if b"\r\n" in raw:
            crlf_hits.append(str(p.relative_to(root)))
        res = subprocess.run(["bash", "-n", str(p)], capture_output=True, text=True)
        if res.returncode != 0:
            syntax_hits.append(f"{p.relative_to(root)}: {res.stderr.strip()}")
    if crlf_hits:
        rep.fail("CRLF line endings in shell scripts: " + ", ".join(crlf_hits))
    if syntax_hits:
        rep.fail("shell syntax error:\n  " + "\n  ".join(syntax_hits))
    if not crlf_hits and not syntax_hits:
        rep.ok(f"shell scripts LF + bash -n ({len(scripts)} scripts)")


def check_git_hygiene_and_secrets(root: pathlib.Path, rep: Reporter) -> None:
    if not (root / ".git").exists():
        rep.skip("git hygiene check (not a git checkout)")
        return
    res = subprocess.run(["git", "-C", str(root), "ls-files"], capture_output=True, text=True)
    if res.returncode != 0:
        rep.skip("git ls-files unavailable")
        return
    tracked = [line for line in res.stdout.splitlines() if line]
    bad_files = []
    for f in tracked:
        if any(bad in f for bad in FORBIDDEN_PATHS) or f.endswith(FORBIDDEN_BINARY_EXTS):
            bad_files.append(f)
    if bad_files:
        rep.fail("forbidden tracked files: " + ", ".join(bad_files))
    else:
        rep.ok(f"git tracked file hygiene ({len(tracked)} files, 0 forbidden)")

    # Scan tracked text source files for accidental secret leaks.
    text_exts = {".kt", ".java", ".rs", ".cpp", ".c", ".h", ".py", ".sh", ".js", ".mjs", ".md", ".yml", ".yaml", ".xml", ".json"}
    leaks = []
    for rel in tracked:
        p = root / rel
        if not p.is_file() or p.suffix not in text_exts or p.stat().st_size > 1_000_000:
            continue
        if rel == "scripts/check-harness.py":
            continue
        txt = p.read_text(encoding="utf-8", errors="ignore")
        for label, pat in SECRET_PATTERNS:
            if pat.search(txt):
                leaks.append(f"{rel} ({label})")
    if leaks:
        rep.fail("potential secret detected in tracked files: " + ", ".join(leaks))
    else:
        rep.ok("secret scan on tracked text files (0 leaks)")


def main() -> int:
    parser = argparse.ArgumentParser(description="Run Kohaku Link AI harness guardrail checks.")
    parser.add_argument("--root", default=".", help="Repository root to check (default: current directory)")
    args = parser.parse_args()
    root = pathlib.Path(args.root).resolve()

    rep = Reporter()
    check_no_emojis(root, rep)
    check_dialog_bounds(root, rep)
    check_native_invariants(root, rep)
    check_shell_scripts(root, rep)
    check_git_hygiene_and_secrets(root, rep)

    print(f"\nSummary: {len(rep.passed)} passed, {len(rep.skipped)} skipped, {len(rep.errors)} failed")
    return 1 if rep.errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
