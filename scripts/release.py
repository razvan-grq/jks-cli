#!/usr/bin/env python3
"""Makes a jnks release: updates the version everywhere, checks, commits, tags and pushes.

It releases what is on GitHub's main branch and works in a temporary copy, so your own checkout is never changed.

  scripts/release.py 0.8.0             the read-only version (tag v0.8.0)
  scripts/release.py 0.8.0 --all       the full version as well (tag v0.8.0-all)
  scripts/release.py 0.8.0 --dry-run   update and check, but commit and push nothing
  scripts/release.py check             CI: every place names the same version
  scripts/release.py check --tag v0.8.0      and it is the version of this tag
"""

from __future__ import annotations

import argparse
import contextlib
import re
import subprocess
import sys
import tempfile
from collections.abc import Iterator
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VERSION = r"\d+\.\d+\.\d+"

# Every place that names the current version, with {} where the version goes.
# Builds that are not a release report "+dev", which sorts after the release they came from.
PLACES = {
    "gradle.properties": "\njnksVersion={}+dev",
    "scripts/install.sh": "sh install.sh --version v{} ",
    "scripts/install.ps1": "install.ps1 -Version v{}",
}
ROADMAP = "ROADMAP.md"


class ReleaseError(Exception):
    pass


def run(root: Path, *command: str) -> None:
    if subprocess.run(command, cwd=root).returncode != 0:
        raise ReleaseError(f"'{' '.join(command)}' failed.")


def git(root: Path, *args: str) -> str:
    result = subprocess.run(("git", *args), cwd=root, capture_output=True, text=True)
    if result.returncode != 0:
        raise ReleaseError(f"'git {' '.join(args)}' failed: {result.stderr.strip()}")
    return result.stdout.strip()


def key(version: str) -> tuple[int, ...]:
    return tuple(int(part) for part in version.split("."))


def read(file: Path) -> str:
    return file.read_bytes().decode("utf-8")


def write(file: Path, text: str) -> None:
    file.write_bytes(text.encode("utf-8"))


def find_version(root: Path, name: str) -> str:
    before, after = PLACES[name].split("{}")
    found = re.findall(re.escape(before) + f"({VERSION})" + re.escape(after), read(root / name))
    if len(found) != 1:
        raise ReleaseError(f"{name} should name the version once, but it does so {len(found)} times. "
                           "If the line changed on purpose, update PLACES in scripts/release.py.")
    return found[0]


def roadmap_rows(root: Path) -> dict[str, str]:
    return dict(re.findall(r"^\| (\d+\.\d+) \|.*\| (\w+) \|\r?$", read(root / ROADMAP), re.MULTILINE))


def check(root: Path, tag: str | None = None) -> str:
    """Fails unless every place names the same version, and [tag] too when it is given."""
    versions = {name: find_version(root, name) for name in PLACES}
    version = versions["gradle.properties"]
    wrong = [f"{name} says {found}, but gradle.properties says {version}." for name, found in versions.items() if found != version]
    released = key(version)[:2]
    for row, status in roadmap_rows(root).items():
        if (status == "Released") != (key(row) <= released):
            wrong.append(f"{ROADMAP} lists {row} as '{status}', but the current version is {version}.")
    if tag is not None and not re.fullmatch(rf"v{re.escape(version)}(-[0-9A-Za-z.-]+)?", tag):
        wrong.append(f"The tag {tag} does not match version {version} in the repository.")
    if wrong:
        raise ReleaseError("\n".join([*wrong, "Do not edit versions or create tags by hand. Run: scripts/release.py <version>"]))
    return version


def update(root: Path, version: str) -> None:
    for name, text in PLACES.items():
        write(root / name, read(root / name).replace(text.format(find_version(root, name)), text.format(version)))
    minor = version.rpartition(".")[0]
    if minor not in roadmap_rows(root):
        raise ReleaseError(f"{ROADMAP} has no row for {minor}. Add one that says what it brings, and push it first.")
    row = rf"(?m)^(\| {re.escape(minor)} \|.*\| )\w+( \|\r?)$"
    write(root / ROADMAP, re.sub(row, r"\g<1>Released\g<2>", read(root / ROADMAP)))


@contextlib.contextmanager
def temporary_copy(commit: str) -> Iterator[Path]:
    with tempfile.TemporaryDirectory(prefix="jnks-release-") as folder:
        copy = Path(folder) / "jnks-cli"
        git(ROOT, "worktree", "add", "--quiet", "--detach", str(copy), commit)
        try:
            yield copy
        finally:
            git(ROOT, "worktree", "remove", "--force", str(copy))


def tags_on_github() -> set[str]:
    return set(re.findall(r"refs/tags/(\S+?)(?:\^\{\})?$", git(ROOT, "ls-remote", "--tags", "origin"), re.MULTILINE))


def confirm(question: str) -> bool:
    try:
        return input(f"{question} [y/N] ").strip().lower() in ("y", "yes")
    except EOFError:
        return False


def tag_and_push(copy: Path, tags: list[str]) -> None:
    created = []
    try:
        for tag in tags:
            git(copy, "tag", "--annotate", tag, "--message", f"jnks {tag}")
            created.append(tag)
        # All or nothing: a tag can never arrive on GitHub without its commit on main.
        git(copy, "push", "--atomic", "origin", *(f"refs/tags/{tag}" for tag in tags), *main_if_changed(copy))
    except BaseException:
        # Also after Ctrl-C. The next run asks GitHub what arrived, so a local tag would only be in the way.
        for tag in created:
            git(ROOT, "tag", "--delete", tag)
        raise


def main_if_changed(copy: Path) -> list[str]:
    contained = subprocess.run(("git", "merge-base", "--is-ancestor", "HEAD", "origin/main"), cwd=copy).returncode == 0
    return [] if contained else ["HEAD:refs/heads/main"]


def release(version: str, full: bool, dry_run: bool) -> None:
    if not re.fullmatch(VERSION, version):
        raise ReleaseError(f"'{version}' is not a version like 0.8.0.")
    git(ROOT, "fetch", "--quiet", "--tags", "origin", "main:refs/remotes/origin/main")
    published = tags_on_github()
    base = f"v{version}"
    tags = [tag for tag in ([base, f"{base}-all"] if full else [base]) if tag not in published]
    if not tags:
        raise ReleaseError(f"{version} is already tagged.")
    leftover = set(git(ROOT, "tag", "--list", *tags).split())
    if leftover:
        raise ReleaseError(f"{leftover.pop()} exists on this computer but not on GitHub. Look at it, then delete it with: git tag -d <tag>")
    if git(ROOT, "branch", "--list", "main") and git(ROOT, "rev-list", "origin/main..main"):
        raise ReleaseError("Your main has commits that are not on GitHub, so they would be missing. Push them first.")
    follows = base in published
    if not follows:
        require_newest(version, published)
    with temporary_copy(f"refs/tags/{base}" if follows else "origin/main") as copy:
        if not follows:
            prepare(copy, version)
        check(copy, base)
        subject = git(copy, "log", "-1", "--format=%h %s")
        if dry_run or not confirm(f"Release '{subject}' as {' and '.join(tags)}, and push to GitHub?"):
            print("Nothing was committed or pushed.")
            return
        if git(copy, "status", "--porcelain", "--untracked-files=no"):
            git(copy, "commit", "--quiet", "--all", "--message", f"chore(release): {version}")
        tag_and_push(copy, tags)
    print(f"Pushed {' and '.join(tags)}. GitHub is building the release: gh run list --workflow release.yml")
    print("If a build finds no free machine, run it again with: gh run rerun <run id> --failed")
    print("Update your own main with: git pull")


def require_newest(version: str, published: set[str]) -> None:
    newer = [tag for tag in published if re.fullmatch(f"v{VERSION}", tag) and key(tag[1:]) > key(version)]
    if newer:
        raise ReleaseError(f"{version} is older than {max(newer, key=lambda tag: key(tag[1:]))}.")


def prepare(copy: Path, version: str) -> None:
    update(copy, version)
    run(copy, sys.executable, ".github/scripts/spec-traceability.py", "--check")
    run(copy, "./gradlew", "check", "--console=plain")
    print(git(copy, "diff", "--unified=0") or "The files already name this version.")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("version", help="a version like 0.8.0, or 'check'")
    parser.add_argument("--all", action="store_true", help="also release the full version")
    parser.add_argument("--dry-run", action="store_true", help="commit and push nothing")
    parser.add_argument("--tag", help="with 'check': the tag being released")
    args = parser.parse_args()
    try:
        if args.version == "check":
            print(f"Version {check(ROOT, args.tag)} is the same everywhere.")
        else:
            release(args.version, args.all, args.dry_run)
    except ReleaseError as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nStopped. If the push had already begun, look on GitHub before you try again.", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
