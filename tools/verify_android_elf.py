#!/usr/bin/env python3
"""Statically check Android ELF files in an APK and its bundled toolchains."""

import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import shutil
import struct
import sys
import tempfile
import zipfile


PAGE_SIZE = 16 * 1024
PT_LOAD = 1
PT_GNU_RELRO = 0x6474E552
PF_W = 2
ELF_MAGIC = b"\x7fELF"
BUNDLES = {
    "assets/kotlin-host/runtime.zip": ("Kotlin runtime", ()),
    # The SDK also ships desktop reference executables. The worker loads JDK and AAPT2 libraries on Android.
    "assets/gradle-worker/toolchain.zip": ("Gradle worker runtime", ("jre/", "aapt2/")),
}
SO_NAME = re.compile(r"\.so(?:\.\d+)*$")


@dataclass
class Segment:
    index: int
    kind: int
    flags: int
    offset: int
    address: int
    file_size: int
    memory_size: int
    alignment: int

    @property
    def end(self):
        return self.address + self.memory_size


def read_segments(stream, file_size):
    identification = stream.read(16)
    if len(identification) != 16 or identification[:4] != ELF_MAGIC:
        raise ValueError("invalid ELF identification")
    elf_class, byte_order, version = identification[4:7]
    if elf_class not in (1, 2) or byte_order not in (1, 2) or version != 1:
        raise ValueError("invalid ELF class, byte order, or version")

    endian = "<" if byte_order == 1 else ">"
    if elf_class == 2:
        header = struct.Struct(endian + "HHIQQQIHHHHHH")
        phdr = struct.Struct(endian + "IIQQQQQQ")
    else:
        header = struct.Struct(endian + "HHIIIIIHHHHHH")
        phdr = struct.Struct(endian + "IIIIIIII")

    elf_header = stream.read(header.size)
    if len(elf_header) != header.size:
        raise ValueError("truncated ELF header")
    elf_type, _, _, _, table_offset, _, _, header_size, entry_size, count, *_ = header.unpack(elf_header)
    if elf_type not in (2, 3):
        raise ValueError("ELF is neither an executable nor a shared object")
    if (
        header_size < 16 + header.size or table_offset < header_size
        or entry_size != phdr.size or not 0 < count < 0xFFFF
        or table_offset + count * entry_size > file_size
    ):
        raise ValueError("invalid or unsupported program header table")

    stream.seek(table_offset)
    segments = []
    for index in range(count):
        entry = stream.read(entry_size)
        if len(entry) != entry_size:
            raise ValueError("truncated program header table")
        if elf_class == 2:
            kind, flags, offset, address, _, files, memory, alignment = phdr.unpack(entry)
        else:
            kind, offset, address, _, files, memory, flags, alignment = phdr.unpack(entry)
        if kind in (PT_LOAD, PT_GNU_RELRO):
            segments.append(Segment(index, kind, flags, offset, address, files, memory, alignment))
    return segments


def check_segments(segments, file_size):
    loads = [segment for segment in segments if segment.kind == PT_LOAD]
    if not loads:
        return [], ["no PT_LOAD program headers"]

    minimum_alignment = min(segment.alignment for segment in loads)
    loads_out_of_bounds = []
    loads_not_aligned = []
    loads_not_congruent = []
    for segment in loads:
        align = segment.alignment
        if segment.file_size > segment.memory_size or segment.offset + segment.file_size > file_size:
            loads_out_of_bounds.append(str(segment.index))
        if align < PAGE_SIZE or align & (align - 1):
            loads_not_aligned.append(str(segment.index))
        if (segment.address - segment.offset) % max(PAGE_SIZE, align):
            loads_not_congruent.append(str(segment.index))

    notes = [f"LOAD minimum p_align={minimum_alignment:#x}"]
    errors = []
    if loads_out_of_bounds:
        errors.append("invalid file/memory sizes in LOAD headers " + ", ".join(loads_out_of_bounds))
    if loads_not_aligned:
        errors.append("LOAD p_align below 16 KiB or not a power of two in headers " + ", ".join(loads_not_aligned))
    if loads_not_congruent:
        errors.append("LOAD p_offset/p_vaddr are not congruent in headers " + ", ".join(loads_not_congruent))

    relros = [segment for segment in segments if segment.kind == PT_GNU_RELRO and segment.memory_size > 0]
    if not relros:
        notes.append("no GNU_RELRO range")
    for relro in relros:
        end = relro.end
        if end % PAGE_SIZE == 0:
            notes.append(f"GNU_RELRO end {end:#x} aligned")
            continue

        # Bionic rounds the end up. A full RELRO LOAD or linker padding is safe
        # if none of the actual writable LOAD ranges occupy that rounded tail.
        page_end = (end + PAGE_SIZE - 1) & -PAGE_SIZE
        overlaps = [
            str(load.index) for load in loads
            if load.flags & PF_W and max(end, load.address) < min(page_end, load.end)
        ]
        if overlaps:
            errors.append(
                f"GNU_RELRO end {end:#x} rounds to {page_end:#x} over writable LOAD headers "
                + ", ".join(overlaps)
            )
        else:
            notes.append(f"GNU_RELRO end {end:#x}, no writable LOAD bytes before {page_end:#x}")
    return notes, errors


def show_results(archive, prefix="", paths=()):
    checked = failed = 0
    for entry in sorted(archive.infolist(), key=lambda item: item.filename):
        if entry.is_dir() or (not prefix and entry.filename in BUNDLES):
            continue
        if paths and not entry.filename.startswith(paths):
            continue
        with archive.open(entry) as stream:
            magic = stream.read(4)
            if magic != ELF_MAGIC and not SO_NAME.search(entry.filename):
                continue
            checked += 1
            try:
                stream.seek(0)
                segments = read_segments(stream, entry.file_size)
                notes, errors = check_segments(segments, entry.file_size)
            except ValueError as error:
                notes, errors = [], [str(error)]
        failed += bool(errors)
        status = "FAIL" if errors else "PASS"
        print(f"{status} {prefix}{entry.filename}  ({'; '.join(notes + errors)})")
    return checked, failed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path, help="path to the APK to check")
    args = parser.parse_args()
    try:
        with zipfile.ZipFile(args.apk) as apk:
            apk_checked, apk_failed = show_results(apk)
            runtimes = []
            for path, (label, paths) in BUNDLES.items():
                if path not in apk.namelist():
                    continue
                with tempfile.SpooledTemporaryFile(max_size=8 * 1024 * 1024) as nested:
                    with apk.open(path) as source:
                        shutil.copyfileobj(source, nested)
                    with zipfile.ZipFile(nested) as runtime:
                        runtimes.append((label, *show_results(runtime, path + "!/", paths)))
    except (OSError, zipfile.BadZipFile, RuntimeError, NotImplementedError) as error:
        print(f"Unable to inspect {args.apk}: {error}", file=sys.stderr)
        return 2

    print(f"\nAPK ELF files  {apk_checked - apk_failed}/{apk_checked} pass")
    for label, checked, failed in runtimes:
        print(f"{label} ELF files  {checked - failed}/{checked} pass")
    print("Static ELF headers only. Check APK ZIP entry alignment with zipalign and test on a 16 KiB device.")
    if not apk_checked + sum(checked for _, checked, _ in runtimes):
        print("No ELF files found", file=sys.stderr)
        return 2
    return 1 if apk_failed or any(failed for _, _, failed in runtimes) else 0


if __name__ == "__main__":
    sys.exit(main())
