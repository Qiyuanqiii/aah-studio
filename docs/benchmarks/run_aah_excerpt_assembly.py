#!/usr/bin/env python3
"""Offline host assembly comparison at two local git commits; no Android SDK or network."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import statistics
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
PROBE = Path(__file__).resolve().parent
SRC = "engine-lab/src/main/java/dev/aah/lab/"
BASELINE = "c7c9fed1ed946b6e70d1aa8c022d790ba28edd43"
PRODUCTION = ("AgentEngine.kt", "AgentEngineKind.kt", "AahResponses.kt",
              "AahFlashCheckpoints.kt", "AahRequestHistory.kt", "ModelRequestSize.kt", "ChatGptResponses.kt")


def run(args, **kwargs):
    return subprocess.run([str(arg) for arg in args], cwd=ROOT, check=True, **kwargs)


class OfflineGitError(RuntimeError):
    pass


def isolated_git_environment():
    # A caller may be in a hook, a different worktree, or using an alternate
    # index/object database. Do not inherit any Git selectors, config injection,
    # transport permissions, signing identities, executable overrides or hooks.
    env = {key: value for key, value in os.environ.items() if not key.upper().startswith("GIT_")}
    env.update(
        GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_SYSTEM=os.devnull, GIT_CONFIG_GLOBAL=os.devnull,
        GIT_ATTR_NOSYSTEM="1", GIT_OPTIONAL_LOCKS="0", GIT_TERMINAL_PROMPT="0",
        GIT_NO_LAZY_FETCH="1", GIT_ALLOW_PROTOCOL="",
    )
    return env


def isolated_git_command(directory, *args):
    # Even repository-local settings must not launch hooks, a filesystem
    # monitor, credential helpers or signing. The tests reuse these restrictions.
    return ["git", "-C", str(directory),
            "-c", f"core.hooksPath={os.devnull}", "-c", "core.fsmonitor=false",
            "-c", f"core.attributesFile={os.devnull}", "-c", "credential.helper=",
            "-c", "commit.gpgSign=false", "-c", "tag.gpgSign=false", *args]


def git(*args):
    # Do not discover an enclosing repository if the expected checkout is absent.
    if not (ROOT / ".git").exists():
        raise OfflineGitError("Expected the repository's checkout at the runner root; no enclosing repository will be read.")
    # Partial/promisor clones can otherwise auto-fetch even on a read-only show.
    # Deny all protocols as a fallback for Git versions without the lazy guard.
    result = subprocess.run(isolated_git_command(ROOT, *args), cwd=ROOT, env=isolated_git_environment(),
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, encoding="utf-8")
    if result.returncode:
        operation = " ".join(args)
        raise OfflineGitError(
            f"Offline Git read failed ({operation}). Prepare the complete local commits, trees and blobs "
            "outside this runner, then retry; the runner never fetches Git objects.\n" + result.stderr.strip())
    return result.stdout


def rev(ref):
    return git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}").strip()


def source(sha, path):
    return git("show", f"{sha}:{SRC}{path}")


def extract(text, start, block=False, next_line=False):
    # Fixed declaration shapes from both compared revisions. Fail closed if a future
    # source layout no longer matches; never silently use handwritten replacement types.
    pattern = "^" + re.escape(start) + (r"[^\n]*\n[\s\S]*?^\}" if block else
                                     r"[^\n]*\n[ \t]+[^\n]+" if next_line else r"[^\n]*")
    matches = re.findall(pattern, text, re.MULTILINE)
    if len(matches) != 1:
        raise ValueError(f"Expected exactly one declaration of {start}")
    return matches[0]


def materialize(sha, directory):
    directory.mkdir()
    files = []
    for name in PRODUCTION:
        path = directory / name
        path.write_text(source(sha, name), encoding="utf-8")
        files.append(path)

    # Older revisions kept memoryExcerpt in StudioConversationMemory.kt. Extract
    # that exact standalone function, not the surrounding Android-dependent code.
    names = git("ls-tree", "--name-only", sha, SRC + "StudioMemoryExcerpt.kt")
    excerpt = directory / "StudioMemoryExcerpt.kt"
    if names.strip():
        excerpt.write_text(source(sha, "StudioMemoryExcerpt.kt"), encoding="utf-8")
    else:
        excerpt.write_text("package dev.aah.lab\n\n" +
                           extract(source(sha, "StudioConversationMemory.kt"), "internal fun memoryExcerpt(", block=True) + "\n",
                           encoding="utf-8")
    files.append(excerpt)

    declarations = [
        ("EngineSession.kt", "data class RunResult(", False, False),
        ("StudioWorkflowTools.kt", "internal val studioOrchestrationTools =", False, False),
        ("StudioAgentInteraction.kt", "internal const val STUDIO_ASK_USER_QUESTION =", False, False),
        ("StudioAgentInteraction.kt", "internal const val STUDIO_REQUEST_PLAN_REVIEW =", False, False),
        ("ChatGptSignIn.kt", "internal class PlanFailure(", False, False),
        ("EngineSession.kt", "enum class TaskMode(", True, False),
        ("ChatGptOAuth.kt", "internal fun JsonObject.planText(", False, True),
        ("CodexProvider.kt", "internal enum class ResponsesStreamIssue(", True, False),
        ("CodexProvider.kt", "internal class ResponsesStreamException(", False, False),
    ]
    types = directory / "StandaloneTypes.kt"
    types.write_text("package dev.aah.lab\nimport java.io.IOException\nimport kotlinx.serialization.json.*\n\n" +
                     "\n\n".join(extract(source(sha, name), start, block, next_line)
                                 for name, start, block, next_line in declarations) + "\n", encoding="utf-8")
    files.append(types)
    return files


def summarize(outputs, expected_pairs):
    records = {}
    fixtures = {}
    orders = {}
    for index, path in enumerate(outputs):
        seen_fixtures = set()
        for line in path.read_text(encoding="utf-8").splitlines():
            fields = line.split("\t")
            if fields[0] == "FIXTURE":
                name, *data = fields[1:]
                if name in seen_fixtures or len(data) != 3:
                    raise ValueError(f"Invalid fixture record for {name}")
                seen_fixtures.add(name)
                if name in fixtures and fixtures[name] != data:
                    raise ValueError(f"Fixture/output digest mismatch for {name}")
                fixtures[name] = data
            elif fields[0] == "ENTRY":
                _, name, pair, order, *values = fields
                key = (index, name, int(pair))
                if key in orders:
                    raise ValueError(f"Duplicate sample {key}")
                orders[key] = order
                records.setdefault(name, []).append(tuple(map(int, values)))
        if seen_fixtures != {"under-cap", "over-cap", "over-cap-mixed"}:
            raise ValueError("Incomplete fixture records")
    names = ("under-cap", "over-cap", "over-cap-mixed")
    if set(records) != set(names) or set(fixtures) != set(names):
        raise ValueError("Incomplete workload set")
    for name in names:
        rows = records[name]
        if len(rows) != 2 * expected_pairs:
            raise ValueError("Incomplete paired measurements")
        for pair in range(expected_pairs):
            expected = ("AB", "BA") if pair % 2 == 0 else ("BA", "AB")
            if (orders[(0, name, pair)], orders[(1, name, pair)]) != expected:
                raise ValueError("Process order was not alternated and reversed")
        old_ns, new_ns, old_bytes, new_bytes = map(statistics.median, zip(*rows))
        faster = sum(new < old for old, new, *_ in rows)
        print(f"{name}: {old_ns / 1e6:.3f} -> {new_ns / 1e6:.3f} ms/op; "
              f"{old_bytes:,.0f} -> {new_bytes:,.0f} B/op; faster {faster}/{len(rows)}")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--before", default=BASELINE)
    p.add_argument("--after", default="HEAD")
    p.add_argument("--kotlin-home", required=True, type=Path, help="Kotlin 2.3.21 distribution (kotlinc directory)")
    p.add_argument("--json", required=True, type=Path, help="Local kotlinx-serialization-json-jvm 1.10.0 JAR")
    p.add_argument("--core", required=True, type=Path, help="Local kotlinx-serialization-core-jvm 1.10.0 JAR")
    p.add_argument("--out", required=True, type=Path, help="New directory for raw samples and revision IDs")
    p.add_argument("--smoke", action="store_true", help="One warm-up and one timed pair in each JVM")
    a = p.parse_args()
    before, after = rev(a.before), rev(a.after)
    home = a.kotlin_home.resolve()
    compiler = home / "bin/kotlinc"
    stdlib, coroutines = (home / "lib" / name for name in
                          ("kotlin-stdlib.jar", "kotlinx-coroutines-core-jvm.jar"))
    json_jar, core_jar = a.json.resolve(), a.core.resolve()
    for path in (compiler, stdlib, coroutines, json_jar, core_jar):
        if not path.is_file():
            p.error(f"Missing local dependency: {path}")
    compiler_version = run([compiler, "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                           text=True).stdout.strip()
    if "kotlinc-jvm 2.3.21 " not in compiler_version:
        p.error(f"Expected Kotlin 2.3.21, got {compiler_version}")
    out = a.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    jvm_version = run(["java", "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                      text=True).stdout.strip()
    with (out / "revisions.txt").open("w", encoding="utf-8") as meta:
        meta.write(f"before={before}\nafter={after}\n{compiler_version}\n{jvm_version}\n")
        for dep in (stdlib, coroutines, json_jar, core_jar):
            meta.write(f"{dep.name} sha256={hashlib.sha256(dep.read_bytes()).hexdigest()}\n")
    deps = os.pathsep.join(map(str, (json_jar, core_jar, coroutines)))
    with tempfile.TemporaryDirectory(prefix="aah-assembly-") as tmp:
        tmp = Path(tmp)
        jars = []
        for sha, label in ((before, "before"), (after, "after")):
            jar = tmp / f"{label}.jar"
            run([compiler, *materialize(sha, tmp / label), "-cp", deps, "-d", jar])
            jars.append(jar)
        entry = tmp / "entry.jar"
        run([compiler, PROBE / "AahExcerptAssemblyEntry.kt", "-cp", str(jars[1]) + os.pathsep + deps,
             f"-Xfriend-paths={jars[1]}", "-d", entry])
        runner = tmp / "probe.jar"
        run([compiler, PROBE / "AahExcerptAssemblyProbe.kt", "-d", runner])
        outputs = []
        for index, reverse in enumerate(("false", "true")):
            raw = out / f"pairs-{index + 1}.tsv"
            with raw.open("w", encoding="utf-8") as handle:
                run(["java", "-XX:ActiveProcessorCount=2", "-Xms256m", "-Xmx256m", "-XX:+UseSerialGC",
                     "-cp", str(runner) + os.pathsep + str(stdlib), "AahExcerptAssemblyProbeKt",
                     *jars, entry, json_jar, core_jar, coroutines, stdlib, reverse,
                     str(a.smoke).lower()], stdout=handle)
            outputs.append(raw)
    summarize(outputs, 1 if a.smoke else 15)
    print(f"Raw samples: {out}")


if __name__ == "__main__":
    try:
        main()
    except OfflineGitError as error:
        raise SystemExit(str(error)) from None
