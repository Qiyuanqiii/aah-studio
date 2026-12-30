"""Exercise the tablet export boundary without starting instrumentation or contacting a model."""
import errno
import hashlib
import io
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch
from zipfile import ZipFile

if __package__:
    from . import collect_tablet_project as export
else:
    import collect_tablet_project as export


class ExportTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.out = root / "projects"
        self.log = root / "lab14-export.txt"
        self.dest = self.out / self.log.stem
        name = "app/src/main/kotlin/dev/aah/trial/ledger/MainActivity.kt"
        self.before = {name: "old\r\n"}
        self.after = {name: "新しい\r\n"}
        binary = io.BytesIO()
        with ZipFile(binary, "w") as apk:
            apk.writestr("classes.dex", b"dex\nfixture")
        self.apk = binary.getvalue()
        self.row = dict(label=self.log.stem, scenario="ledger", package="dev.aah.trial.ledger",
                        signed=True, apkSha256=hashlib.sha256(self.apk).hexdigest(),
                        finalSha256=export.source_hash(self.after), changed=[name])
        self.data = {}
        self.setup_log()
        self.reads = self.enterContext(patch.object(export.subprocess, "check_output", side_effect=self.read))
        self.streams = self.enterContext(patch.object(export.subprocess, "run", side_effect=self.stream))

    def setup_log(self):
        self.data = {k: json.dumps(v).encode() for k, v in (
            ("receipt.json", self.row), ("input.json", self.before), ("sources.json", self.after))}
        self.log.write_bytes(b"\xef\xbb\xbfINSTRUMENTATION_STATUS: aahProjectResult=" +
                             self.data["receipt.json"] + b"\r\nINSTRUMENTATION_CODE: -1\r\n")

    def read(self, cmd, timeout):
        name = Path(cmd[-1]).name
        return self.apk if name == "app.apk" else self.data[name]

    def stream(self, cmd, *, stdout, timeout, check):
        self.assertEqual(["adb", "-s", "fixture", "exec-out", "run-as", "dev.aah", "cat"], cmd[:-1])
        self.assertTrue(cmd[-1].endswith("/app.apk"))
        self.assertEqual(90, timeout)
        self.assertTrue(check)
        self.assertTrue(stdout.writable())
        stdout.write(self.apk)

    def collect(self):
        return export.collect("fixture", self.log, self.out)

    def test_complete_archive_binds_the_original_log_and_streams_signed_artifact(self):
        self.assertEqual(self.dest, self.collect())
        self.assertEqual(self.apk, (self.dest / "app.apk").read_bytes())
        self.assertEqual(self.log.read_bytes(), (self.dest / "run.txt").read_bytes())
        self.assertEqual("新しい\r\n".encode(), (self.dest / "source" / next(iter(self.after))).read_bytes())
        self.streams.assert_called_once()
        self.assertFalse(any(args.args[0][-1].endswith("/app.apk") for args in self.reads.call_args_list))
        with self.assertRaises(FileExistsError):
            self.collect()
        self.assertEqual(self.apk, (self.dest / "app.apk").read_bytes())

    def test_late_text_write_failure_does_not_poison_the_tag_for_retry(self):
        original = Path.open

        def fail(path, *args, **kwargs):
            if "source" in path.parts and path.suffix == ".kt":
                raise OSError("storage full")
            return original(path, *args, **kwargs)

        with patch.object(Path, "open", fail), self.assertRaisesRegex(OSError, "storage full"):
            self.collect()
        self.assertFalse(self.dest.exists(), "the failed export must not reserve the final tag")
        self.assertFalse(any(self.out.iterdir()))
        self.assertEqual(self.dest, self.collect())

    def test_failed_adb_or_digest_and_unsigned_attempts_never_publish_partial_apks(self):
        def interrupted(cmd, *, stdout, **kwargs):
            stdout.write(self.apk[:10])
            raise subprocess.CalledProcessError(1, cmd)
        self.streams.side_effect = interrupted
        with self.assertRaises(subprocess.CalledProcessError):
            self.collect()
        self.assertFalse(self.dest.exists())
        self.streams.side_effect = self.stream
        self.row["apkSha256"] = "0" * 64
        self.setup_log()
        with self.assertRaisesRegex(ValueError, "APK differs"):
            self.collect()
        self.assertFalse(self.dest.exists())
        self.row["signed"] = False
        self.setup_log()
        self.streams.reset_mock()
        self.assertEqual(self.dest, self.collect())
        self.streams.assert_not_called()
        self.assertFalse((self.dest / "app.apk").exists())

    def test_competing_empty_directory_at_publish_is_preserved(self):
        publish = export.publish_new_directory
        competing = None

        def competitor_goes_first(stage, dest):
            nonlocal competing
            self.assertTrue((stage / "run.txt").is_file())
            self.assertFalse(dest.exists())
            dest.mkdir()
            competing = dest.stat()
            return publish(stage, dest)

        with patch.object(export, "publish_new_directory", side_effect=competitor_goes_first):
            with self.assertRaises(FileExistsError):
                self.collect()
        self.assertTrue(self.dest.is_dir())
        self.assertEqual(competing.st_ino, self.dest.stat().st_ino)
        self.assertEqual([], list(self.dest.iterdir()))
        self.assertEqual([self.dest], list(self.out.iterdir()))

    def test_unsupported_platform_fails_closed_and_leaves_tag_available(self):
        with patch.object(export.sys, "platform", "no-exclusive-rename"):
            with self.assertRaises(OSError) as failure:
                self.collect()
        self.assertEqual(errno.ENOTSUP, failure.exception.errno)
        self.assertEqual([], list(self.out.iterdir()))
        self.assertEqual(self.dest, self.collect())

    def test_missing_libc_entry_or_filesystem_refusal_does_not_fall_back(self):
        import ctypes

        def reject(*args):
            ctypes.set_errno(errno.ENOTSUP)
            return -1

        # Simulate two Linux hosts: an older libc and a filesystem that rejects the flag.
        for libc in (object(), Mock(renameat2=Mock(side_effect=reject))):
            with self.subTest(libc=libc), patch.object(export.sys, "platform", "linux"):
                with patch.object(ctypes, "CDLL", return_value=libc), self.assertRaises(OSError) as failure:
                    self.collect()
                self.assertEqual(errno.ENOTSUP, failure.exception.errno)
                self.assertEqual([], list(self.out.iterdir()))
