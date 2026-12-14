"""The official pool, archive and local cache must all satisfy the same pins."""

from hashlib import sha256
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

if __package__:
    from . import termux_download as packages
else:
    import termux_download as packages


URL = packages.POOL + "o/openssl/openssl_1:3.6.5_aarch64.deb"
DATA = b"package fixture"
PIN = sha256(DATA).hexdigest()


class DownloadTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.target = Path(directory.name) / "package.deb"
        self.urlopen = self.enterContext(patch.object(packages, "urlopen"))

    def test_retired_package_uses_encoded_archive_url_and_reuses_verified_cache(self):
        self.urlopen.side_effect = [HTTPError(URL, 404, "Gone", {}, None), BytesIO(DATA)]
        for _ in range(2):
            self.assertEqual(packages.fetch(URL, self.target, PIN).read_bytes(), DATA)
        self.assertEqual(self.urlopen.call_count, 2)
        self.assertEqual(self.urlopen.call_args.args[0],
                         "https://archive.org/download/termux_pkgs_archive_o/openssl/openssl_1%3A3.6.5_aarch64.deb")

    def test_bad_download_never_reaches_cache(self):
        for responses in ([BytesIO(b"bad")], [HTTPError(URL, 410, "Gone", {}, None), BytesIO(b"bad")]):
            self.urlopen.side_effect = responses
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                packages.fetch(URL, self.target, PIN)
            self.assertEqual(list(self.target.parent.iterdir()), [])

    def test_bad_local_cache_fails_before_network(self):
        self.target.write_bytes(b"modified")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            packages.fetch(URL, self.target, PIN)
        self.urlopen.assert_not_called()

    def test_unrelated_downloads_never_use_package_archive(self):
        url = "https://example.org/license.txt"
        self.urlopen.side_effect = HTTPError(url, 404, "Missing", {}, None)
        with self.assertRaises(HTTPError):
            packages.fetch(url, self.target, PIN)
        self.urlopen.assert_called_once()
