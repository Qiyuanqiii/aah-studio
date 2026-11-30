"""Export the dependency cache of a dedicated public Gradle 8.11.1 build."""

import argparse
import os
from pathlib import Path
import stat
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile


def filesystem_path(path):
    # Gradle can create dependency paths exceeding the Win32 MAX_PATH limit.
    name = str(path)
    if os.name != "nt" or name.startswith("\\\\?\\"):
        return path
    if name.startswith("\\\\"):
        return Path("\\\\?\\UNC\\" + name[2:])
    return Path("\\\\?\\" + name)


def package(gradle_home, output):
    gradle_home = gradle_home.resolve()
    output = output.resolve()
    if gradle_home == (Path.home() / ".gradle").resolve():
        raise ValueError("Warm a dedicated Gradle user home with the public project before exporting")
    if output.is_relative_to(gradle_home):
        raise ValueError("Write the dependency bundle outside the Gradle user home")
    cache = filesystem_path(gradle_home / "caches/modules-2")
    inputs = (cache / "files-2.1", cache / "metadata-2.107")
    if not all(path.is_dir() and not path.is_symlink() for path in inputs):
        raise ValueError("The Gradle 8.11.1 dependency cache is missing artifacts or metadata")

    output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output.parent) as directory:
        staged = Path(directory) / output.name
        with ZipFile(staged, "w", compression=ZIP_DEFLATED, compresslevel=1) as archive:
            for root in inputs:
                files = sorted(root.rglob("*"))
                for file in files:
                    if file.resolve() != file:
                        raise ValueError(f"Dependency cache contains a link: {file}")
                    if stat.S_ISREG(file.stat().st_mode):
                        archive.write(file, file.relative_to(cache.parent).as_posix())
        staged.replace(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle-user-home", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    package(args.gradle_user_home, args.output)
