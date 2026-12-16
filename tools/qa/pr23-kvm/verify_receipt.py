#!/usr/bin/env python3
"""Fail-closed synthetic evidence export. Never copy raw UI XML, fixture APKs, keys or logs."""
import hashlib
import json
from pathlib import Path
import re
import struct
import sys
import uuid
import zlib


CASES = (
    "native-jks-refused",
    "native-p12-imported",
    "ordinary-debug-apk-archived",
    "explicit-sign-rejected-and-approved-apk-archived",
)
SHOTS = (
    "jks-refused", "p12-imported", "saf-confirmation", "debug-archive",
    "signing-confirmation", "signing-rejected", "signed-archive",
)
HEX = re.compile(r"[0-9a-f]{64}\Z")
TAG = re.compile(r"[A-Za-z0-9_-]{1,96}\Z")


def read_published_png(path):
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 1_500_000:
        raise ValueError("Screenshot missing or out of bounds")
    b = path.read_bytes()
    if not b.startswith(b"\x89PNG\r\n\x1a\n"):
        raise ValueError("Invalid screenshot signature")
    pos, kept, chunks = 8, bytearray(b[:8]), []
    while pos < len(b):
        if pos + 12 > len(b):
            raise ValueError("Invalid screenshot container")
        n, tag = struct.unpack_from(">I4s", b, pos)
        end = pos + 12 + n
        payload = b[pos + 8:end - 4]
        if end > len(b) or zlib.crc32(tag + payload) != struct.unpack(">I", b[end-4:end])[0]:
            raise ValueError("Invalid screenshot CRC")
        if tag in {b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"}:
            kept.extend(b[pos:end])
            chunks.append(tag)
        if tag == b"IHDR":
            w, h, depth, colors, *_ = struct.unpack(">IIBBBBB", payload)
            if not (0 < w <= 480 and 0 < h <= 960 and depth == 8 and colors in (2, 6)):
                raise ValueError("Unexpected screenshot size or color format")
        if tag == b"IEND" and end != len(b):
            raise ValueError("Screenshot has trailing data")
        pos = end
    if not chunks or chunks[0] != b"IHDR" or chunks[-1] != b"IEND" or b"IDAT" not in chunks:
        raise ValueError("Incomplete screenshot")
    return bytes(kept)


def apk_evidence(src, variant, imported):
    out = {}
    out["archive_name"] = f"dev.aah.fixture.releasegate-{variant}.apk"
    if src["archive_name"] != out["archive_name"]:
        raise ValueError("Unconfirmed output role")
    identity = src["archive_id"]
    if str(uuid.UUID(identity)) != identity:
        raise ValueError("Unconfirmed archive identity")
    out["archive_id"] = identity
    for k in ("apk_sha256", "certificate_sha256"):
        v = src[k]
        if not isinstance(v, str) or not HEX.fullmatch(v):
            raise ValueError("Unconfirmed output hash")
        out[k] = v
    if (out["certificate_sha256"] == imported) != (variant == "signed"):
        raise ValueError("Wrong APK signer for requested signing role")
    if src.get("tests_run") != 1 or src.get("tests_failed") != 0:
        raise ValueError("Synthetic project test is not confirmed")
    out.update(tests_run=1, tests_failed=0)
    return out


def publish(raw_dir, dest, expected, exit_code):
    if not HEX.fullmatch(expected):
        raise ValueError("Missing approved synthetic signer")
    dest.mkdir(parents=True, exist_ok=True)
    expected_file = raw_dir / "device-result.json"
    result = {
        "status": "FAIL", "driver_exit_code": exit_code,
        "tests": [{"name": name, "status": "NOT_VERIFIED"} for name in CASES],
        "synthetic_p12_signer_sha256": expected,
    }
    try:
        if expected_file.is_symlink() or expected_file.stat().st_size > 32_768:
            raise ValueError("Untrusted driver evidence")
        raw = json.loads(expected_file.read_text())
        rows = raw["tests"]
        if [x["name"] for x in rows] != list(CASES) or not all(x["status"] in {"PASS", "FAIL"} for x in rows):
            raise ValueError("Missing or unrecognized case status")
        result["tests"] = [{"name": x["name"], "status": x["status"]} for x in rows]
        if exit_code or raw["status"] != "PASS" or not all(x["status"] == "PASS" for x in rows):
            error = raw.get("error", {})
            result["failure"] = {
                field: error[field] for field in ("stage", "code")
                if isinstance(error.get(field), str) and TAG.fullmatch(error[field])
            }
            raise ValueError("Android cases did not all pass")
        if raw.get("persisted_after_restart") is not True or raw.get("not_installed") is not True:
            raise ValueError("No verified durable archives or unsafe package state")
        debug = apk_evidence(raw["debug"], "debug", expected)
        signed = apk_evidence(raw["signed"], "signed", expected)
        if debug["archive_id"] == signed["archive_id"] or debug["apk_sha256"] == signed["apk_sha256"]:
            raise ValueError("Debug and signed APKs must be distinct")
        shots = {}
        for name in SHOTS:
            data = read_published_png(raw_dir / (name + ".png"))
            shots[name + ".png"] = data
        result["screenshots_sha256"] = {name: hashlib.sha256(data).hexdigest() for name, data in shots.items()}
        for name, data in shots.items():
            (dest / name).write_bytes(data)
        result.update(status="PASS", executed=4, passed=4, failed=0, skipped=0,
                      debug=debug, signed=signed, persisted_after_restart=True, not_installed=True)
    except (OSError, KeyError, ValueError, TypeError, AttributeError, struct.error) as exc:
        result["validation"] = str(exc) if isinstance(exc, ValueError) and type(exc) is ValueError else type(exc).__name__
        # Checker messages are static. Unknown driver/hash or JSON errors are not reflected verbatim.
        if not re.fullmatch(r"[A-Za-z /_-]{1,80}", result["validation"]):
            result["validation"] = "device evidence incomplete"
    (dest / "device-result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(result["status"] + " #23 Android signing and persisted archives; " +
          (f"{result['passed']}/4, {result['skipped']} skipped" if result["status"] == "PASS" else "not authorized to merge"))
    return 0 if result["status"] == "PASS" else 1


if __name__ == "__main__":
    checked = publish(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3], int(sys.argv[4]))
    raise SystemExit(checked)
