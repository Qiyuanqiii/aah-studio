"""Export the dependency cache of a dedicated public Gradle 8.11.1 build."""

import argparse
import hashlib
import os
import re
from pathlib import Path
import stat
from tempfile import TemporaryDirectory
from zipfile import BadZipFile, ZIP_DEFLATED, ZIP_STORED, ZipFile


MAX_BYTES = 3 * 1024 ** 3
MAX_ENTRIES = 90_000
ARTIFACTS = "modules-2/files-2.1/"
METADATA = "modules-2/metadata-2.107/"


def verify(path):
    """Check the same cache layout and limits as the worker. Does not evaluate a project."""
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= MAX_BYTES:
        raise ValueError("Missing, empty or oversized dependency ZIP")
    with ZipFile(path) as archive:
        if not 0 < len(archive.infolist()) <= MAX_ENTRIES:
            raise ValueError("Invalid dependency entry count")
        names = set()
        remaining = MAX_BYTES
        artifact = metadata = False
        for entry in archive.infolist():
            name = entry.filename
            parts = name.split("/")
            if (not name.startswith((ARTIFACTS, METADATA)) or name in names
                    or len(name.encode("utf-16-le")) > 2048 or any(p in ("", ".", "..") for p in parts)
                    or re.search(r"[\x00-\x1f\x7f-\x9f\\:]", name) or name != entry.orig_filename
                    or entry.compress_type not in (ZIP_STORED, ZIP_DEFLATED)
                    or entry.flag_bits & 1 or not 0 <= entry.file_size <= remaining):
                raise ValueError(f"Invalid Gradle cache entry: {name!r}")
            names.add(name)
            remaining -= entry.file_size
            with archive.open(entry) as source:
                if name.startswith(ARTIFACTS):
                    if len(parts) != 7 or not re.fullmatch("[0-9a-f]{1,40}", parts[5]):
                        raise ValueError(f"Invalid Gradle cache key: {name}")
                    # This digest is Gradle's file key. It does not authenticate the archive.
                    if hashlib.file_digest(source, "sha1").hexdigest() != parts[5].zfill(40):
                        raise ValueError(f"Gradle cache key does not match file: {name}")
                    artifact |= entry.file_size > 0
                else:
                    while source.read(1024 * 1024):
                        pass  # Verify the metadata CRC without materializing it.
                    metadata |= name == METADATA + "module-metadata.bin" and entry.file_size > 0
        if not artifact or not metadata:
            raise ValueError("Expected nonempty Gradle 8.11.1 artifacts and metadata-2.107/module-metadata.bin")
        return len(names), MAX_BYTES - remaining


def filesystem_path(path):
    # Gradle can create dependency paths exceeding the Win32 MAX_PATH limit.
    name = str(path)
    if os.name != "nt" or name.startswith("\\\\?\\"):
        return path
    if name.startswith("\\\\"):
        return Path("\\\\?\\UNC\\" + name[2:])
    return Path("\\\\?\\" + name)


def package(gradle_home, output):
    gradle_home = gradle_home.resolve()
    if output.is_symlink():
        raise ValueError("Choose a regular output path")
    output = output.resolve()
    if gradle_home == (Path.home() / ".gradle").resolve():
        raise ValueError("Warm a dedicated Gradle user home with the public project before exporting")
    if output.is_relative_to(gradle_home):
        raise ValueError("Write the dependency bundle outside the Gradle user home")
    cache = filesystem_path(gradle_home / "caches/modules-2")
    inputs = (cache / "files-2.1", cache / "metadata-2.107")
    if cache.resolve() != cache or not all(path.is_dir() and not path.is_symlink() for path in inputs):
        raise ValueError("The Gradle 8.11.1 dependency cache is missing artifacts or metadata")

    output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output.parent) as directory:
        staged = Path(directory) / output.name
        # Restored/reproducible caches can carry epoch mtimes; the worker needs entry bytes,
        # not original timestamps. Clamp only the exported DOS timestamp to the ZIP range.
        with ZipFile(staged, "w", compression=ZIP_DEFLATED, compresslevel=1, strict_timestamps=False) as archive:
            remaining = MAX_BYTES
            for root in inputs:
                files = sorted(root.rglob("*"))
                for file in files:
                    if file.resolve() != file:
                        raise ValueError(f"Dependency cache contains a link: {file}")
                    if stat.S_ISREG(file.stat().st_mode):
                        remaining -= file.stat().st_size
                        if remaining < 0 or len(archive.infolist()) >= MAX_ENTRIES:
                            raise ValueError("Cache exceeds the worker limit (3 GiB / 90,000 entries)")
                        archive.write(file, file.relative_to(cache.parent).as_posix())
        result = verify(staged)
        staged.replace(output)
        return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--gradle-user-home", type=Path)
    action.add_argument("--check", type=Path, help="Check an exported ZIP without importing or building")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if bool(args.output) != bool(args.gradle_user_home):
        parser.error("--output is required only with --gradle-user-home")
    try:
        count, size = verify(args.check) if args.check else package(args.gradle_user_home, args.output)
    except (OSError, ValueError, BadZipFile, RuntimeError) as error:
        parser.error(str(error))
    print(f"Valid Gradle cache structure: {count} entries, {size} bytes. Project coverage unverified.")
