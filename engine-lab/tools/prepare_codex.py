"""Prepare the pinned Termux Codex executable for the Android engine lab."""

import argparse
from hashlib import file_digest
import io
import mmap
from pathlib import Path
import shutil
import struct
import tarfile
from tempfile import TemporaryDirectory
from urllib.request import urlopen


LAB = Path(__file__).resolve().parents[1]
TERMUX = "https://packages.termux.dev/apt/termux-main"
PREFIX = "data/data/com.termux/files/usr/"
# Package SHA-256 values from the Termux Packages index verified against signed
# InRelease dated 2026-11-25, signer CC72CF8BA7DBFA0182877D045A897D96E57CF20C.
ABIS = {
    "arm64-v8a": (
        "aarch64", 183,
        "5998bb3ec96eef82c29c4f9a17f996dc5736d784d286b94df0f0ba9cf7d364c1",
        "a2fb7856875e63ef6b90442752e05974813372c3ca86d2513a78ea43c67a0f8b",
    ),
    "x86_64": (
        "x86_64", 62,
        "7dd121b01311d87f9b910c4410136a76aa59eb506c65370eec081e77e4135758",
        "540f144592d23d35672976e175ede1b5d8cf464f153f646df5d4e6dcd8491a15",
    ),
}
OPENSSL_LICENSE = (
    "https://raw.githubusercontent.com/openssl/openssl/openssl-3.6.5/LICENSE.txt",
    "7d5450cb2d142651b8afa315b5f238efc805dad827d91ba367d8516bc9d49e7a",
)

DT_NEEDED = 1
DT_STRTAB = 5
DT_STRSZ = 10
DT_SONAME = 14
DT_RUNPATH = 29
LIBRARIES = {b"libssl.so.3": b"libssl3.so", b"libcrypto.so.3": b"libcrypto3.so"}
TERMUX_RUNPATH = b"/data/data/com.termux/files/usr/lib"


def sha256(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def fetch(cache, source, name):
    url, digest = source
    target = cache / name
    if target.is_file():
        if sha256(target) != digest:
            raise ValueError(f"SHA-256 mismatch in cached {target}")
        return target

    with TemporaryDirectory(dir=cache) as download:
        partial = Path(download) / name
        with urlopen(url, timeout=120) as src, partial.open("wb") as dst:
            shutil.copyfileobj(src, dst)
        if sha256(partial) != digest:
            raise ValueError(f"SHA-256 mismatch downloading {url}")
        partial.replace(target)
    return target


def extract_deb(package, directory, members):
    with package.open("rb") as stream:
        if stream.read(8) != b"!<arch>\n":
            raise ValueError(f"Invalid deb archive {package}")
        while header := stream.read(60):
            name = header[:16].decode("ascii").rstrip(" /")
            size = int(header[48:58])
            if name == "data.tar.xz":
                payload = io.BytesIO(stream.read(size))
                break
            stream.seek(size + size % 2, io.SEEK_CUR)
        else:
            raise ValueError(f"Missing data.tar.xz in {package}")

    with tarfile.open(fileobj=payload, mode="r|xz") as archive:
        pending = dict(members)
        for member in archive:
            name = member.name.removeprefix("./")
            if name in pending:
                target = directory / pending.pop(name)
                if not member.isfile():
                    raise ValueError(f"Expected a regular file for {name}")
                with archive.extractfile(member) as src, target.open("wb") as dst:
                    shutil.copyfileobj(src, dst)
        if pending:
            raise ValueError(f"Missing package files: {', '.join(pending)}")


def patch_dynamic_strings(path, machine, expected):
    # The APK installer extracts only lib*.so. Keep dynamic-string offsets so
    # version-requirement records continue to reference the same library names.
    with path.open("r+b") as stream, mmap.mmap(stream.fileno(), 0) as elf:
        if elf[:7] != b"\x7fELF\x02\x01\x01" or struct.unpack_from("<H", elf, 18)[0] != machine:
            raise ValueError(f"Expected little-endian ELF64 for machine {machine}: {path.name}")
        phoff = struct.unpack_from("<Q", elf, 32)[0]
        phsize, phcount = struct.unpack_from("<HH", elf, 54)
        headers = [
            struct.unpack_from("<IIQQQQQQ", elf, phoff + index * phsize)
            for index in range(phcount)
        ]
        _, _, dynamic, _, _, size, _, _ = next(header for header in headers if header[0] == 2)
        entries = list(struct.iter_unpack("<QQ", elf[dynamic:dynamic + size]))
        strings = dict(entries)
        address = strings[DT_STRTAB]
        length = strings[DT_STRSZ]
        _, _, offset, vaddr, _, _, _, _ = next(
            row for row in headers if row[0] == 1 and row[3] <= address
            and address + length <= row[3] + row[5]
        )
        start = offset + address - vaddr

        found = set()
        for tag, value in entries:
            if tag == 0:
                break
            if tag not in (DT_NEEDED, DT_SONAME, DT_RUNPATH):
                continue
            position = start + value
            end = elf.find(b"\x00", position, start + length)
            if end < 0:
                raise ValueError(f"Invalid dynamic string offset in {path.name}")
            key = (tag, elf[position:end])
            if key in expected:
                replacement = expected[key]
                if len(replacement) > end - position:
                    raise ValueError(f"Replacement exceeds dynamic string capacity in {path.name}")
                elf[position:end] = replacement.ljust(end - position, b"\x00")
                found.add(key)
        if found != expected.keys():
            raise ValueError(f"Unexpected dynamic strings in {path.name}")


def prepare(cache, abi):
    arch, machine, codex_digest, openssl_digest = ABIS[abi]
    cache.mkdir(parents=True, exist_ok=True)
    codex = fetch(
        cache,
        (f"{TERMUX}/pool/main/c/codex/codex_0.172.0_{arch}.deb", codex_digest),
        f"codex_0.172.0_{arch}.deb",
    )
    openssl = fetch(
        cache,
        (f"{TERMUX}/pool/main/o/openssl/openssl_1:3.6.5_{arch}.deb", openssl_digest),
        f"openssl_1_3.6.5_{arch}.deb",
    )
    license_file = fetch(cache, OPENSSL_LICENSE, "openssl-3.6.5-LICENSE.txt")

    with TemporaryDirectory(dir=LAB) as workspace:
        stage = Path(workspace)
        extract_deb(codex, stage, {
            PREFIX + "bin/codex": "libcodex.so",
            PREFIX + "share/doc/codex/LICENSE": "codex-LICENSE.txt",
            PREFIX + "share/doc/codex/NOTICE": "codex-NOTICE.txt",
        })
        extract_deb(openssl, stage, {
            PREFIX + "lib/libssl.so.3": "libssl3.so",
            PREFIX + "lib/libcrypto.so.3": "libcrypto3.so",
        })
        shutil.copyfile(license_file, stage / "openssl-LICENSE.txt")

        runpath = {(DT_RUNPATH, TERMUX_RUNPATH): b"$ORIGIN"}
        patch_dynamic_strings(stage / "libcodex.so", machine, runpath | {
            (DT_NEEDED, old): new for old, new in LIBRARIES.items()
        })
        patch_dynamic_strings(stage / "libssl3.so", machine, runpath | {
            (DT_SONAME, b"libssl.so.3"): LIBRARIES[b"libssl.so.3"],
            (DT_NEEDED, b"libcrypto.so.3"): LIBRARIES[b"libcrypto.so.3"],
        })
        patch_dynamic_strings(stage / "libcrypto3.so", machine, runpath | {
            (DT_SONAME, b"libcrypto.so.3"): LIBRARIES[b"libcrypto.so.3"],
        })

        for file in sorted(stage.iterdir()):
            directory = (
                LAB / "src/main/jniLibs" / abi
                if file.suffix == ".so"
                else LAB / "src/main/assets/native-third-party"
            )
            directory.mkdir(parents=True, exist_ok=True)
            target = directory / file.name
            file.replace(target)
            print(f"{target.relative_to(LAB)}  {sha256(target)}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache-dir", type=Path, default=Path.home() / ".cache/aah-engine")
    parser.add_argument("--abi", choices=ABIS, default="arm64-v8a")
    args = parser.parse_args()
    prepare(args.cache_dir, args.abi)
