"""Check an AAH + Gradle Worker pair without installing or running the APKs."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
from tempfile import SpooledTemporaryFile
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_android_elf import SO_NAME, check_segments, read_segments


APP = "dev.aah"
WORKER = "dev.aah.gradleworker"
BUILD = WORKER + ".permission.BUILD"
BIND = APP + ".permission.BIND_GRADLE_BUILD"
VERSIONS = {APP: (20, "0.1.0 Beta"), WORKER: (2, "0.1.1")}
MACHINES = {"arm64-v8a": 183, "x86_64": 62}
WORKER_LIBS = ("java", "javac", "jlink", "jmod", "jspawnhelper", "sqlitejdbc", "aapt2")
APP_LIBS = ("libjava_launcher.so", "libaah_aapt2.so", "libcodex.so", "libssl3.so", "libcrypto3.so")
JRE = ("jre/lib/modules", "jre/lib/server/libjvm.so", "jre/lib/jrt-fs.jar")
WORKER_FILES = JRE + (
    "jre/jmods/java.base.jmod", "gradle-8.11.1/lib/gradle-gradle-cli-main-8.11.1.jar",
    "sdk/platforms/android-35/android.jar", "sdk/build-tools/34.0.0/source.properties",
    "aapt2/libc++_shared.so", "aapt2/libprotobuf.so",
)
COMPILER_FILES = JRE + (
    "compiler/kotlin-stdlib-2.3.21.jar", "compiler/kotlin-compiler-embeddable-2.3.21.jar",
    "compiler/kotlin-compose-compiler-plugin-embeddable-2.3.21.jar",
)


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def sdk(tool, *args):
    program = shutil.which(tool)
    require(program, f"Put Android SDK Build Tools 36.0.0 on PATH: missing {tool}")
    result = subprocess.run([program, *map(str, args)], capture_output=True, encoding="utf-8", errors="replace")
    require(result.returncode == 0, f"{tool} failed: {(result.stderr or result.stdout)[-1000:]}")
    return result.stdout


def certificate(path):
    report = sdk("apksigner", "verify", "--verbose", "--print-certs", path)
    fingerprints = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([\da-fA-F]{64})\s*$", report, re.M)
    require(len(fingerprints) == 1 and re.search(r"^Verified using v[23](?:\.1)? scheme .*: true\s*$", report, re.M),
            f"{path.name}: expected one APK signer and v2 or newer signing")
    return fingerprints[0].lower()


def xml_tree(output):
    """Read aapt's typed binary XML dump. Keep element boundaries, not a flat list of permissions."""
    tree = ET.Element("root")
    stack = [(-1, tree)]
    for line in output.splitlines():
        element = re.fullmatch(r"( *)E: (\S+).*", line)
        if element:
            depth = len(element[1])
            while stack[-1][0] >= depth:
                stack.pop()
            stack.append((depth, ET.SubElement(stack[-1][1], element[2])))
            continue
        attr = re.fullmatch(r" *A: ([\w:.-]+)(?:\(0x[0-9a-f]+\))?=(.*)", line)
        if not attr:
            continue
        name, value = attr.groups()
        number = re.match(r"\(type 0x1[012]\)(0x[\da-f]+)", value)
        if number:
            value = str(int(number[1], 16))
        elif value.startswith('"'):
            value = value.split('"')[1]
        stack[-1][1].set(name, value)
    return single(tree, "manifest")


def single(parent, tag, **attrs):
    matches = [node for node in parent.findall(tag) if all(node.get(k) == v for k, v in attrs.items())]
    require(len(matches) == 1, f"Expected one {tag} {attrs} in the compiled manifest")
    return matches[0]


def manifest(tree, package, variant):
    code, version = VERSIONS[package]
    prefix = f"{package}: "
    require(tree.get("package") == package, prefix + "wrong package")
    require(tree.get("android:versionCode") == str(code) and tree.get("android:versionName") == version,
            prefix + "unexpected package version")
    sdk_tag = single(tree, "uses-sdk")
    require(sdk_tag.get("android:minSdkVersion") == "30" and sdk_tag.get("android:targetSdkVersion") == "36",
            prefix + "unexpected SDK range")
    app = single(tree, "application")
    true = str(0xffffffff)
    require(app.get("android:debuggable", "0") == (true if variant == "debug" else "0"),
            prefix + "wrong debug/release variant")
    require(app.get("android:extractNativeLibs", true) == true, prefix + "native executables must be extracted")
    require(app.get("android:enabled", true) == true and app.get("android:testOnly", "0") == "0",
            prefix + "disabled or test-only application")
    owner, client, peer = (BIND, BUILD, WORKER) if package == APP else (BUILD, BIND, APP)
    permission = single(tree, "permission", **{"android:name": owner})
    require(permission.get("android:protectionLevel") == "2", prefix + owner + " must be signature-only")
    single(tree, "queries/package", **{"android:name": peer})
    requests = [client, "android.permission.INTERNET"]
    if package == WORKER:
        requests.extend(("android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"))
    for name in requests:
        request = single(tree, "uses-permission", **{"android:name": name})
        require("android:maxSdkVersion" not in request.attrib, prefix + "restricted permission " + name)

    def component(kind, name, exported, guarded=False):
        items = [node for node in app.findall(kind)
                 if node.get("android:name") in ("." + name, package + "." + name)]
        require(len(items) == 1 and items[0].get("android:exported") == (true if exported else "0")
                and items[0].get("android:enabled", true) == true, prefix + "invalid " + name)
        if guarded:
            require(items[0].get("android:permission") == owner, prefix + "unguarded " + name)
        return items[0]

    if package == APP:
        component("activity", "MainActivity", True)
        component("service", "GradleBuildSessionService", True, guarded=True)
    else:
        component("activity", "SetupActivity", True)
        component("activity", "BuildActivity", True, guarded=True)
        component("service", "GradleJobService", False)
        provider = component("provider", "GradleJobProvider", True, guarded=True)
        require(provider.get("android:authorities") == WORKER + ".jobs"
                and all(provider.get(key, BUILD) == BUILD for key in ("android:readPermission", "android:writePermission")),
                prefix + "incompatible job provider")


def headers(path, package, variant):
    signer = certificate(path)
    sdk("zipalign", "-c", "-P", "16", "4", path)
    manifest(xml_tree(sdk("aapt", "dump", "xmltree", path, "AndroidManifest.xml")), package, variant)
    return signer


def require_files(archive, names):
    sizes = {info.filename: info.file_size for info in archive.infolist()}
    require(len(sizes) == len(archive.infolist()), "Duplicate ZIP entries")
    for name in names:
        require(sizes.get(name, 0) > 0, "Missing or empty runtime file: " + name)


def check_elf(stream, size, abi, name):
    header = stream.read(20)
    require(header[:6] == b"\x7fELF\x02\x01" and int.from_bytes(header[18:20], "little") == MACHINES[abi],
            f"{name}: expected a {abi} ELF")
    stream.seek(0)
    _, errors = check_segments(read_segments(stream, size), size)
    require(not errors, f"{name}: " + "; ".join(errors))


def runtime(archive, required, abi):
    require(len(archive.infolist()) <= 30_000 and sum(i.file_size for i in archive.infolist()) <= 2 * 1024 ** 3,
            "Runtime exceeds worker extraction limits")
    require_files(archive, required)
    fingerprints = {}
    for item in archive.infolist():
        name = item.filename
        require(len(name) <= 1024 and not re.search(r"[\\:\x00-\x1f]", name)
                and all(part not in ("", ".", "..") for part in name.split("/")), "Invalid runtime path: " + name)
        # The SDK also ships Linux reference programs. Only check Android runtime ELF files here.
        with archive.open(item) as stream:
            if SO_NAME.search(name) and (name.startswith(("jre/", "aapt2/")) or "/" not in name):
                check_elf(stream, item.file_size, abi, name)
                stream.seek(0)
            # Reading to EOF verifies the entry CRC too. Compare shared runtime bytes, not just names and lengths.
            fingerprints[name] = hashlib.file_digest(stream, "sha256").hexdigest()
    return fingerprints


def toolchain(directory, abi):
    assets = directory / "assets/gradle-worker"
    image = assets / "toolchain.zip"
    require(digest(image) == (assets / "toolchain.sha256").read_text(encoding="ascii").strip(),
            "Worker toolchain SHA-256 mismatch")
    with ZipFile(image) as archive:
        runtime(archive, WORKER_FILES, abi)
    for name in WORKER_LIBS:
        lib = directory / "jniLibs" / abi / f"libgradle_{name}.so"
        with lib.open("rb") as stream:
            check_elf(stream, lib.stat().st_size, abi, lib.name)


def asset(apk, path, required, abi):
    image = path + ".zip"
    marker = path + ".sha256"
    require_files(apk, [image, marker])
    require(apk.getinfo(marker).file_size <= 66 and apk.getinfo(image).file_size <= 2 * 1024 ** 3,
            "Invalid asset size: " + image)
    with SpooledTemporaryFile(max_size=8 * 1024 ** 2) as tmp:
        with apk.open(image) as source:
            shutil.copyfileobj(source, tmp, 1024 * 1024)
        tmp.seek(0)
        require(hashlib.file_digest(tmp, "sha256").hexdigest() == apk.read(marker).decode("ascii").strip(),
                "Wrong runtime digest: " + image)
        with ZipFile(tmp) as archive:
            return runtime(archive, required, abi)


def payload(path, package, abi):
    with ZipFile(path) as apk:
        prefix = "lib/" + abi + "/"
        libraries = [f"libgradle_{name}.so" for name in WORKER_LIBS] if package == WORKER else APP_LIBS
        require_files(apk, ["classes.dex", *(prefix + name for name in libraries)])
        with apk.open("classes.dex") as dex:
            require(dex.read(4) == b"dex\n" and apk.getinfo("classes.dex").file_size >= 112, "Invalid classes.dex")
        for item in apk.infolist():
            if item.filename.startswith("lib/") and not item.is_dir():
                require(item.filename.startswith(prefix), "Unexpected ABI: " + item.filename)
                with apk.open(item) as stream:
                    check_elf(stream, item.file_size, abi, item.filename)
        if package == WORKER:
            entries = asset(apk, "assets/gradle-worker/toolchain", WORKER_FILES, abi)
            launcher = "libgradle_aapt2.so"
        else:
            require_files(apk, ["assets/apk-pack/manifest-tool/" + jar for jar in (
                "aah-manifest-merger.jar", "manifest-merger-32.1.1.jar", "sdk-common-32.1.1.jar", "sdklib-32.1.1.jar",
                "common-32.1.1.jar", "guava-33.4.8-jre.jar", "failureaccess-1.0.3.jar", "gson-2.11.0.jar")])
            entries = asset(apk, "assets/kotlin-host/runtime", COMPILER_FILES, abi)
            libs = asset(apk, "assets/apk-pack/aapt2-libs", ("libc++_shared.so", "libprotobuf.so"), abi)
            entries.update({"aapt2/" + name: value for name, value in libs.items()})
            launcher = "libaah_aapt2.so"
        return entries, hashlib.sha256(apk.read(prefix + launcher)).hexdigest()


def verify(app, worker, abi, variant, expected_cert=None):
    require(variant in ("debug", "release") and abi in MACHINES, "Unsupported variant or ABI")
    require(variant != "release" or expected_cert, "Release verification requires a pinned certificate SHA-256")
    observed = {file: (file.stat().st_size, file.stat().st_mtime_ns) for file in (app, worker)}
    signer = headers(worker, WORKER, variant)
    require(headers(app, APP, variant) == signer, "The worker and app have different signing certificates")
    if expected_cert:
        require(expected_cert.lower().replace(":", "") == signer, "Wrong signing certificate")
    app_files, app_aapt2 = payload(app, APP, abi)
    worker_files, worker_aapt2 = payload(worker, WORKER, abi)
    require(app_aapt2 == worker_aapt2 and all(worker_files.get(k) == v for k, v in app_files.items()
                                            if k.startswith(("jre/", "aapt2/"))),
            "The APKs were built with different Android JRE or AAPT2 inputs")
    packages = [{"package": package, "versionCode": VERSIONS[package][0], "versionName": VERSIONS[package][1],
                 "file": path.name, "sha256": digest(path)} for path, package in ((worker, WORKER), (app, APP))]
    require(all((file.stat().st_size, file.stat().st_mtime_ns) == info for file, info in observed.items()),
            "APK changed during verification")
    return {"variant": variant, "abi": abi, "certificateSha256": signer, "installOrder": packages}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app", type=Path, required=True)
    parser.add_argument("--worker", type=Path, required=True)
    parser.add_argument("--variant", choices=("debug", "release"), required=True)
    parser.add_argument("--abi", choices=MACHINES, required=True)
    parser.add_argument("--cert-sha256", help="Trusted signing certificate SHA-256 (required for release)")
    args = parser.parse_args()
    try:
        result = verify(args.app, args.worker, args.abi, args.variant, args.cert_sha256)
    except (ValueError, OSError, BadZipFile, RuntimeError) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
