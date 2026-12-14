"""Export one isolated debug test run. This never starts instrumentation or sends a model request."""

import argparse
import hashlib
import io
import json
import re
import subprocess
import zipfile
from pathlib import Path


def source_hash(files):
    # org.json.JSONArray on Android also escapes forward slashes.
    items = ["", *(v for k in sorted(files) for v in (k, files[k]))]
    raw = json.dumps(items, ensure_ascii=False, separators=(",", ":")).replace("/", r"\/")
    return hashlib.sha256(raw.encode()).hexdigest()


def collect(serial, log, output):
    tag = log.stem
    if not re.fullmatch(r"lab14-[a-z0-9-]{1,48}", tag):
        raise ValueError("Use the original project log name")
    matches = re.findall(r"^INSTRUMENTATION_STATUS: aahProjectResult=(.+)$",
                         log.read_text(encoding="utf-8-sig"), re.MULTILINE)
    if len(matches) != 1:
        raise ValueError("Expected exactly one project result")
    row = json.loads(matches[0])
    scenario = row["scenario"]
    scope = {"ledger": "ledger", "budget": "ledger", "receipt": "receipt", "history": "history"}[scenario]
    if row["label"] != tag or row["package"] != "dev.aah.trial." + scope:
        raise ValueError("Different test label or package")

    def read(name):
        path = f"files/tablet-acceptance/{tag}/{name}"
        return subprocess.check_output(["adb", "-s", serial, "exec-out", "run-as", "dev.aah", "cat", path],
                                       timeout=90)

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
    files = {Path("receipt.json"): receipt}
    for folder, sources in (("initial", before), ("source", after)):
        for name, contents in sources.items():
            files[Path(folder) / name] = contents.encode("utf-8")
    if row["signed"]:
        apk = read("app.apk")
        if hashlib.sha256(apk).hexdigest() != row["apkSha256"]:
            raise ValueError("Device APK differs from its build receipt")
        with zipfile.ZipFile(io.BytesIO(apk)) as archive:
            if "classes.dex" not in archive.namelist() or archive.testzip() is not None:
                raise ValueError("Invalid APK")
        files[Path("app.apk")] = apk
    dest = output / tag
    dest.mkdir(parents=True, exist_ok=False)
    for path, data in files.items():
        target = dest / path
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("xb") as stream:
            stream.write(data)
    return dest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--log", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    print(collect(args.serial, args.log, args.output))
