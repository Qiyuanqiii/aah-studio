"""Stage the pinned 16 KiB-compatible Termux OpenJDK runtime for Android APKs."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from hashlib import file_digest
from io import BytesIO
from pathlib import Path, PurePosixPath
import platform
import shutil
import struct
import subprocess
import tarfile
from tempfile import TemporaryDirectory
from urllib.request import urlopen


REPOSITORY = "https://packages.termux.dev/apt/termux-main"
PREFIX = "data/data/com.termux/files/usr/"
RUNTIME = "lib/jvm/java-17-openjdk/"
ARCHIVES = {"arm64-v8a": ("aarch64", 183), "x86_64": ("x86_64", 62)}
PAGE_SIZE = 16_384
SYSTEM_LIBRARIES = {"libc.so", "libdl.so", "liblog.so", "libm.so"}
SPAWN_SOURCE = (
    "https://raw.githubusercontent.com/termux/termux-packages/"
    "18e1ade601f424b7b2690607c50f5ca1fc6de0de/packages/libandroid-spawn"
)
SPAWN_HASHES = {
    "posix_spawn.cpp": "5267405b1b14fcbe885bd815d9bd5dde94144dc90b319d6f4be17e47f43bcad3",
    "posix_spawn.h": "5cc27528237cf17727709eaab624f20878b71013b2eb265e3a6e6dae1e4294a0",
}

# Termux Packages indexes from InRelease dated 2026-11-25, verified with official
# Termux repository signing key CC72CF8BA7DBFA0182877D045A897D96E57CF20C.
# Each row contains the package version, then the aarch64 and x86_64 SHA-256.
PACKAGES = {
    "openjdk-17": (
        "17.0.21.1",
        "2a5d2dd9da2bca153877b664a100495262562c4a7bb6c850b00c1d6412b4c6b8",
        "d72dba312ac045754a313b61d7923c5e0bd79199e32da6e9f17be75d7b57d0f6",
    ),
    "libandroid-shmem": (
        "0.7",
        "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6",
        "ffa9e4c87467b158b148d0ff92dda796aa038276c2075af3269cdcdb06f25797",
    ),
    "libandroid-spawn": (
        "0.3",
        "7988fa788ef48ab5da9660443905a2e4099ac36221739d72f5c39acc644b4d1c",
        "778b109cb78719faaae0643eee943146a5ab1056bf607036c5ea258636d11868",
    ),
    "libandroid-sysv-semaphore": (
        "0.1-1",
        "c3369a92814690d56278d0455ae6df7bf2ad7678ae9543e86d1e3aa433937c69",
        "bb13235269380e93d07dc350bdcd9cbd0e0634c46a6085764c8101e2c1ecb723",
    ),
    "libc++": (
        "30",
        "53d0b84a7ba7459024257cb94d5b136fe13ef858567f65a8064b35950799f2ca",
        "c9bcd9a8067a19c9c0e4893a72d314a2e37d6b67ce8dd05c67b9bbacad044b4f",
    ),
    "libiconv": (
        "1.19.1",
        "a1c6323eff4f660e16ae6f5832356444b3269c19a4f61146355a49e7c4be5ed1",
        "3eb0c454676ad24d26c79601721b2eb3f9485c611ad0179fb86b17229344f46d",
    ),
    "libjpeg-turbo": (
        "3.2.1",
        "3e46721f2fbb10d5f53a45b99e2549d18a34ca3751aa4b704b3404fcdea5f8e7",
        "9a4399b4e26c58b98a2d9f38bfc7c0db883db273627efade044a08eabc54d04c",
    ),
    "littlecms": (
        "2.20",
        "20be10d39b67e50366e172d11e7f3895fa2a71b5a86139713a101fa1d3b8d015",
        "bfc8c267668667787c7b1397bc57473cf25370c104ef5519527df83f6cf21d1b",
    ),
    "zlib": (
        "1.4",
        "e3027565ae50bcd8ba5113c988b589754ae192c9cc3e6afbe3e4ed7c06b2598e",
        "55ab8f16e492d6ed03c2e2bf701af52cf54a313442dd7adedd3d6f3e3eba2e4f",
    ),
    "alsa-lib": (
        "1.2.16.1",
        "34d850de4cf6a832b638a125ac2b029a46697e7a44c66f88fb388486c93314a5",
        "c3aaaa9263a5029c00a1837863356e2d4a3bdb1ecef5bd6dc48d7336273a0a41",
    ),
}
COMMON_PACKAGES = {
    "ca-certificates-java": (
        "1:2026.11.05-1", "fec53dea27c7f765487e3c3b63faa7d6134d5b91cec609c02e9a86908d5b954c"
    ),
    "termux-licenses": (
        "2.2", "a3265cd1cf7d04754f2fb683eaf5b21918263792fd714457127900c1d6d9bcd9"
    ),
}
DEPENDENCIES = {
    "libandroid-shmem": {"libandroid-shmem.so": "libandroid-shmem.so"},
    # Extract the package's notice; its 4 KiB-aligned ELF is rebuilt from source.
    "libandroid-spawn": {},
    "libandroid-sysv-semaphore": {"libandroid-sysv-semaphore.so": "libandroid-sysv-semaphore.so"},
    "libc++": {"libc++_shared.so": "libc++_shared.so"},
    "libiconv": {"libcharset.so": "libcharset.so", "libiconv.so": "libiconv.so"},
    "libjpeg-turbo": {"libjpeg.so.8.3.2": "libjpeg.so.8"},
    "littlecms": {"liblcms2.so": "liblcms2.so"},
    "zlib": {"libz.so.1.4": "libz.so.1"},
    "alsa-lib": {"libasound.so": "libasound.so"},
}


def digest(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def fetch(url, target, expected):
    if not target.is_file():
        with TemporaryDirectory(dir=target.parent) as temporary:
            pending = Path(temporary) / target.name
            with urlopen(url, timeout=120) as source, pending.open("wb") as out:
                shutil.copyfileobj(source, out)
            if digest(pending) != expected:
                raise ValueError(f"Termux input failed SHA-256 verification: {url}")
            pending.replace(target)
    if digest(target) != expected:
        raise ValueError(f"Pinned Termux input SHA-256 mismatch: {target}")
    return target


def download(cache, abi):
    cache.mkdir(parents=True, exist_ok=True)
    spawn = cache / "spawn-source"
    spawn.mkdir(exist_ok=True)
    arch, _ = ARCHIVES[abi]
    index = 1 if abi == "arm64-v8a" else 2

    def fetch_package(name, version, package_arch, expected):
        filename = f"{name}_{version}_{package_arch}.deb"
        category = name[:4] if name.startswith("lib") else name[0]
        url = f"{REPOSITORY}/pool/main/{category}/{name}/{filename}"
        return name, fetch(url, cache / filename.replace(":", "_"), expected)

    with ThreadPoolExecutor(max_workers=8) as workers:
        futures = [
            workers.submit(fetch_package, name, row[0], arch, row[index])
            for name, row in PACKAGES.items()
        ] + [
            workers.submit(fetch_package, name, version, "all", expected)
            for name, (version, expected) in COMMON_PACKAGES.items()
        ]
        for name, expected in SPAWN_HASHES.items():
            fetch(f"{SPAWN_SOURCE}/{name}", spawn / name, expected)
        return dict(future.result() for future in futures), spawn


def deb_data(package):
    with package.open("rb") as stream:
        if stream.read(8) != b"!<arch>\n":
            raise ValueError(f"Invalid Debian archive: {package}")
        while header := stream.read(60):
            name = header[:16].decode("ascii").rstrip(" /")
            size = int(header[48:58])
            if name == "data.tar.xz":
                return BytesIO(stream.read(size))
            stream.seek(size + size % 2, 1)
    raise ValueError(f"Missing data.tar.xz in {package}")


def inspect_elf(path, machine):
    data = path.read_bytes()
    if data[:7] != b"\x7fELF\x02\x01\x01" or struct.unpack_from("<H", data, 18)[0] != machine:
        raise ValueError(f"Unexpected ELF architecture: {path.name}")
    position = struct.unpack_from("<Q", data, 32)[0]
    size, count = struct.unpack_from("<HH", data, 54)
    headers = [
        struct.unpack_from("<IIQQQQQQ", data, position + index * size)
        for index in range(count)
    ]
    loads = [row for row in headers if row[0] == 1]
    if not loads or any(
        row[7] < PAGE_SIZE or (row[2] - row[3]) % PAGE_SIZE != 0 for row in loads
    ):
        raise ValueError(f"ELF load segment is incompatible with 16 KiB Android pages: {path.name}")

    _, _, dynamic, _, _, length, _, _ = next(row for row in headers if row[0] == 2)
    entries = list(struct.iter_unpack("<QQ", data[dynamic:dynamic + length]))
    tags = dict(entries)
    address, length = tags[5], tags[10]
    _, _, start, vaddr, _, _, _, _ = next(
        row for row in loads if row[3] <= address and address + length <= row[3] + row[5]
    )
    start += address - vaddr

    def string(offset):
        end = data.index(b"\0", start + offset, start + length)
        return data[start + offset:end].decode("ascii")

    soname = string(tags[14]) if 14 in tags else None
    if soname is not None and soname != path.name:
        raise ValueError(f"ELF SONAME {soname} disagrees with staged name {path.name}")
    return {string(value) for tag, value in entries if tag == 1}


def build_spawn(ndk, arch, source, output):
    system = platform.system()
    host = {"Windows": "windows-x86_64", "Linux": "linux-x86_64", "Darwin": "darwin-x86_64"}[system]
    clang = ndk / "toolchains/llvm/prebuilt" / host / "bin" / (
        "clang++.exe" if system == "Windows" else "clang++"
    )
    if not clang.is_file():
        raise ValueError(f"Specify the Android NDK directory containing clang++: {ndk}")
    subprocess.run([
        str(clang), f"--target={arch}-linux-android30", "-O2", "-fPIC", "-shared",
        "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384",
        "-Wl,-soname,libandroid-spawn.so", "-o", str(output), str(source / "posix_spawn.cpp"),
    ], check=True)


def stage(inputs, abi, destination, ndk):
    if destination.exists():
        raise FileExistsError(f"Choose a new JRE output directory: {destination}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=destination.parent) as temporary:
        output = Path(temporary) / "runtime"
        stage_runtime(inputs, abi, output, ndk)
        output.rename(destination)


def stage_runtime(inputs, abi, destination, ndk):
    packages, spawn = inputs
    arch, machine = ARCHIVES[abi]
    jre = destination / "jre"
    native = destination / "native"
    native.mkdir(parents=True)
    links = []
    native_names = set()
    for package, archive in packages.items():
        with tarfile.open(fileobj=deb_data(archive), mode="r|xz") as contents:
            for member in contents:
                name = member.name.removeprefix("./")
                if not name.startswith(PREFIX):
                    continue
                relative = name.removeprefix(PREFIX)
                path = PurePosixPath(relative)
                if path.is_absolute() or ".." in path.parts:
                    raise ValueError(f"Invalid package member: {member.name}")
                if package == "openjdk-17" and relative.startswith(RUNTIME):
                    relative = relative.removeprefix(RUNTIME)
                    path = PurePosixPath(relative)
                    if not path.parts or (
                        path.parts[0] not in ("conf", "legal", "lib") and path.name != "release"
                    ):
                        continue
                    target = jre.joinpath(*path.parts)
                    if relative == "lib/security/cacerts":
                        # The package's absolute link points to the separate Java trust store package.
                        continue
                    if member.issym() and path.parts[0] in ("conf", "legal"):
                        links.append((target, (target.parent / member.linkname).resolve()))
                    if member.isfile() and path.suffix == ".so":
                        target = native / path.name
                elif package in DEPENDENCIES and relative.startswith("lib/") and path.name in DEPENDENCIES[package]:
                    target = native / DEPENDENCIES[package][path.name]
                elif package == "ca-certificates-java" and relative == "etc/tls/certs/java/cacerts":
                    target = jre / "lib/security/cacerts"
                elif package == "termux-licenses" and relative.startswith("share/LICENSES/"):
                    target = jre / "legal/termux/LICENSES" / path.name
                elif (
                    package in DEPENDENCIES and relative.startswith(f"share/doc/{package}/")
                    and ("copyright" in path.name or "license" in path.name.lower())
                ):
                    target = jre / "legal/termux/doc" / package / path.name
                    if member.issym():
                        links.append((target, (target.parent / member.linkname).resolve()))
                else:
                    continue

                if not member.isfile():
                    continue
                with contents.extractfile(member) as source:
                    header = source.read(4)
                    # Helpers and other ELF executables belong to the full JDK launcher,
                    # while the Android app launches its own APK-installed JNI executable.
                    if header == b"\x7fELF" and target.parent != native:
                        continue
                    target.parent.mkdir(parents=True, exist_ok=True)
                    if target.is_file() and target.parent == native:
                        if target.read_bytes() != header + source.read():
                            raise ValueError(f"Duplicate native library differs: {member.name}")
                        continue
                    with target.open("wb") as out:
                        out.write(header)
                        shutil.copyfileobj(source, out)
                    if target.parent == native:
                        native_names.add(target.name)

    for target, source in links:
        if not source.is_relative_to(jre.resolve()):
            raise ValueError(f"Invalid runtime symlink: {target}")
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)

    build_spawn(ndk, arch, spawn, native / "libandroid-spawn.so")
    native_names.add("libandroid-spawn.so")
    for required in (
        native / "libjvm.so", native / "libjava.so", jre / "lib/modules", jre / "lib/jrt-fs.jar",
        jre / "lib/security/cacerts", jre / "legal/java.base/LICENSE",
    ):
        if not required.is_file():
            raise ValueError(f"Missing runtime file: {required}")
    for library in sorted(native_names):
        missing = inspect_elf(native / library, machine) - native_names - SYSTEM_LIBRARIES
        if missing:
            raise ValueError(f"{library} is missing runtime dependencies: {', '.join(sorted(missing))}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", choices=ARCHIVES, default="arm64-v8a")
    parser.add_argument("--cache-dir", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True, help="new directory for jre/ and native/")
    parser.add_argument("--ndk", type=Path, required=True, help="Android NDK with its host toolchain")
    args = parser.parse_args()
    stage(download(args.cache_dir, args.abi), args.abi, args.output, args.ndk)
    print(f"{args.abi} 16 KiB Android OpenJDK prepared at {args.output.resolve()}")
