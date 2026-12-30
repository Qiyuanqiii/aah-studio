"""Regression for the optional benchmark: no promisor object retrieval.

All repositories/remotes below are synthetic, disposable and local (file://).
The test needs no Kotlin, Android SDK, network or real AAH checkout.
"""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import run_aah_excerpt_assembly as runner


def local_git(directory, *args, offline=False, lazy=True, check=True):
    # Test fixture only: file:// is allowed explicitly, all other protocols denied.
    env = os.environ.copy()
    env["GIT_ALLOW_PROTOCOL"] = "" if offline else "file"
    env["GIT_NO_LAZY_FETCH"] = "0" if lazy else "1"
    return subprocess.run(["git", *args], cwd=directory, env=env, check=check,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, encoding="utf-8")


class OfflineGitTest(unittest.TestCase):
    def test_complete_clone_and_missing_revision(self):
        with tempfile.TemporaryDirectory(prefix="aah-complete-") as tmp:
            base = Path(tmp)
            remote, commit, _ = self.fixture(base)
            full = base / "full"
            local_git(base, "clone", "--no-checkout", remote.as_uri(), str(full))
            with patch.object(runner, "ROOT", full):
                self.assertEqual(commit, runner.rev("HEAD"))
                self.assertEqual("synthetic Kotlin source\n", runner.source(commit, "Probe.kt"))
                with self.assertRaisesRegex(runner.OfflineGitError, "Prepare the complete local"):
                    runner.rev("refs/heads/nonexistent")

    def test_partial_clone_fails_without_retrieving_blob(self):
        with tempfile.TemporaryDirectory(prefix="aah-promisor-") as tmp:
            base = Path(tmp)
            remote, commit, blob = self.fixture(base)

            def partial(name):
                destination = base / name
                local_git(base, "clone", "--no-checkout", "--filter=blob:none", remote.as_uri(), str(destination))
                self.assertEqual("true", local_git(destination, "config", "remote.origin.promisor").stdout.strip())
                self.assert_missing(destination, blob)
                return destination

            repo = partial("offline")
            with patch.object(runner, "ROOT", repo), patch.dict(os.environ, {
                "GIT_NO_LAZY_FETCH": "0", "GIT_ALLOW_PROTOCOL": "file",
            }):
                self.assertEqual(commit, runner.rev("HEAD"))
                # The local commit/tree resolves, so this is specifically a missing blob.
                self.assertEqual(blob, runner.git("rev-parse", f"{commit}:{runner.SRC}Probe.kt").strip())
                with self.assertRaisesRegex(runner.OfflineGitError, "Prepare the complete local"):
                    runner.source(commit, "Probe.kt")
                self.assert_missing(repo, blob)

            # Even if an older Git ignores GIT_NO_LAZY_FETCH, the protocol guard
            # alone must reject retrieval. Simulate the absence of the lazy guard.
            fallback = local_git(repo, "show", f"{commit}:{runner.SRC}Probe.kt",
                                 offline=True, lazy=True, check=False)
            self.assertNotEqual(0, fallback.returncode)
            self.assert_missing(repo, blob)

            # Prove the fixture really can lazy-fetch: a separate positive control
            # using only the temporary local file:// remote is allowed to retrieve it.
            control = partial("control")
            self.assertEqual("synthetic Kotlin source\n",
                             local_git(control, "show", f"{commit}:{runner.SRC}Probe.kt").stdout)
            local_git(control, "cat-file", "-e", blob, offline=True, lazy=False)

    def assert_missing(self, repo, blob):
        result = local_git(repo, "cat-file", "-e", blob, offline=True, lazy=False, check=False)
        self.assertNotEqual(0, result.returncode, "Fixture blob is already present or unexpectedly fetched")

    def fixture(self, base):
        remote = base / "remote"
        remote.mkdir()
        local_git(remote, "init", "-q")
        local_git(remote, "config", "uploadpack.allowFilter", "true")
        local_git(remote, "config", "uploadpack.allowAnySHA1InWant", "true")
        path = remote / runner.SRC / "Probe.kt"
        path.parent.mkdir(parents=True)
        path.write_text("synthetic Kotlin source\n", encoding="utf-8")
        local_git(remote, "add", str(path.relative_to(remote)))
        local_git(remote, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                  "commit", "-qm", "synthetic fixture")
        commit = local_git(remote, "rev-parse", "HEAD").stdout.strip()
        blob = local_git(remote, "rev-parse", f"{commit}:{runner.SRC}Probe.kt").stdout.strip()
        return remote, commit, blob


if __name__ == "__main__":
    unittest.main()
