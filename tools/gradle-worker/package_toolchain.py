"""Build the Gradle worker's Android toolchain from local, verified inputs."""

import argparse
import hashlib
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "kotlin-runtime"))
from prepare_jre import ARCHIVES, PACKAGES, PREFIX, RUNTIME, deb_data, inspect_elf


GRADLE_VERSION = "8.11.1"
GRADLE_SHA256 = "f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6"
SDK_PLATFORM_SHA256 = "0988cacad01b38a18a47bac14a0695f246bc76c1b06c0eeb8eb0dc825ab0c8e0"
SDK_BUILD_TOOLS_SHA256 = "e858c4b60069d0431051b225d384413b1643e1289b00a4825aed347f25bd510f"
XERIAL_SHA256 = "ba3f59c95055221dfacd99d9c3d9e28e9cb09379fba26d8ad041c950f809c085"
SQLITE_SHA256 = "01df06a84803c1ab4d62c64e995b151b2dbcf5dbc93bbc5eee213cb18225d987"
JAVA_EXECUTABLES = {
    "bin/java": "libgradle_java.so",
    "bin/javac": "libgradle_javac.so",
    "bin/jlink": "libgradle_jlink.so",
    "bin/jmod": "libgradle_jmod.so",
    "lib/jspawnhelper": "libgradle_jspawnhelper.so",
}


def sha256(path):
    with path.open("rb") as contents:
        return hashlib.file_digest(contents, "sha256").hexdigest()


def verify(path, expected):
    if sha256(path) != expected:
        raise ValueError(f"Toolchain input SHA-256 mismatch: {path}")


def copy_zip(source, dest, prefix="", rename="", omit=()):
    for member in source.infolist():
        if member.is_dir() or not member.filename.startswith(prefix) or member.filename in omit:
            continue
        with source.open(member) as contents:
            add(dest, rename + member.filename.removeprefix(prefix), contents)


def add(dest, name, contents):
    entry = ZipInfo(name)
    entry.compress_type = ZIP_DEFLATED
    entry.external_attr = 0o100444 << 16
    with dest.open(entry, "w") as out:
        shutil.copyfileobj(contents, out, 1024 * 1024)


def add_file(dest, name, path):
    with path.open("rb") as contents:
        add(dest, name, contents)


def stage_jdk(args, native, bundle):
    _, machine = ARCHIVES[args.abi]
    expected = PACKAGES["openjdk-17"][1 if args.abi == "arm64-v8a" else 2]
    verify(args.openjdk_deb, expected)
    copied = set()
    with tarfile.open(fileobj=deb_data(args.openjdk_deb), mode="r|xz") as archive:
        for member in archive:
            name = member.name.removeprefix("./").removeprefix(PREFIX + RUNTIME)
            if not member.isfile():
                continue
            if name in JAVA_EXECUTABLES:
                path = native / JAVA_EXECUTABLES[name]
                with archive.extractfile(member) as contents, path.open("wb") as out:
                    shutil.copyfileobj(contents, out)
                inspect_elf(path, machine)
                copied.add(name)
            elif name == "jmods/java.base.jmod":
                with archive.extractfile(member) as contents:
                    add(bundle, f"jre/{name}", contents)
                copied.add(name)
    if copied != set(JAVA_EXECUTABLES) | {"jmods/java.base.jmod"}:
        raise ValueError("The pinned OpenJDK package is missing build-worker tools")


def build_sqlite(args, work, native, bundle):
    verify(args.sqlite_jdbc_source, XERIAL_SHA256)
    verify(args.sqlite_amalgamation, SQLITE_SHA256)
    with ZipFile(args.sqlite_jdbc_source) as source:
        source.extractall(work)
    with ZipFile(args.sqlite_amalgamation) as source:
        source.extractall(work)
    xerial = work / "sqlite-jdbc-3.41.2.2"
    amalgamation = work / "sqlite-amalgamation-3410200"
    java = xerial / "src/main/java"
    native_db = java / "org/sqlite/core/NativeDB"
    headers = work / "jni"
    headers.mkdir()
    subprocess.run([str(args.javac), "-d", str(headers), "-h", str(headers), "-sourcepath", str(java),
                    str(native_db.with_suffix(".java"))], check=True)
    (headers / "org_sqlite_core_NativeDB.h").rename(headers / "NativeDB.h")

    # Match the SQLite amalgamation and extension registration in xerial's release Makefile.
    extension_header = amalgamation / "sqlite3ext.h"
    extension_header.write_text(extension_header.read_text(encoding="utf-8").replace(
        "sqlite3_api;", "sqlite3_api = 0;"), encoding="utf-8")
    sqlite_c = amalgamation / "sqlite3.c"
    code = sqlite_c.read_text(encoding="utf-8")
    code = code.replace("\nopendb_out:",
        "\n  if(!db->mallocFailed && rc==SQLITE_OK){\n"
        "    int RegisterExtensionFunctions(sqlite3 *db);\n"
        "    rc = RegisterExtensionFunctions(db);\n"
        "  }\nopendb_out:")
    options = "static const char * const sqlite3azCompileOpt[] = {"
    code = code.replace(options, options + '\n  "JDBC_EXTENSIONS",')
    extensions = xerial / "src/main/ext/extension-functions.c"
    sqlite_c.write_text(code + "\n" + extensions.read_text(encoding="utf-8"), encoding="utf-8")

    arch, machine = ARCHIVES[args.abi]
    host = {"Windows": "windows-x86_64", "Linux": "linux-x86_64", "Darwin": "darwin-x86_64"}[platform.system()]
    clang = args.ndk / "toolchains/llvm/prebuilt" / host / "bin" / (
        "clang.exe" if platform.system() == "Windows" else "clang")
    config = [
        "SQLITE_ENABLE_LOAD_EXTENSION=1", "SQLITE_HAVE_ISNAN", "HAVE_USLEEP=1", "SQLITE_ENABLE_COLUMN_METADATA",
        "SQLITE_CORE", "SQLITE_ENABLE_FTS3", "SQLITE_ENABLE_FTS3_PARENTHESIS", "SQLITE_ENABLE_FTS5",
        "SQLITE_ENABLE_RTREE", "SQLITE_ENABLE_STAT4", "SQLITE_ENABLE_DBSTAT_VTAB", "SQLITE_ENABLE_MATH_FUNCTIONS",
        "SQLITE_THREADSAFE=1", "SQLITE_DEFAULT_MEMSTATUS=0", "SQLITE_DEFAULT_FILE_PERMISSIONS=0666",
        "SQLITE_MAX_VARIABLE_NUMBER=250000", "SQLITE_MAX_MMAP_SIZE=1099511627776", "SQLITE_MAX_LENGTH=2147483647",
        "SQLITE_MAX_COLUMN=32767", "SQLITE_MAX_SQL_LENGTH=1073741824", "SQLITE_MAX_FUNCTION_ARG=127",
        "SQLITE_MAX_ATTACHED=125", "SQLITE_MAX_PAGE_COUNT=4294967294",
    ]
    output = native / "libgradle_sqlitejdbc.so"
    subprocess.run([str(clang), f"--target={arch}-linux-android30", "-shared", "-Os", "-fPIC", "-fvisibility=hidden",
                    "-Wl,-z,max-page-size=16384,-z,common-page-size=16384", "-Wl,-soname,libgradle_sqlitejdbc.so",
                    "-Wl,--strip-all", f"-I{headers}", f"-I{amalgamation}", *[f"-D{flag}" for flag in config],
                    str(sqlite_c), str(native_db.with_suffix(".c")), "-lm", "-ldl", "-o", str(output)], check=True)
    inspect_elf(output, machine)
    for name in ("LICENSE", "LICENSE.zentus"):
        add_file(bundle, f"legal/sqlite-jdbc/{name}", xerial / name)


def package(args):
    verify(args.gradle_zip, GRADLE_SHA256)
    verify(args.platform_zip, SDK_PLATFORM_SHA256)
    verify(args.build_tools_zip, SDK_BUILD_TOOLS_SHA256)
    runtime = args.kotlin_runtime / "assets/kotlin-host"
    aapt2 = args.aapt2_bundle / "assets/apk-pack"
    verify(runtime / "runtime.zip", (runtime / "runtime.sha256").read_text().strip())
    verify(aapt2 / "aapt2-libs.zip", (aapt2 / "aapt2-libs.sha256").read_text().strip())

    args.output.parent.mkdir(parents=True, exist_ok=True)
    if args.output.exists():
        raise FileExistsError(f"Choose a new toolchain output directory: {args.output}")
    with TemporaryDirectory(dir=args.output.parent) as temp:
        work = Path(temp)
        stage = work / "bundle"
        assets = stage / "assets/gradle-worker"
        native = stage / "jniLibs" / args.abi
        assets.mkdir(parents=True)
        native.mkdir(parents=True)
        shutil.copy2(args.aapt2_bundle / "jniLibs" / args.abi / "libaah_aapt2.so", native / "libgradle_aapt2.so")
        inspect_elf(native / "libgradle_aapt2.so", ARCHIVES[args.abi][1])

        image = assets / "toolchain.zip"
        with ZipFile(image, "w") as bundle:
            with ZipFile(runtime / "runtime.zip") as source:
                copy_zip(source, bundle, "jre/", "jre/")
            with ZipFile(aapt2 / "aapt2-libs.zip") as source:
                copy_zip(source, bundle, rename="aapt2/")
            with ZipFile(args.gradle_zip) as source:
                copy_zip(source, bundle, f"gradle-{GRADLE_VERSION}/", f"gradle-{GRADLE_VERSION}/")
            with ZipFile(args.platform_zip) as source:
                copy_zip(source, bundle, "android-35/", "sdk/platforms/android-35/")
            with ZipFile(args.build_tools_zip) as source:
                copy_zip(source, bundle, "android-14/", "sdk/build-tools/34.0.0/", ("android-14/aapt2",))
            stage_jdk(args, native, bundle)
            build_sqlite(args, work, native, bundle)
        (assets / "toolchain.sha256").write_text(sha256(image) + "\n", encoding="ascii")
        stage.rename(args.output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", choices=ARCHIVES, required=True)
    for option in ("kotlin-runtime", "aapt2-bundle", "openjdk-deb", "gradle-zip", "platform-zip", "build-tools-zip",
                   "sqlite-jdbc-source", "sqlite-amalgamation", "javac", "ndk", "output"):
        parser.add_argument(f"--{option}", type=lambda path: Path(path).resolve(), required=True)
    package(parser.parse_args())
