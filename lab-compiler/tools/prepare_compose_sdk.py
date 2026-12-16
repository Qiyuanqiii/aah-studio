"""Package the Android variants of the pinned Compose dependencies for offline builds."""

import argparse
import hashlib
from pathlib import Path, PurePosixPath
import shutil
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED


def write_runtime_entry(root, name, contents):
    path = PurePosixPath(name)
    if path.is_absolute() or ".." in path.parts or "\\" in name or ":" in name:
        raise ValueError(f"Invalid runtime entry: {name}")
    destination = root / path
    if destination.is_file():
        existing = destination.read_bytes()
        if name.startswith("META-INF/services/"):
            providers = dict.fromkeys((existing + b"\n" + contents).splitlines())
            contents = b"\n".join(providers) + b"\n"
        elif existing != contents:
            raise ValueError(f"Two SDK dependencies provide {name}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(contents)


def collect_jar_resources(jar, runtime):
    with ZipFile(jar) as archive:
        for entry in archive.infolist():
            name = entry.filename
            if entry.is_dir() or name.endswith(".class"):
                continue
            if name.startswith("META-INF/"):
                if not (name.startswith("META-INF/services/") or name.endswith((".kotlin_module", ".version"))):
                    continue
            write_runtime_entry(runtime, name, archive.read(entry))


def collect_artifact(artifact, index, image, abi):
    prefix = f"{index:03}"
    classpath = image / "classpath" / prefix
    classpath.mkdir(parents=True, exist_ok=True)
    runtime = image / "runtime"
    if artifact.suffix == ".jar":
        shutil.copyfile(artifact, classpath / artifact.name)
    elif artifact.suffix == ".aar":
        aar = image / "aar" / prefix / artifact.name
        aar.parent.mkdir(parents=True)
        shutil.copyfile(artifact, aar)
        with ZipFile(artifact) as archive:
            for entry in archive.infolist():
                name = entry.filename
                if name == "classes.jar" or (name.startswith("libs/") and name.endswith(".jar")):
                    jar = classpath / PurePosixPath(name).name
                    if jar.exists():
                        raise ValueError(f"Duplicate classpath jar {name} in {artifact.name}")
                    jar.write_bytes(archive.read(entry))
                if name.startswith(f"jni/{abi}/") and name.endswith(".so"):
                    write_runtime_entry(runtime, "lib/" + name.removeprefix("jni/"), archive.read(entry))
    else:
        raise ValueError(f"Expected an Android AAR or JVM JAR: {artifact}")
    for jar in sorted(classpath.iterdir()):
        collect_jar_resources(jar, runtime)


def prepare(args):
    output = args.output / "compose-sdk"
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=args.output.parent) as temporary:
        image = Path(temporary) / "image"
        image.mkdir()
        shutil.copyfile(args.android_jar, image / "android.jar")
        (image / "maven-coordinates.txt").write_text("\n".join(args.coordinates) + "\n", encoding="utf-8")
        for index, artifact in enumerate(args.artifacts):
            collect_artifact(artifact, index, image, args.abi)

        dex = image / "dex"
        dex.mkdir()
        jars = sorted((image / "classpath").rglob("*.jar"))
        subprocess.run([
            str(args.java), "-Xmx1024m", "-XX:ActiveProcessorCount=4", "-cp", str(args.d8),
            "com.android.tools.r8.D8", "--release", "--min-api", "30", "--lib", str(args.android_jar),
            "--output", str(dex), *map(str, jars),
        ], check=True)

        package = Path(temporary) / "sdk.zip"
        aar_indexes = {f"{index:03}" for index, artifact in enumerate(args.artifacts) if artifact.suffix == ".aar"}
        with ZipFile(package, "w", compression=ZIP_DEFLATED, compresslevel=4) as archive:
            for path in sorted(p for p in image.rglob("*") if p.is_file()):
                relative = path.relative_to(image)
                if relative.parts[0] == "classpath" and relative.parts[1] in aar_indexes:
                    continue  # The device extracts these jars from the bundled AARs.
                entry = ZipInfo(relative.as_posix())
                entry.compress_type = ZIP_DEFLATED
                with path.open("rb") as source, archive.open(entry, "w") as destination:
                    shutil.copyfileobj(source, destination)
        with package.open("rb") as source:
            fingerprint = hashlib.file_digest(source, "sha256").hexdigest()
        # Retain the existing full SDK ZIP format/revision. The signed APK also carries a
        # byte range and SHA-256 so the native counter need not inflate any Compose member.
        with ZipFile(package) as archive:
            entries = archive.infolist()
            index = next(i for i, entry in enumerate(entries) if entry.filename == "android.jar")
            platform = entries[index]
            end = entries[index + 1].header_offset if index + 1 < len(entries) else archive.start_dir
        with (image / "android.jar").open("rb") as source:
            platform_digest = hashlib.file_digest(source, "sha256").hexdigest()
        native_platform = f"{fingerprint} {platform.header_offset} {end - platform.header_offset} {platform.file_size} {platform_digest}"
        package.replace(output / "sdk.zip")
        (output / "sdk.sha256").write_text(fingerprint + "\n", encoding="ascii")
        (output / "counter-platform.txt").write_text(native_platform + "\n", encoding="ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--android-jar", type=Path, required=True)
    parser.add_argument("--java", type=Path, required=True)
    parser.add_argument("--d8", type=Path, required=True)
    parser.add_argument("--abi", choices=["arm64-v8a", "x86_64"], required=True)
    parser.add_argument("--artifacts", type=Path, nargs="+", required=True)
    parser.add_argument("--coordinates", nargs="+", required=True)
    prepare(parser.parse_args())
