"""Exercise the guardrails on isolated fixtures, including failure diagnostics."""
import contextlib
import io
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest


checks = runpy.run_path(str(Path(__file__).with_name("check-harness.py")))


class HarnessTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / "android/kotlin").mkdir(parents=True)

    def check(self, name):
        report = checks["Reporter"]()
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            checks[name](self.root, report)
        return report

    def test_dialog_limits(self):
        ui = self.root / "android/kotlin/NativeApp.kt"
        ui.write_text("makeDialog(\n if (paired) 754 else 620,\n 368, returnOnIdle = false)")
        self.assertTrue(self.check("check_dialog_bounds").passed)
        ui.write_text("makeDialog(\n if (paired) 755 else 620,\n 369)\nmakeDialog(heightDp = 370, widthDp = 500)")
        errors = self.check("check_dialog_bounds").errors
        self.assertIn("widthDp 755", errors[0])
        self.assertIn("heightDp 369", errors[0])
        self.assertIn("heightDp 370", errors[0])

    def test_manifest(self):
        manifest = self.root / "android/AndroidManifest.xml"
        valid = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="jp.kohaku.roomlink">
        <uses-sdk android:minSdkVersion="30" />
        <application android:allowBackup="false" android:usesCleartextTraffic="false">
            <service android:name=".WakeService" android:exported="false" />
        </application></manifest>"""
        manifest.write_text(valid)
        self.assertTrue(self.check("check_manifest").passed)
        for original, changed in (('allowBackup="false"', 'allowBackup="true"'),
                                  ('usesCleartextTraffic="false"', 'usesCleartextTraffic="true"'),
                                  ('exported="false"', 'exported="true"'),
                                  ('minSdkVersion="30"', 'minSdkVersion="31"'),
                                  ('jp.kohaku.roomlink', 'jp.kohaku.preview')):
            with self.subTest(change=changed):
                manifest.write_text(valid.replace(original, changed))
                self.assertTrue(self.check("check_manifest").errors)

    def test_framing_and_workers(self):
        view = self.root / "android/kotlin/Live2DView.kt"
        view.write_text("val scale = 4.12f\nval offsetX = 0.47f\nval offsetY = -1.83f")
        native = self.root / "android/native-asr"
        native.mkdir()
        (native / "speech.rs").write_text('["mio", "yamato"]\nvoices.iter().position(|v| v == name)')
        (native / "build.sh").write_text("core/src/integer.rs let integer = false;\n"
                                        "tts/src/ops.rs kohaku_expsum(row.as_mut_ptr(), n, scale, 1, &mut top)")
        (native / "linear.c").write_text("MAX_WORKERS = 3")
        self.assertEqual(len(self.check("check_native_invariants").passed), 2)
        view.write_text(view.read_text().replace("-1.83", "-0.83"))
        (native / "linear.c").write_text("MAX_WORKERS = 1")
        errors = self.check("check_native_invariants").errors
        self.assertIn("offsetY", errors[0])
        self.assertIn("workers", errors[1])

    def test_git_paths_and_redaction(self):
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        marker = "BEGIN " + "PRIVATE KEY"
        (self.root / "設定.html").write_text(marker)
        (self.root / "model.GGUF").touch()
        subprocess.run(["git", "add", "-f", "設定.html", "model.GGUF"], cwd=self.root, check=True)
        errors = self.check("check_git_hygiene_and_secrets").errors
        self.assertIn("model.GGUF", errors[0])
        self.assertIn("設定.html", errors[1])
        self.assertNotIn(marker, "".join(errors))
