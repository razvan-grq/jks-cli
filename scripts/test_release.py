#!/usr/bin/env python3
"""Runs scripts/release.py on a small copy of the repository, with a local folder as GitHub."""

import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
import release  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
COPIED = ("gradle.properties", "scripts/install.sh", "scripts/install.ps1", "scripts/release.py")
ROADMAP = "| Version | What it added | Status |\n|---|---|---|\n| 0.7 | Old | Released |\n| 0.8 | New | Next |\n"
ENV = {
    **{name: value for name, value in os.environ.items() if not name.startswith("GIT_")},
    "GIT_CONFIG_GLOBAL": os.devnull,
    "GIT_CONFIG_NOSYSTEM": "1",
    **{f"GIT_{who}_{what}": value for who in ("AUTHOR", "COMMITTER") for what, value in (("NAME", "Test"), ("EMAIL", "test@example.com"))},
}


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        folder = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, folder)
        self.remote, self.repo = folder / "github.git", folder / "repo"
        for name in COPIED:
            (self.repo / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / name, self.repo / name)
        for name, text in release.PLACES.items():
            self.change(name, text.format(release.find_version(self.repo, name)), text.format("0.7.2"))
        (self.repo / "ROADMAP.md").write_text(ROADMAP)
        (self.repo / ".github/scripts").mkdir(parents=True)
        (self.repo / ".github/scripts/spec-traceability.py").write_text("")
        self.write_gradle("exit 0")
        subprocess.run(("git", "init", "--quiet", "--bare", str(self.remote)), check=True, env=ENV)
        self.git("init", "--quiet", "--initial-branch=main")
        self.git("remote", "add", "origin", str(self.remote))
        self.commit_and_push()
        self.git("tag", "v0.7.2")
        self.git("push", "--quiet", "origin", "v0.7.2")

    def change(self, name, old, new):
        file = self.repo / name
        text = file.read_text()
        self.assertIn(old, text)
        file.write_text(text.replace(old, new))

    def write_gradle(self, body):
        gradle = self.repo / "gradlew"
        gradle.write_text(f"#!/bin/sh\n{body}\n")
        gradle.chmod(0o755)

    def git(self, *args):
        return subprocess.run(("git", *args), cwd=self.repo, env=ENV, check=True, capture_output=True, text=True).stdout.strip()

    def commit_and_push(self):
        self.git("add", "--all")
        self.git("commit", "--quiet", "--message", "change")
        self.git("push", "--quiet", "origin", "main")

    def release(self, *args, answer="y\n"):
        command = (sys.executable, "scripts/release.py", *args)
        result = subprocess.run(command, cwd=self.repo, env=ENV, input=answer, capture_output=True, text=True)
        return result.returncode, result.stdout + result.stderr

    def assert_untouched(self, head):
        self.assertEqual(head, self.git("rev-parse", "HEAD"))
        self.assertEqual("v0.7.2", self.git("tag", "--list"))
        self.assertEqual(1, len(self.git("worktree", "list").splitlines()))
        self.assertEqual(self.git("rev-parse", "origin/main"), self.git("ls-remote", "origin", "refs/heads/main").split()[0])
        self.assertEqual("v0.7.2", self.git("ls-remote", "--tags", "origin").rpartition("/")[2])

    def test_updates_every_place_and_pushes_the_commit_with_its_tags(self):
        code, output = self.release("0.8.0", "--all")
        self.assertEqual(0, code, output)
        self.assertEqual("chore(release): 0.8.0", self.git("log", "-1", "--format=%s", "origin/main"))
        self.assertIn("| 0.8 | New | Released |", self.git("show", "origin/main:ROADMAP.md"))
        for tag in ("v0.8.0", "v0.8.0-all"):
            self.assertIn(f"refs/tags/{tag}", self.git("ls-remote", "--tags", "origin"))
            self.assertEqual(self.git("rev-parse", "origin/main"), self.git("rev-parse", f"{tag}^{{commit}}"))
        self.git("pull", "--quiet", "--ff-only", "origin", "main")
        self.assertEqual(0, self.release("check", "--tag", "v0.8.0-all")[0])

    def test_the_full_version_can_follow_later_on_the_same_commit(self):
        self.assertEqual(0, self.release("0.8.0")[0])
        self.git("pull", "--quiet", "--ff-only", "origin", "main")
        (self.repo / "later.txt").write_text("work after the release")
        self.commit_and_push()
        code, output = self.release("0.8.0", "--all")
        self.assertEqual(0, code, output)
        self.assertEqual(self.git("rev-parse", "v0.8.0^{commit}"), self.git("rev-parse", "v0.8.0-all^{commit}"))
        self.assertIn("already tagged", self.release("0.8.0", "--all")[1])

    def test_leaves_nothing_behind_unless_the_release_goes_out(self):
        head = self.git("rev-parse", "HEAD")
        for args, answer in ((("0.8.0",), "n\n"), (("0.8.0",), ""), (("0.8.0", "--dry-run"), "y\n")):
            code, output = self.release(*args, answer=answer)
            self.assertEqual(0, code, output)
            self.assertIn("Nothing was committed or pushed", output)
            self.assert_untouched(head)
        hook = self.remote / "hooks/pre-receive"
        hook.parent.mkdir(exist_ok=True)
        hook.write_text("#!/bin/sh\nexit 1\n")
        hook.chmod(0o755)
        self.assertEqual(1, self.release("0.8.0")[0], "GitHub refused the push")
        self.assert_untouched(head)
        hook.unlink()
        self.write_gradle("exit 1")
        self.commit_and_push()
        self.assertEqual(1, self.release("0.8.0")[0], "the checks failed")
        self.assert_untouched(self.git("rev-parse", "HEAD"))

    def test_refuses_what_would_make_a_wrong_release(self):
        head = self.git("rev-parse", "HEAD")
        for version, reason in (("0.8", "not a version"), ("0.7.1", "older than v0.7.2"), ("0.7.2", "already tagged"), ("0.9.0", "no row for 0.9")):
            code, output = self.release(version)
            self.assertEqual(1, code, output)
            self.assertIn(reason, output)
            self.assert_untouched(head)
        self.git("tag", "v0.8.0")
        self.assertIn("exists on this computer but not on GitHub", self.release("0.8.0", "--all")[1])
        self.git("tag", "--delete", "v0.8.0")
        self.git("commit", "--quiet", "--allow-empty", "--message", "not pushed")
        self.assertIn("not on GitHub", self.release("0.8.0")[1])

    def test_never_touches_the_checkout_it_is_started_from(self):
        self.git("checkout", "--quiet", "-b", "feature")
        self.git("commit", "--quiet", "--allow-empty", "--message", "work on a feature")
        self.change("ROADMAP.md", "New", "Half-written")
        before = (self.git("rev-parse", "HEAD"), self.git("diff"))
        code, output = self.release("0.8.0")
        self.assertEqual(0, code, output)
        self.assertEqual(before, (self.git("rev-parse", "HEAD"), self.git("diff")))
        self.assertEqual(["chore(release): 0.8.0", "change"], self.git("log", "--format=%s", "v0.8.0").splitlines())
        self.assertNotIn("Half-written", self.git("show", "v0.8.0:ROADMAP.md"))

    def test_stopping_during_the_push_leaves_nothing_behind(self):
        head = self.git("rev-parse", "HEAD")
        hook = self.remote / "hooks/pre-receive"
        hook.parent.mkdir(exist_ok=True)
        started = self.remote / "started"
        hook.write_text(f"#!/bin/sh\ntouch '{started}'\nsleep 2\nexit 1\n")
        hook.chmod(0o755)
        command = (sys.executable, "scripts/release.py", "0.8.0")
        with subprocess.Popen(command, cwd=self.repo, env=ENV, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as process:
            process.stdin.write(b"y\n")
            process.stdin.flush()
            deadline = time.monotonic() + 30
            while not started.exists() and time.monotonic() < deadline:
                time.sleep(0.05)
            process.send_signal(signal.SIGINT)
            self.assertEqual(130, process.wait(timeout=30))
        self.assert_untouched(head)
        hook.unlink()
        self.assertEqual(0, self.release("0.8.0")[0])

    def test_check_names_the_place_that_was_forgotten(self):
        self.assertEqual(0, self.release("check")[0])
        self.assertIn("tag v0.8.0 does not match", self.release("check", "--tag", "v0.8.0")[1])
        self.change("scripts/install.sh", "--version v0.7.2 ", "--version v0.7.1 ")
        self.change("ROADMAP.md", "| New | Next |", "| New | Released |")
        code, output = self.release("check")
        self.assertEqual(1, code)
        for expected in ("scripts/install.sh says 0.7.1", "lists 0.8 as 'Released'", "scripts/release.py <version>"):
            self.assertIn(expected, output)


if __name__ == "__main__":
    unittest.main()
