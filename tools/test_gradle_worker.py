"""Offline tests for the worker's exported cache and Android package checks."""

import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

TOOLS = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS / "gradle-worker"))
import package_dependencies as cache
import package_pair
import verify_pair as pair


class OfflineCacheTest(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.home = self.root / "dedicated"
        self.result = self.root / "cache.zip"
        self.key = hashlib.sha1(b"library").hexdigest().lstrip("0")
        self.artifact = self.home / f"caches/{cache.ARTIFACTS}example/test/1/{self.key}/test-1.jar"
        self.index = self.home / f"caches/{cache.METADATA}module-metadata.bin"
        self.artifact.parent.mkdir(parents=True)
        self.index.parent.mkdir(parents=True)

    def test_export_and_check_only(self):
        self.artifact.write_bytes(b"library")
        self.index.write_bytes(b"index")
        (self.home / "gradle.properties").write_text("not part of the cache")
        self.assertEqual((2, 12), cache.package(self.home, self.result))
        self.assertEqual((2, 12), cache.verify(self.result))
        with ZipFile(self.result) as archive:
            self.assertNotIn("gradle.properties", archive.namelist())

    def test_out_of_range_cache_timestamps_export_and_check_from_cli(self):
        self.artifact.write_bytes(b"library")
        self.index.write_bytes(b"index")
        os.utime(self.artifact, (0, 0))
        future = 4417977600  # 2110, beyond the last year representable in ZIP.
        os.utime(self.index, (future, future))
        cli = [sys.executable, str(TOOLS / "gradle-worker" / "package_dependencies.py")]
        subprocess.run([*cli, "--gradle-user-home", str(self.home), "--output", str(self.result)],
                       check=True, capture_output=True)
        subprocess.run([*cli, "--check", str(self.result)], check=True, capture_output=True)
        name = self.artifact.relative_to(self.home / "caches").as_posix()
        with ZipFile(self.result) as archive:
            self.assertEqual(1980, archive.getinfo(name).date_time[0])
            self.assertEqual(b"library", archive.read(name))
            index = self.index.relative_to(self.home / "caches").as_posix()
            self.assertEqual(2107, archive.getinfo(index).date_time[0])
            self.assertEqual(b"index", archive.read(index))
        self.assertEqual(0, self.artifact.stat().st_mtime)
        self.assertEqual(future, self.index.stat().st_mtime)

    def test_invalid_input_never_replaces_a_previous_export(self):
        self.result.write_bytes(b"original")
        for data, index in ((b"", b""), (b"library", b""), (b"wrong", b"index")):
            self.artifact.write_bytes(data)
            self.index.write_bytes(index)
            with self.assertRaises(ValueError):
                cache.package(self.home, self.result)
            self.assertEqual(b"original", self.result.read_bytes())

    def test_unknown_layout_and_malformed_names_are_rejected(self):
        for name in ("metadata-2.106/module-metadata.bin", "metadata-2.107/../text", "other/place"):
            with ZipFile(self.result, "w") as archive:
                archive.writestr(f"{cache.ARTIFACTS}example/test/1/{self.key}/test-1.jar", b"library")
                archive.writestr(f"{cache.METADATA}module-metadata.bin", b"index")
                archive.writestr("modules-2/" + name, b"file")
            with self.assertRaises(ValueError):
                cache.verify(self.result)


class PackageGuardTest(unittest.TestCase):
    def test_release_requires_a_trusted_public_fingerprint(self):
        with self.assertRaisesRegex(ValueError, "pinned certificate"):
            pair.verify(Path("unused"), Path("unused"), "arm64-v8a", "release")

    def test_missing_or_incomplete_toolchain_is_rejected_before_build(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaises(FileNotFoundError):
                pair.toolchain(root, "arm64-v8a")
            assets = root / "assets/gradle-worker"
            assets.mkdir(parents=True)
            image = assets / "toolchain.zip"
            with ZipFile(image, "w") as archive:
                archive.writestr("jre/lib/modules", b"not a runtime")
            marker = assets / "toolchain.sha256"
            marker.write_text("0" * 64)
            with self.assertRaisesRegex(ValueError, "mismatch"):
                pair.toolchain(root, "arm64-v8a")
            marker.write_text(pair.digest(image))
            with self.assertRaisesRegex(ValueError, "Missing or empty"):
                pair.toolchain(root, "arm64-v8a")

    def test_runtime_fingerprints_cover_bytes_not_just_file_names_or_sizes(self):
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "image.zip"
            name = "jre/lib/modules"
            for content in (b"first", b"other"):
                with ZipFile(path, "w") as archive:
                    archive.writestr(name, content)
                with ZipFile(path) as archive:
                    actual = pair.runtime(archive, [name], "arm64-v8a")
                self.assertEqual({name: hashlib.sha256(content).hexdigest()}, actual)

    def test_existing_directory_is_preserved(self):
        with TemporaryDirectory() as tmp, self.assertRaisesRegex(ValueError, "new output"):
            package_pair.stage(None, None, "arm64-v8a", Path(tmp))


ANDROID_JAR = Path(os.getenv("ANDROID_HOME", ".")) / "platforms/android-36/android.jar"


@unittest.skipUnless(ANDROID_JAR.is_file() and all(shutil.which(tool) for tool in
                     ("aapt", "apksigner", "zipalign", "keytool")), "Requires SDK 36 tools on PATH and JDK")
class SignedManifestTest(unittest.TestCase):
    """Headers only: the full pair gate must reject these non-runnable SDK fixtures."""

    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def fixture(self, package, key="first", protection="signature"):
        store = self.root / f"{key}.jks"
        if not store.exists():
            pair.sdk("keytool", "-genkeypair", "-keystore", store, "-storepass", "android",
                     "-keypass", "android", "-alias", "fixture", "-keyalg", "RSA", "-validity", "2",
                     "-dname", "CN=Android Debug Fixture")
        worker = package == pair.WORKER
        owner, client, peer = (pair.BUILD, pair.BIND, pair.APP) if worker else (pair.BIND, pair.BUILD, pair.WORKER)
        code, version = pair.VERSIONS[package]
        components = f"""
            <activity android:name=".SetupActivity" android:exported="true" />
            <activity android:name=".BuildActivity" android:exported="true" android:permission="{owner}" />
            <service android:name=".GradleJobService" android:exported="false" />
            <provider android:name=".GradleJobProvider" android:authorities="{package}.jobs"
                      android:exported="true" android:permission="{owner}" />""" if worker else f"""
            <activity android:name=".MainActivity" android:exported="true" />
            <service android:name=".GradleBuildSessionService" android:exported="true" android:permission="{owner}" />"""
        manifest = self.root / "AndroidManifest.xml"
        manifest.write_text(f"""<manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="{package}" android:versionCode="{code}" android:versionName="{version}">
            <uses-sdk android:minSdkVersion="30" android:targetSdkVersion="36" />
            <permission android:name="{owner}" android:protectionLevel="{protection}" />
            <uses-permission android:name="{client}" />
            <uses-permission android:name="android.permission.INTERNET" />
            <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
            <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
            <queries><package android:name="{peer}" /></queries>
            <application android:debuggable="true">{components}</application>
        </manifest>""", encoding="utf-8")
        source = self.root / "manifest.apk"
        pair.sdk("aapt", "package", "-f", "-M", manifest, "-I", ANDROID_JAR, "-F", source)
        signed = self.root / f"{package}-{key}-{protection}.apk"
        pair.sdk("apksigner", "sign", "--ks", store, "--ks-pass", "pass:android", "--out", signed, source)
        return signed

    def test_signatures_permissions_and_incomplete_payload(self):
        worker = self.fixture(pair.WORKER)
        app = self.fixture(pair.APP)
        self.assertEqual(pair.headers(worker, pair.WORKER, "debug"), pair.headers(app, pair.APP, "debug"))
        with self.assertRaisesRegex(ValueError, "wrong package"):
            pair.headers(app, pair.WORKER, "debug")
        with self.assertRaisesRegex(ValueError, "wrong debug/release"):
            pair.headers(app, pair.APP, "release")
        with self.assertRaisesRegex(ValueError, "signature-only"):
            pair.headers(self.fixture(pair.WORKER, protection="normal"), pair.WORKER, "debug")
        with self.assertRaisesRegex(ValueError, "different signing certificates"):
            pair.verify(self.fixture(pair.APP, key="second"), worker, "arm64-v8a", "debug")
        target = self.root / "result.zip"
        with self.assertRaisesRegex(ValueError, "classes.dex"):
            package_pair.stage(app, worker, "arm64-v8a", target)
        self.assertFalse(target.exists())


if __name__ == "__main__":
    unittest.main()
