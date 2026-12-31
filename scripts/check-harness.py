#!/usr/bin/env python3
"""Kohaku Link source guardrails. Run with --strict to reject missing inputs."""

from __future__ import annotations

import argparse
import pathlib
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

EMOJI_RE = re.compile(r"[\U0001F300-\U0001FAFF\u2600-\u27BF\u25A0-\u25FF]")
MAKE_DIALOG_RE = re.compile(r"(?<!fun )\bmakeDialog\s*\(((?:[^()]|\([^()]*\))*)\)")
INT_RE = re.compile(r"\b(\d+)\b")
ANDROID = "{http://schemas.android.com/apk/res/android}"

FORBIDDEN_PATHS = (
    "release.jks",
    ".sign",
    "echo_lan_test.go",
    "live2dcubismcore",
    "assets/live2d/",
)
FORBIDDEN_BINARY_EXTS = (".apk", ".so", ".a", ".gguf", ".jks", ".keystore", ".p12", ".key", ".pem")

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
    for sub in ("android/kotlin", "android/src", "android/muse", "android/tests"):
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
        for m in MAKE_DIALOG_RE.finditer(text):
            checked += 1
            lineno = text.count("\n", 0, m.start()) + 1
            # Ignore conditions, retaining both literal outcomes of e.g. if (paired) 754 else 620.
            args = re.sub(r"\bif\s*\([^()]*\)", "", m[1]).split(",")
            for index, arg in enumerate(args):
                name, sep, value = arg.partition("=")
                field = name.strip() if sep else {0: "widthDp", 1: "heightDp"}.get(index)
                limit = {"widthDp": 754, "heightDp": 368}.get(field)
                if limit:
                    for n in map(int, INT_RE.findall(value if sep else arg)):
                        if n > limit:
                            violations.append(f"{p.relative_to(root)}:{lineno}: {field} {n}dp > {limit}dp")
    if violations:
        rep.fail("Echo Show 5 dialog clipping risk:\n  " + "\n  ".join(violations))
    elif checked:
        rep.ok(f"Echo Show 5 dialog bounds <= 754x368dp ({checked} makeDialog calls)")
    else:
        rep.skip("no makeDialog calls found")


def check_manifest(root: pathlib.Path, rep: Reporter) -> None:
    try:
        manifest = ET.parse(root / "android/AndroidManifest.xml").getroot()
        app = manifest.find("application")
        sdk = manifest.find("uses-sdk")
        if sdk is None:
            raise ValueError("missing uses-sdk")
        min_sdk = int(sdk.attrib[ANDROID + "minSdkVersion"])
    except (OSError, ET.ParseError, KeyError, ValueError):
        rep.fail("AndroidManifest.xml: missing or invalid manifest/minSdkVersion")
        return
    if manifest.get("package") != "jp.kohaku.roomlink" or not 1 <= min_sdk <= 30:
        rep.fail("AndroidManifest.xml: keep jp.kohaku.roomlink installable on API 30")
    elif app is None or any(app.get(ANDROID + key) != "false" for key in ("allowBackup", "usesCleartextTraffic")):
        rep.fail("AndroidManifest.xml: explicitly disable backup and cleartext traffic")
    else:
        for component in app:
            if component.tag not in ("activity", "service", "receiver", "provider", "activity-alias"):
                continue
            name = component.get(ANDROID + "name")
            if name == ".Main" and component.tag == "activity":
                if component.get(ANDROID + "exported") != "true":
                    rep.fail("AndroidManifest.xml: launcher activity must be exported")
                    return
                continue
            if (component.tag == "receiver" and name == ".AdminReceiver"
                    and component.get(ANDROID + "permission") == "android.permission.DUMP"):
                continue
            if component.get(ANDROID + "exported") != "false":
                rep.fail(f"AndroidManifest.xml: unexpected exported component {name}")
                return
        rep.ok("Echo package, API level, backup, transport and component exposure")


def check_native_invariants(root: pathlib.Path, rep: Reporter) -> None:
    l2d = root / "android/kotlin/Live2DView.kt"
    if l2d.is_file():
        text = l2d.read_text(encoding="utf-8", errors="ignore")
        for key, expected in (("scale", 4.12), ("offsetX", 0.47), ("offsetY", -1.83)):
            m = re.search(rf"(?m)^\s*val\s+{key}\s*=\s*(-?\d+(?:\.\d+)?)f", text)
            if not m or abs(float(m[1]) - expected) > 0.01:
                rep.fail(f"Live2DView.kt: expected bust-up {key} near {expected}f")
                break
        else:
            rep.ok("Live2D bust-up scale and offsets")
    else:
        rep.skip("Live2D bust-up check (android/kotlin/Live2DView.kt not present)")

    speech_rs = root / "android/native-asr/speech.rs"
    build_sh = root / "android/native-asr/build.sh"
    linear_c = speech_rs.parent / "linear.c"
    if speech_rs.is_file() and build_sh.is_file() and linear_c.is_file():
        s_txt = speech_rs.read_text(encoding="utf-8", errors="ignore")
        b_txt = build_sh.read_text(encoding="utf-8", errors="ignore")
        errs = []
        if (not re.search(r'\[\s*"mio",\s*"yamato"', s_txt)
                or not re.search(r"voices\s*\.iter\(\)\s*\.position\(", s_txt)):
            errs.append("speech.rs must resolve voice index by name ('mio' / 'yamato')")
        if re.search(r"\bkohaku_finish\s*\(", s_txt):
            errs.append("speech.rs must keep the TTS worker pool alive across chunks")
        if "core/src/integer.rs" not in b_txt or "let integer = false;" not in b_txt:
            errs.append("native-asr/build.sh missing integer.rs NEON routing patch for chibi-tts/yomi")
        if ("tts/src/ops.rs" not in b_txt
                or not re.search(r"kohaku_expsum\(row\.as_mut_ptr\(\),\s*n,\s*scale,\s*1,", b_txt)):
            errs.append("native-asr/build.sh missing tts/src/ops.rs NEON softmax patch")
        if not re.search(r"MAX_WORKERS\s*=\s*3\b", linear_c.read_text(encoding="utf-8")):
            errs.append("linear.c must keep three workers plus the inference thread")
        if errs:
            rep.fail("native TTS invariants:\n  " + "\n  ".join(errs))
        else:
            rep.ok("native NEON TTS routing (integer.rs + softmax) and voice name resolution intact")
    else:
        rep.skip("native TTS invariants (missing native-asr sources)")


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
    res = subprocess.run(["git", "ls-files", "-z"], cwd=root, capture_output=True)
    # A Windows worktree's .git file contains a drive path that Linux Git cannot resolve.
    if res.returncode and (root / ".git").is_file() and shutil.which("git.exe"):
        res = subprocess.run(["git.exe", "ls-files", "-z"], cwd=root, capture_output=True)
    if res.returncode != 0:
        rep.fail("git ls-files unavailable")
        return
    tracked = res.stdout.decode("utf-8").split("\0")[:-1]
    bad_files = []
    for f in tracked:
        path = f.lower()
        if (any(bad in path for bad in FORBIDDEN_PATHS) or path.endswith(FORBIDDEN_BINARY_EXTS)
                or path.startswith("dist/") or pathlib.PurePosixPath(path).name == ".env"):
            bad_files.append(f)
    if bad_files:
        rep.fail("forbidden tracked files: " + ", ".join(bad_files))
    else:
        rep.ok(f"git tracked file hygiene ({len(tracked)} files, 0 forbidden)")

    # Scan tracked text source files for accidental secret leaks.
    text_exts = {".kt", ".java", ".rs", ".cpp", ".c", ".h", ".py", ".sh", ".js", ".mjs",
                 ".md", ".yml", ".yaml", ".xml", ".json", ".html", ".css", ".txt", ".toml", ".lock"}
    leaks = []
    for rel in tracked:
        p = root / rel
        if rel in bad_files or p.is_symlink() or p.suffix.lower() not in text_exts or not p.is_file():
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
    parser.add_argument("--strict", action="store_true", help="Treat skipped checks as failures")
    args = parser.parse_args()
    root = pathlib.Path(args.root).resolve()

    rep = Reporter()
    check_no_emojis(root, rep)
    check_dialog_bounds(root, rep)
    check_manifest(root, rep)
    check_native_invariants(root, rep)
    check_shell_scripts(root, rep)
    check_git_hygiene_and_secrets(root, rep)

    print(f"\nSummary: {len(rep.passed)} passed, {len(rep.skipped)} skipped, {len(rep.errors)} failed")
    return 1 if rep.errors or (args.strict and rep.skipped) else 0


if __name__ == "__main__":
    raise SystemExit(main())
