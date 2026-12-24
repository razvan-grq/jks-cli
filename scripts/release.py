#!/usr/bin/env python3
"""Makes a jnks release: updates the version everywhere, checks, commits, tags and pushes.

  scripts/release.py 0.8.0             the read-only version (tag v0.8.0)
  scripts/release.py 0.8.0 --all       the full version as well (tag v0.8.0-all)
  scripts/release.py 0.8.0 --dry-run   update and check, then put everything back
  scripts/release.py check             CI: every place names the same version
  scripts/release.py check --tag v0.8.0      and it is the version of this tag
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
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
FILES = [*PLACES, ROADMAP]


class ReleaseError(Exception):
    pass


def run(*command: str) -> None:
    if subprocess.run(command, cwd=ROOT).returncode != 0:
        raise ReleaseError(f"'{' '.join(command)}' failed.")


def git(*args: str) -> str:
    result = subprocess.run(("git", *args), cwd=ROOT, capture_output=True, text=True)
    if result.returncode != 0:
        raise ReleaseError(f"'git {' '.join(args)}' failed: {result.stderr.strip()}")
    return result.stdout.strip()


def key(version: str) -> tuple[int, ...]:
    return tuple(int(part) for part in version.split("."))


def read(name: str) -> str:
    return (ROOT / name).read_bytes().decode("utf-8")


def write(name: str, text: str) -> None:
    (ROOT / name).write_bytes(text.encode("utf-8"))


def find_version(name: str) -> str:
    before, after = PLACES[name].split("{}")
    found = re.findall(re.escape(before) + f"({VERSION})" + re.escape(after), read(name))
    if len(found) != 1:
        raise ReleaseError(f"{name} should name the version once, but it does so {len(found)} times. "
                           "If the line changed on purpose, update PLACES in scripts/release.py.")
    return found[0]


def roadmap_rows() -> dict[str, str]:
    return dict(re.findall(r"^\| (\d+\.\d+) \|.*\| (\w+) \|\r?$", read(ROADMAP), re.MULTILINE))


def check(tag: str | None = None) -> str:
    """Fails unless every place names the same version, and [tag] too when it is given."""
    versions = {name: find_version(name) for name in PLACES}
    version = versions["gradle.properties"]
    wrong = [f"{name} says {found}, but gradle.properties says {version}." for name, found in versions.items() if found != version]
    released = key(version)[:2]
    for row, status in roadmap_rows().items():
        if (status == "Released") != (key(row) <= released):
            wrong.append(f"{ROADMAP} lists {row} as '{status}', but the current version is {version}.")
    if tag is not None and not re.fullmatch(rf"v{re.escape(version)}(-[0-9A-Za-z.-]+)?", tag):
        wrong.append(f"The tag {tag} does not match version {version} in the repository.")
    if wrong:
        raise ReleaseError("\n".join([*wrong, "Do not edit versions or create tags by hand. Run: scripts/release.py <version>"]))
    return version


def update(version: str) -> None:
    for name, text in PLACES.items():
        write(name, read(name).replace(text.format(find_version(name)), text.format(version)))
    minor = version.rpartition(".")[0]
    if minor not in roadmap_rows():
        raise ReleaseError(f"{ROADMAP} has no row for {minor}. Add one that says what it brings, and commit it first.")
    row = rf"(?m)^(\| {re.escape(minor)} \|.*\| )\w+( \|\r?)$"
    write(ROADMAP, re.sub(row, r"\g<1>Released\g<2>", read(ROADMAP)))


def require_ready() -> None:
    if git("branch", "--show-current") != "main":
        raise ReleaseError("Releases are made from main. Switch to it first.")
    if git("status", "--porcelain", "--untracked-files=no"):
        raise ReleaseError("There are uncommitted changes. Commit or undo them first.")
    git("fetch", "--quiet", "--tags", "origin", "main")
    if git("rev-parse", "HEAD") != git("rev-parse", "origin/main"):
        raise ReleaseError("Your main differs from the one on GitHub. Pull or push first.")


def confirm(question: str) -> bool:
    try:
        return input(f"{question} [y/N] ").strip().lower() in ("y", "yes")
    except EOFError:
        return False


def tag_and_push(version: str, tags: list[str], commit: str) -> None:
    created = []
    try:
        for tag in tags:
            git("tag", "-a", tag, "-m", f"jnks {tag}", commit)
            created.append(tag)
        # All or nothing: a tag can never arrive on GitHub without its commit.
        git("push", "--atomic", "origin", "main", *(f"refs/tags/{tag}" for tag in tags))
    except ReleaseError:
        for tag in created:
            git("tag", "--delete", tag)
        raise
    print(f"Pushed {' and '.join(tags)}. GitHub is building the release: gh run list --workflow release.yml")
    print("If a build finds no free machine, run it again with: gh run rerun <run id> --failed")


def release(version: str, full: bool, dry_run: bool) -> None:
    if not re.fullmatch(VERSION, version):
        raise ReleaseError(f"'{version}' is not a version like 0.8.0.")
    require_ready()
    existing = set(git("tag", "--list").split())
    tags = [tag for tag in ([f"v{version}", f"v{version}-all"] if full else [f"v{version}"]) if tag not in existing]
    if not tags:
        raise ReleaseError(f"{version} is already tagged.")
    if f"v{version}" in existing:
        add_full_edition(version, tags, dry_run)
        return
    newer = [tag for tag in existing if re.fullmatch(f"v{VERSION}", tag) and key(tag[1:]) > key(version)]
    if newer:
        raise ReleaseError(f"{version} is older than {max(newer, key=lambda tag: key(tag[1:]))}.")
    start = git("rev-parse", "HEAD")
    try:
        update(version)
        check(f"v{version}")
        run("python3", ".github/scripts/spec-traceability.py", "--check")
        run("./gradlew", "check", "--console=plain")
        print(git("diff", "--unified=0") or "The files already name this version.")
        if dry_run or not confirm(f"Commit this, tag it as {' and '.join(tags)}, and push to GitHub?"):
            print("Nothing was committed or pushed.")
            return
        if git("status", "--porcelain", "--untracked-files=no"):
            git("commit", "--quiet", "-m", f"chore(release): {version}", "--", *FILES)
        try:
            tag_and_push(version, tags, git("rev-parse", "HEAD"))
        except ReleaseError:
            git("reset", "--quiet", "--soft", start)
            raise
    finally:
        # The files were clean before, so this only undoes what an unfinished release changed.
        git("checkout", "--quiet", "HEAD", "--", *FILES)


def add_full_edition(version: str, tags: list[str], dry_run: bool) -> None:
    commit = git("rev-parse", f"v{version}^{{commit}}")
    if dry_run or not confirm(f"Tag {commit[:7]}, the commit of v{version}, as {tags[0]} and push to GitHub?"):
        print("Nothing was pushed.")
        return
    tag_and_push(version, tags, commit)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("version", help="a version like 0.8.0, or 'check'")
    parser.add_argument("--all", action="store_true", help="also release the full version")
    parser.add_argument("--dry-run", action="store_true", help="stop before the commit")
    parser.add_argument("--tag", help="with 'check': the tag being released")
    args = parser.parse_args()
    try:
        if args.version == "check":
            print(f"Version {check(args.tag)} is the same everywhere.")
        else:
            release(args.version, args.all, args.dry_run)
    except ReleaseError as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
