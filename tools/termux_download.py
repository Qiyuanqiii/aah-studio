"""Fetch pinned build inputs, including packages retired from Termux's rolling pool."""

from hashlib import file_digest
from pathlib import Path
import shutil
from tempfile import TemporaryDirectory
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import urlopen


REPOSITORY = "https://packages.termux.dev/apt/termux-main"
POOL = f"{REPOSITORY}/pool/main/"


def sha256(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def verified(path, expected):
    if sha256(path) != expected:
        raise ValueError(f"SHA-256 mismatch: {path}")
    return path


def open_source(url):
    try:
        return urlopen(url, timeout=120)
    except HTTPError as error:
        if error.code not in (404, 410) or not url.startswith(POOL) or not url.endswith(".deb"):
            raise
        error.close()
        # The community archive follows the same pool layout, grouped by prefix.
        prefix, relative = url.removeprefix(POOL).split("/", 1)
        archive = f"https://archive.org/download/termux_pkgs_archive_{prefix}/{quote(relative)}"
        print(f"Termux no longer serves {relative}, fetching the pinned archive")
        return urlopen(archive, timeout=180)


def fetch(url, target, expected):
    if target.is_file():
        return verified(target, expected)
    with TemporaryDirectory(dir=target.parent) as temporary:
        pending = Path(temporary) / target.name
        with open_source(url) as source, pending.open("wb") as out:
            shutil.copyfileobj(source, out)
        verified(pending, expected).replace(target)
    return target
