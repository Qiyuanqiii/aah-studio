"""Build the signed APK's offline JRE image and compiler class path."""
import argparse
import hashlib
import platform
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from prepare_jre import ARCHIVES, download, stage


def build_launcher(ndk, abi, source, output):
    tag = {"Windows": "windows-x86_64", "Linux": "linux-x86_64", "Darwin": "darwin-x86_64"}[platform.system()]
    clang = ndk / "toolchains/llvm/prebuilt" / tag / "bin" / ("clang.exe" if platform.system() == "Windows" else "clang")
    if not clang.is_file():
        raise ValueError(f"Install Android NDK r27d or newer and set -PkotlinNdkDir to the NDK root: {ndk}")
    triple = {"arm64-v8a": "aarch64-linux-android30", "x86_64": "x86_64-linux-android30"}[abi]
    subprocess.run([str(clang), f"--target={triple}", "-std=c11", "-O2", "-fPIE", "-pie",
                    "-Wall", "-Wextra", "-Werror", "-Wl,-z,relro,-z,now",
                    "-Wl,-z,max-page-size=16384,-z,common-page-size=16384",
                    str(source), "-ldl", "-o", str(output)], check=True)


def prepare(abi, cache, output, jars, ndk, launcher_source):
    assets = output / "assets/kotlin-host"
    native = output / "jniLibs" / abi
    assets.mkdir(parents=True, exist_ok=True)
    native.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output) as tmp:
        work = Path(tmp)
        staged = work / "openjdk"
        stage(download(cache, abi), abi, staged, ndk)
        build_launcher(ndk, abi, launcher_source, native / "libjava_launcher.so")
        # The Android OpenJDK locates lib/modules relative to lib/server/libjvm.so.
        # Keep this relative layout even though the launcher is installed by PackageManager.
        entries = {p.relative_to(staged).as_posix(): p for p in (staged / "jre").rglob("*") if p.is_file()}
        for lib in (staged / "native").iterdir():
            parent = "jre/lib/server" if lib.name == "libjvm.so" else "jre/lib"
            entries[f"{parent}/{lib.name}"] = lib
        for jar in jars:
            name = "compiler/" + jar.name
            if name in entries:
                raise ValueError(f"Duplicate compiler dependency: {jar.name}")
            entries[name] = jar
        for expected in ("jre/lib/modules", "jre/lib/server/libjvm.so", "jre/lib/jrt-fs.jar",
                         "compiler/kotlin-stdlib-2.3.21.jar", "compiler/kotlin-compiler-embeddable-2.3.21.jar"):
            if expected not in entries:
                raise ValueError(f"Missing runtime input: {expected}")
        image = work / "runtime.zip"
        with ZipFile(image, "w") as package:
            for name, path in sorted(entries.items()):
                entry = ZipInfo(name)
                entry.compress_type = ZIP_DEFLATED
                entry.external_attr = 0o100444 << 16
                with path.open("rb") as source, package.open(entry, "w") as dest:
                    shutil.copyfileobj(source, dest, 1024 * 1024)
        with image.open("rb") as src:
            revision = hashlib.file_digest(src, "sha256").hexdigest()
        image.replace(assets / "runtime.zip")
        (assets / "runtime.sha256").write_text(revision + "\n", encoding="ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", required=True, choices=ARCHIVES)
    parser.add_argument("--cache-dir", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--jars", required=True, nargs="+", type=Path)
    parser.add_argument("--ndk", required=True, type=Path)
    parser.add_argument("--launcher", required=True, type=Path)
    args = parser.parse_args()
    prepare(args.abi, args.cache_dir, args.output, args.jars, args.ndk, args.launcher)
