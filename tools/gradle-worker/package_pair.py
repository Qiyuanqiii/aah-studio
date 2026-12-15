"""Assemble and stage one locally signed AAH debug pair. Never install, publish or export keys."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from zipfile import BadZipFile, ZipFile

from verify_pair import MACHINES, require, toolchain, verify


ROOT = Path(__file__).resolve().parents[2]


def instructions(report):
    worker, app = report["installOrder"]
    return {
        "pair.json": json.dumps(report, indent=2) + "\n",
        "SHA256SUMS": "".join(f"{item['sha256']}  {item['file']}\n" for item in report["installOrder"]),
        "INSTALL.txt": (
            f"AAH 本地调试包 · {report['abi']} · Android 11 或更高版本\n"
            f"1. 先安装 {worker['file']}\n2. 再安装 {app['file']}\n"
            "如提示签名冲突，请先备份工程并核实原安装包，切勿直接卸载。\n"
            "3. 在「AAH Gradle 构建」中导入可信的工程离线依赖 ZIP（另备）。\n"
            "4. 在 AAH 选择使用 Gradle 8.11.1 的工程，发起任务并在构建器中确认。\n"
            "离线包是否覆盖所需依赖，由该工程的实际构建结果确认。\n"
        ),
    }


def stage(app, worker, abi, output):
    require(not output.exists() and not output.is_symlink(), f"Choose a new output directory or ZIP: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    report = verify(app, worker, abi, "debug")
    report["installOrder"][0]["file"] = f"01-AAH-Gradle-Worker-{abi}-debug.apk"
    report["installOrder"][1]["file"] = f"02-AAH-Studio-{abi}-debug.apk"
    items = list(zip((worker, app), report["installOrder"], strict=True))
    with TemporaryDirectory(dir=output.parent) as tmp:
        pair = Path(tmp) / "pair"
        if output.suffix.lower() == ".zip":
            # APKs are compressed already. Avoid staging another copy of both packages on disk.
            with ZipFile(pair, "x") as archive:
                for source, item in items:
                    archive.write(source, item["file"])
                for name, content in instructions(report).items():
                    archive.writestr(name, content.encode("utf-8"))
            with ZipFile(pair) as archive:
                for _, item in items:
                    with archive.open(item["file"]) as stream:
                        require(hashlib.file_digest(stream, "sha256").hexdigest() == item["sha256"],
                                "APK changed during packaging")
        else:
            pair.mkdir()
            for source, item in items:
                dest = pair / item["file"]
                shutil.copyfile(source, dest)
                with dest.open("rb") as stream:
                    require(hashlib.file_digest(stream, "sha256").hexdigest() == item["sha256"],
                            "APK changed during packaging")
            for name, content in instructions(report).items():
                (pair / name).write_text(content, encoding="utf-8")
        require(not output.exists() and not output.is_symlink(), f"Output appeared during packaging: {output}")
        pair.rename(output)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", choices=MACHINES, required=True)
    parser.add_argument("--output", type=Path, required=True, help="New directory or .zip file for the verified pair")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--toolchain", type=Path, help="Preflight the worker toolchain and assemble both APKs")
    mode.add_argument("--existing", action="store_true", help="Only verify and stage this checkout's debug APKs")
    parser.add_argument("--gradle", type=Path, help="Use a locally installed Gradle instead of the wrapper")
    args = parser.parse_args()
    if args.gradle and args.existing:
        parser.error("--gradle requires --toolchain")
    try:
        require(not args.output.exists(), f"Choose a new output directory: {args.output}")
        if args.toolchain:
            toolchain(args.toolchain, args.abi)
            gradle = args.gradle or ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
            subprocess.run([str(gradle.resolve()), "--offline", "--no-daemon", f"-PlabAbi={args.abi}",
                            f"-PgradleWorkerToolchain={args.toolchain.resolve()}",
                            ":app:assembleDebug", ":gradle-worker:assembleDebug"], cwd=ROOT, check=True)
        result = stage(ROOT / "app/build/outputs/apk/debug/app-debug.apk",
                       ROOT / "gradle-worker/build/outputs/apk/debug/gradle-worker-debug.apk",
                       args.abi, args.output)
    except (OSError, ValueError, BadZipFile, RuntimeError, subprocess.CalledProcessError) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
