"""Export one isolated debug test run. This never starts instrumentation or sends a model request."""

import argparse
import errno
import hashlib
import json
import os
import re
import subprocess
import sys
from tempfile import TemporaryDirectory
import zipfile
from pathlib import Path


def source_hash(files):
    # org.json.JSONArray on Android also escapes forward slashes.
    items = ["", *(v for k in sorted(files) for v in (k, files[k]))]
    raw = json.dumps(items, ensure_ascii=False, separators=(",", ":")).replace("/", r"\/")
    return hashlib.sha256(raw.encode()).hexdigest()


def publish_new_directory(stage, dest):
    """Publish a staged directory atomically, without replacing even an empty directory."""
    if sys.platform == "win32":
        # os.rename on Windows refuses an existing destination (unlike POSIX rename).
        os.rename(stage, dest)
        return

    # POSIX rename alone can replace an empty directory after an existence check.
    # Require an exclusive native operation; never fall back to check-then-rename.
    unsupported = OSError(errno.ENOTSUP, "Atomic no-replace directory rename is unavailable", str(dest))
    if sys.platform not in ("linux", "darwin"):
        raise unsupported

    try:
        import ctypes
    except ImportError as error:
        raise unsupported from error
    libc = ctypes.CDLL(None, use_errno=True)
    source, target = os.fsencode(stage), os.fsencode(dest)
    if sys.platform == "linux":
        rename = getattr(libc, "renameat2", None)
        types = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
        # AT_FDCWD = -100; RENAME_NOREPLACE = 1 (Linux UAPI).
        args = (-100, source, -100, target, 1)
    else:
        rename = getattr(libc, "renamex_np", None)
        types = (ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint)
        args = (source, target, 0x4)  # Darwin RENAME_EXCL, <sys/stdio.h>.
    if rename is None:
        raise unsupported
    rename.argtypes = types
    rename.restype = ctypes.c_int
    if rename(*args) != 0:
        code = ctypes.get_errno()
        raise OSError(code, f"Atomic no-replace directory rename: {os.strerror(code)}", str(dest))


def collect(serial, log, output):
    tag = log.stem
    if not re.fullmatch(r"lab14-[a-z0-9-]{1,48}", tag):
        raise ValueError("Use the original project log name")
    dest = output / tag
    if dest.exists() or dest.is_symlink():
        raise FileExistsError(f"Export destination already exists: {dest}")
    log_bytes = log.read_bytes()
    matches = re.findall(r"^INSTRUMENTATION_STATUS: aahProjectResult=(.+)$",
                         log_bytes.decode("utf-8-sig"), re.MULTILINE)
    if len(matches) != 1:
        raise ValueError("Expected exactly one project result")
    row = json.loads(matches[0])
    scenario = row["scenario"]
    scope = {"ledger": "ledger", "budget": "ledger", "receipt": "receipt", "history": "history"}[scenario]
    if row["label"] != tag or row["package"] != "dev.aah.trial." + scope:
        raise ValueError("Different test label or package")

    def command(name):
        path = f"files/tablet-acceptance/{tag}/{name}"
        return ["adb", "-s", serial, "exec-out", "run-as", "dev.aah", "cat", path]

    def read(name):
        return subprocess.check_output(command(name), timeout=90)

    receipt = read("receipt.json")
    if json.loads(receipt) != row:
        raise ValueError("Device receipt differs from the captured test result")
    before = json.loads(read("input.json"))
    after = json.loads(read("sources.json"))
    names = set(before) | set(after)
    if not all(re.fullmatch(r"(?:[\w-]+/)*[\w-]+(?:\.gradle)?\.(?:kt|kts|properties|xml)", name, re.ASCII)
               for name in names):
        raise ValueError("Unexpected path in the test project")
    if source_hash(after) != row["finalSha256"]:
        raise ValueError("Saved sources differ from the measured result")
    changed = {path for path in names if before.get(path) != after.get(path)}
    if changed != set(row["changed"]) or any(
            not path.startswith(f"app/src/main/kotlin/dev/aah/trial/{scope}/") for path in changed):
        raise ValueError("Unexpected file changes")
    # Only publish after the exact log, text, and (when present) device APK are verified and closed.
    # A failed write or interrupted transfer must leave the tag available for retry.
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output, prefix=".aah-export-") as tmp:
        stage = Path(tmp) / tag
        stage.mkdir()
        (stage / "receipt.json").write_bytes(receipt)
        (stage / "run.txt").write_bytes(log_bytes)
        for folder, sources in (("initial", before), ("source", after)):
            for name, contents in sources.items():
                target = stage / folder / name
                target.parent.mkdir(parents=True, exist_ok=True)
                with target.open("xb") as stream:
                    stream.write(contents.encode("utf-8"))
        if row["signed"]:
            apk = stage / "app.apk"
            # adb writes directly to the staged file: no APK-sized stdout object or BytesIO.
            with apk.open("xb") as stream:
                subprocess.run(command("app.apk"), stdout=stream, check=True, timeout=90)
            with apk.open("rb") as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != row["apkSha256"]:
                    raise ValueError("Device APK differs from its build receipt")
            with zipfile.ZipFile(apk) as archive:
                if "classes.dex" not in archive.namelist() or archive.testzip() is not None:
                    raise ValueError("Invalid APK")
        publish_new_directory(stage, dest)
    return dest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--log", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    print(collect(args.serial, args.log, args.output))
