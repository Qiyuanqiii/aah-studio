"""Regression for the optional benchmark: no promisor object retrieval.

All repositories/remotes below are synthetic, disposable and local (file://).
The test needs no Kotlin, Android SDK, network or real AAH checkout.
"""
import hashlib
import os
import shlex
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import run_aah_excerpt_assembly as runner


def local_git(directory, *args, offline=False, lazy=True, check=True):
    # Test fixture only: file:// is allowed explicitly, all other protocols denied.
    env = runner.isolated_git_environment()
    env["GIT_ALLOW_PROTOCOL"] = "" if offline else "file"
    env["GIT_NO_LAZY_FETCH"] = "0" if lazy else "1"
    return subprocess.run(runner.isolated_git_command(directory, *args), cwd=directory, env=env, check=check,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, encoding="utf-8")


class OfflineGitTest(unittest.TestCase):
    def test_complete_clone_and_missing_revision(self):
        with tempfile.TemporaryDirectory(prefix="aah-complete-") as tmp:
            base = Path(tmp)
            remote, commit, _ = self.fixture(base)
            full = base / "full"
            local_git(base, "clone", "--template=", "--no-checkout", remote.as_uri(), str(full))
            with patch.object(runner, "ROOT", full):
                self.assertEqual(commit, runner.rev("HEAD"))
                self.assertEqual("synthetic Kotlin source\n", runner.source(commit, "Probe.kt"))
                nested = full / "not-the-root"
                nested.mkdir()
                with patch.object(runner, "ROOT", nested):
                    with self.assertRaisesRegex(runner.OfflineGitError, "no enclosing repository"):
                        runner.rev("HEAD")
                with self.assertRaisesRegex(runner.OfflineGitError, "Prepare the complete local"):
                    runner.rev("refs/heads/nonexistent")

    def test_partial_clone_fails_without_retrieving_blob(self):
        with tempfile.TemporaryDirectory(prefix="aah-promisor-") as tmp:
            base = Path(tmp)
            remote, commit, blob = self.fixture(base)

            def partial(name):
                destination = base / name
                local_git(base, "clone", "--template=", "--no-checkout", "--filter=blob:none", remote.as_uri(), str(destination))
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

    def test_repository_selectors_config_and_hooks_cannot_escape_fixture(self):
        with tempfile.TemporaryDirectory(prefix="aah-git-scope-") as tmp:
            base = Path(tmp)
            a_root = base / "unrelated"
            b_root = base / "intended"
            a_root.mkdir()
            b_root.mkdir()
            a, a_commit, _ = self.fixture(a_root, "unrelated A\n")
            marker = base / "unexpected-helper"
            hooks = base / "synthetic-hooks"
            hooks.mkdir()
            sentinel = hooks / "pre-commit"
            sentinel.write_text("#!/bin/sh\nprintf invoked > " + shlex.quote(str(marker)) + "\n",
                                encoding="utf-8")
            sentinel.chmod(0o700)
            poison = base / "inherited-config"
            for key, value in (
                ("core.hooksPath", str(hooks)), ("commit.gpgSign", "true"),
                ("gpg.program", str(sentinel)), ("alias.synthetic-helper", "!" + str(sentinel)),
            ):
                local_git(base, "config", "--file", str(poison), key, value)
            self.assertEqual("!" + str(sentinel),
                             local_git(base, "config", "--file", str(poison),
                                       "--get", "alias.synthetic-helper").stdout.strip())
            local_git(a, "config", "core.hooksPath", str(hooks))
            a_status = local_git(a, "status", "--porcelain=v1").stdout
            a_config = (a / ".git/config").read_bytes()
            a_snapshot = self.snapshot(a)
            gitdir = a / ".git"
            inherited = {
                "GIT_DIR": str(gitdir), "GIT_WORK_TREE": str(a), "GIT_COMMON_DIR": str(gitdir),
                "GIT_INDEX_FILE": str(gitdir / "index"), "GIT_OBJECT_DIRECTORY": str(gitdir / "objects"),
                "GIT_ALTERNATE_OBJECT_DIRECTORIES": str(gitdir / "objects"), "GIT_NAMESPACE": "unrelated",
                "GIT_CONFIG": str(gitdir / "config"), "GIT_CONFIG_GLOBAL": str(poison),
                "GIT_CONFIG_SYSTEM": str(poison), "GIT_CONFIG_NOSYSTEM": "0",
                "GIT_CONFIG_COUNT": "2", "GIT_CONFIG_KEY_0": "core.hooksPath", "GIT_CONFIG_VALUE_0": str(hooks),
                "GIT_CONFIG_KEY_1": "commit.gpgSign", "GIT_CONFIG_VALUE_1": "true",
                "GIT_CONFIG_PARAMETERS": "'core.hooksPath=" + str(hooks) + "'",
                "GIT_TEMPLATE_DIR": str(hooks), "GIT_CEILING_DIRECTORIES": str(base),
                "GIT_AUTHOR_NAME": "Unrelated", "GIT_AUTHOR_EMAIL": "unrelated@example.invalid",
                "GIT_COMMITTER_NAME": "Unrelated", "GIT_COMMITTER_EMAIL": "unrelated@example.invalid",
                "GIT_NO_LAZY_FETCH": "0", "GIT_ALLOW_PROTOCOL": "file",
            }
            with patch.dict(os.environ, inherited):
                # Deliberately configure a local hook, monitor and signing program in B
                # as well. Fixture construction must still only affect B and call none.
                b, b_commit, _ = self.fixture(b_root, "synthetic B\n", sentinel)
                with patch.object(runner, "ROOT", b):
                    self.assertEqual(b_commit, runner.rev("HEAD"))
                    self.assertNotEqual(a_commit, b_commit)
                    self.assertEqual("synthetic B\n", runner.source(b_commit, "Probe.kt"))
                    with self.assertRaises(runner.OfflineGitError):
                        runner.source(a_commit, "Probe.kt")
                self.assertEqual("Fixture|fixture@example.invalid|Fixture|fixture@example.invalid",
                                 local_git(b, "show", "-s", "--format=%an|%ae|%cn|%ce", b_commit).stdout.strip())
                # An explicit write to the fixture's local config must not update A.
                local_git(b, "config", "synthetic.scope", "B")
                self.assertEqual("B", local_git(b, "config", "synthetic.scope").stdout.strip())
                self.assertNotEqual(0, local_git(b, "config", "--get", "alias.synthetic-helper",
                                                 check=False).returncode)

            self.assertFalse(marker.exists(), "A hook, monitor or signing helper was unexpectedly executed")
            self.assertEqual(a_status, local_git(a, "status", "--porcelain=v1").stdout)
            self.assertEqual(a_config, (a / ".git/config").read_bytes())
            self.assertEqual(a_snapshot, self.snapshot(a), "Unexpected content or object/index/config changes in A")
            self.assertEqual(a_commit, local_git(a, "rev-parse", "HEAD").stdout.strip())

    @staticmethod
    def snapshot(repo):
        return {str(path.relative_to(repo)): hashlib.sha256(path.read_bytes()).hexdigest()
                for path in repo.rglob("*") if path.is_file()}

    def assert_missing(self, repo, blob):
        result = local_git(repo, "cat-file", "-e", blob, offline=True, lazy=False, check=False)
        self.assertNotEqual(0, result.returncode, "Fixture blob is already present or unexpectedly fetched")

    def fixture(self, base, content="synthetic Kotlin source\n", sentinel=None):
        remote = base / "remote"
        remote.mkdir()
        local_git(remote, "init", "-q", "--template=")
        local_git(remote, "config", "uploadpack.allowFilter", "true")
        local_git(remote, "config", "uploadpack.allowAnySHA1InWant", "true")
        if sentinel is not None:
            local_git(remote, "config", "core.hooksPath", str(sentinel.parent))
            local_git(remote, "config", "core.fsmonitor", str(sentinel))
            local_git(remote, "config", "commit.gpgSign", "true")
            local_git(remote, "config", "gpg.program", str(sentinel))
        path = remote / runner.SRC / "Probe.kt"
        path.parent.mkdir(parents=True)
        path.write_text(content, encoding="utf-8")
        local_git(remote, "add", str(path.relative_to(remote)))
        local_git(remote, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                  "commit", "-qm", "synthetic fixture")
        commit = local_git(remote, "rev-parse", "HEAD").stdout.strip()
        blob = local_git(remote, "rev-parse", f"{commit}:{runner.SRC}Probe.kt").stdout.strip()
        return remote, commit, blob


if __name__ == "__main__":
    unittest.main()
