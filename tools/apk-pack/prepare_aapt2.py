"""Package pinned Termux AAPT2 and its Android native dependencies."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path, PurePosixPath
import posixpath
import shutil
import sys
import tarfile
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "kotlin-runtime"))
from prepare_jre import ARCHIVES, PREFIX, REPOSITORY, SYSTEM_LIBRARIES, deb_data, fetch, inspect_elf


LOCK = Path(__file__).with_name("termux-packages.json")
NOTICE_FILES = {
    "libprotobuf/LICENSE": (
        "https://raw.githubusercontent.com/protocolbuffers/protobuf/v36.2/LICENSE",
        "6e5e117324afd944dcf67f36cf329843bc1a92229a8cd9bb573d7a83130fea7d",
    ),
    "libprotobuf/utf8-range-LICENSE": (
        "https://raw.githubusercontent.com/protocolbuffers/protobuf/v36.2/third_party/utf8_range/LICENSE",
        "02de69b64fc36d9e938f418e52723e42f0b2b226d58a9cb3c8dcbdf7059f5074",
    ),
}
TERMUX_LICENSES = "termux-licenses_2.2_all.deb"
TERMUX_LICENSES_HASH = "a3265cd1cf7d04754f2fb683eaf5b21918263792fd714457127900c1d6d9bcd9"


def download(abi, cache):
    packages = json.loads(LOCK.read_text(encoding="utf-8"))[abi]
    cache.mkdir(parents=True, exist_ok=True)

    def fetch_package(item):
        package, spec = item
        path = spec["filename"]
        file = cache / PurePosixPath(path).name.replace(":", "_")
        archive = fetch(f"{REPOSITORY}/{path}", file, spec["sha256"])
        if archive.stat().st_size != int(spec["size"]):
            raise ValueError(f"Unexpected package size: {path}")
        return package, archive

    with ThreadPoolExecutor(max_workers=len(packages)) as workers:
        return dict(workers.map(fetch_package, packages.items()))


def stage(output, abi, archives, cache):
    native = output / "jniLibs" / abi
    assets = output / "assets" / "apk-pack"
    assets.mkdir(parents=True, exist_ok=True)
    native.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory() as temporary:
        files = Path(temporary)
        links = {}
        names = {}
        licenses = {}
        aapt2 = files / "aapt2"
        for package, archive in archives.items():
            with tarfile.open(fileobj=deb_data(archive), mode="r:xz") as contents:
                for member in contents:
                    name = member.name.removeprefix("./")
                    if not name.startswith(PREFIX):
                        continue
                    relative = name.removeprefix(PREFIX)
                    path = PurePosixPath(relative)
                    if path.is_absolute() or ".." in path.parts:
                        raise ValueError(f"Invalid package member: {name}")
                    if package == "aapt2" and relative == "bin/aapt2" and member.isfile():
                        aapt2.write_bytes(contents.extractfile(member).read())
                    if path.parent == PurePosixPath("lib") and ".so" in path.name:
                        if member.issym():
                            links[path.name] = posixpath.basename(member.linkname)
                        elif member.isfile():
                            file = files / path.name
                            file.write_bytes(contents.extractfile(member).read())
                            names[path.name] = file
                    if relative.startswith(f"share/doc/{package}/") and member.isfile():
                        licenses[f"{package}/{path.name}"] = contents.extractfile(member).read()

        dependencies = set()
        machine = ARCHIVES[abi][1]

        def include_needed(filename):
            for library in sorted(inspect_elf(filename, machine) - SYSTEM_LIBRARIES):
                if library in dependencies:
                    continue
                path = library
                while path in links:
                    path = links[path]
                if path not in names:
                    raise ValueError(f"Unbundled dependency {library} required by {filename.name}")
                dependencies.add(library)
                # Android's linker expects the dependency's SONAME, which may be a symlink in Termux.
                staged = files / "runtime" / library
                staged.parent.mkdir(exist_ok=True)
                shutil.copyfile(names[path], staged)
                include_needed(staged)

        include_needed(aapt2)
        shutil.copyfile(aapt2, native / "libaah_aapt2.so")
        libraries = BytesIO()
        with ZipFile(libraries, "w") as zip_file:
            for library in sorted(dependencies):
                member = ZipInfo(library)
                member.compress_type = ZIP_DEFLATED
                zip_file.writestr(member, (files / "runtime" / library).read_bytes())
        bundle = libraries.getvalue()
        (assets / "aapt2-libs.zip").write_bytes(bundle)
        (assets / "aapt2-libs.sha256").write_text(sha256(bundle).hexdigest() + "\n", encoding="ascii")
        for path, content in licenses.items():
            license_file = assets / "notices" / path
            license_file.parent.mkdir(parents=True, exist_ok=True)
            license_file.write_bytes(content)
        license_archive = fetch(
            f"{REPOSITORY}/pool/main/t/termux-licenses/{TERMUX_LICENSES}",
            cache / TERMUX_LICENSES,
            TERMUX_LICENSES_HASH,
        )
        with tarfile.open(fileobj=deb_data(license_archive), mode="r:xz") as contents:
            for member in contents:
                name = PurePosixPath(member.name).name
                if member.isfile() and name in {"Apache-2.0.txt", "NCSA.txt"}:
                    (assets / "notices" / name).write_bytes(contents.extractfile(member).read())
        for relative, (url, expected) in NOTICE_FILES.items():
            destination = assets / "notices" / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            license_file = fetch(url, cache / f"protobuf-{destination.name}", expected)
            shutil.copyfile(license_file, destination)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", required=True, choices=ARCHIVES)
    parser.add_argument("--cache-dir", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    stage(args.output, args.abi, download(args.abi, args.cache_dir), args.cache_dir)


if __name__ == "__main__":
    main()
