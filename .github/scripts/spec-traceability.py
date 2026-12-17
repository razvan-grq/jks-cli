#!/usr/bin/env python3
"""
Portable specification traceability generator & strict verifier for jkscli.

Scans:
  - `spec/*.md` for spec cards (`### <ID> — <Title>`, `- **Axes:** ...`, `- **Verified by:** ...`)
  - Kotlin sources (`core/`, `os/`, `jenkins/`, `cli/`) for:
      * `@Spec("ID-01", ...)` source-retained annotations
      * leading `// ID-01: ...` comments (main sources)

Strict `--check` mode (writes NOTHING):
  1. Fails if any `@Spec(...)` or leading `// DOMAIN-xx:` comment references an unknown spec ID.
  2. Fails if any `0.1` `must` code-level spec has zero `@Spec` / `// ID:` implementation links.
  3. Fails if any backtick-quoted entry in `- **Verified by:**` does not resolve to an actual
     file or Kotlin test class in the repository (and rejects git-excluded `cross-agent/` citations).
  4. Fails if any `verified-test` (or Kotlin-testable `verified-live`) spec has zero `@Spec` test links.
  5. Fails if `spec/TRACEABILITY.md` on disk is missing or stale compared to freshly generated output.

Usage:
  python3 .github/scripts/spec-traceability.py          # regenerate spec/TRACEABILITY.md
  python3 .github/scripts/spec-traceability.py --check  # strict read-only CI check
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
from dataclasses import dataclass, field

ROOT = pathlib.Path(__file__).resolve().parents[2]
SPEC_DIR = ROOT / "spec"
SOURCE_ROOTS = ("core", "os", "jenkins", "cli")

SPEC_HEADING_RE = re.compile(r"^###\s+([A-Z]+-\d{2})\s+[—–-]\s+(.+)$")
AXES_RE = re.compile(r"^- \*\*Axes:\*\*\s*(.+)$")
VERIFIED_BY_RE = re.compile(r"^- \*\*Verified by:\*\*\s*(.+)$")
BACKTICK_RE = re.compile(r"`([^`]+)`")
SPEC_ANNOTATION_RE = re.compile(r"@Spec\(([^)]+)\)", re.DOTALL)
QUOTED_ID_RE = re.compile(r'"([A-Z]+-\d{2})"')
LEADING_COMMENT_RE = re.compile(r"^\s*//\s*([A-Z]+-\d{2})\s*:")

# Non-Kotlin CI/script-verified specs that do not require a Kotlin @Spec annotation in src/main or src/test
NON_KOTLIN_IMPL_SPECS = {"RELEASE-01"}
NON_KOTLIN_TEST_SPECS = {"RELEASE-01"}


@dataclass
class SpecItem:
    spec_id: str
    title: str
    spec_file: str
    kind: str = ""
    target: str = ""
    priority: str = ""
    evidence: str = ""
    verified_by_refs: list[str] = field(default_factory=list)
    impl_refs: set[str] = field(default_factory=set)
    test_refs: set[str] = field(default_factory=set)


def parse_specs() -> dict[str, SpecItem]:
    items: dict[str, SpecItem] = {}
    for md in sorted(SPEC_DIR.glob("*.md")):
        if md.name in ("INDEX.md", "TRACEABILITY.md"):
            continue
        current: SpecItem | None = None
        for line in md.read_text(encoding="utf-8").splitlines():
            m = SPEC_HEADING_RE.match(line)
            if m:
                spec_id, title = m.group(1), m.group(2).strip()
                current = SpecItem(spec_id=spec_id, title=title, spec_file=f"spec/{md.name}")
                items[spec_id] = current
                continue
            if current is None:
                continue
            am = AXES_RE.match(line)
            if am:
                parts = [p.strip().strip("`") for p in am.group(1).split("|")]
                if len(parts) >= 4:
                    current.kind, current.target, current.priority, current.evidence = parts[:4]
                continue
            vm = VERIFIED_BY_RE.match(line)
            if vm:
                current.verified_by_refs = BACKTICK_RE.findall(vm.group(1))
    return items


def collect_test_class_stems() -> set[str]:
    stems: set[str] = set()
    for root_name in SOURCE_ROOTS:
        root_path = ROOT / root_name
        if not root_path.exists():
            continue
        for kt in root_path.rglob("*.kt"):
            rel = kt.relative_to(ROOT).as_posix()
            if "/src/test/" in rel or "/src/integrationTest/" in rel:
                stems.add(kt.stem)
    return stems


def scan_kotlin_sources(specs: dict[str, SpecItem]) -> list[str]:
    unknown_refs: list[str] = []
    known_domains = {sid.split("-")[0] for sid in specs}

    for root_name in SOURCE_ROOTS:
        root_path = ROOT / root_name
        if not root_path.exists():
            continue
        for kt in sorted(root_path.rglob("*.kt")):
            if kt.name == "SpecAnnotation.kt":
                continue
            rel = kt.relative_to(ROOT).as_posix()
            is_test = "/src/test/" in rel or "/src/integrationTest/" in rel
            text = kt.read_text(encoding="utf-8")

            found_ids: set[str] = set()
            for ann in SPEC_ANNOTATION_RE.finditer(text):
                for q in QUOTED_ID_RE.finditer(ann.group(1)):
                    found_ids.add(q.group(1))

            if not is_test:
                for line in text.splitlines():
                    cm = LEADING_COMMENT_RE.match(line)
                    if cm and cm.group(1).split("-")[0] in known_domains:
                        found_ids.add(cm.group(1))

            for sid in sorted(found_ids):
                if sid not in specs:
                    unknown_refs.append(f"{rel}: unknown spec ID '{sid}'")
                    continue
                if is_test:
                    specs[sid].test_refs.add(rel)
                else:
                    specs[sid].impl_refs.add(rel)
    return unknown_refs


def validate_verified_by(specs: dict[str, SpecItem], test_stems: set[str]) -> list[str]:
    errors: list[str] = []
    for sid, s in specs.items():
        if s.evidence in ("planned", "unverified"):
            continue
        for ref in s.verified_by_refs:
            if ref.startswith("cross-agent/") or ref.startswith("memory/"):
                errors.append(f"{s.spec_file} ({sid}): 'Verified by' cites git-excluded path '{ref}'")
                continue
            if "/" in ref or "." in ref:
                if not (ROOT / ref).exists():
                    errors.append(f"{s.spec_file} ({sid}): 'Verified by' path '{ref}' does not exist")
            else:
                if ref not in test_stems:
                    errors.append(f"{s.spec_file} ({sid}): 'Verified by' test class '{ref}' not found in repo")
    return errors


def render_markdown(specs: dict[str, SpecItem]) -> str:
    lines: list[str] = [
        "# Specification Traceability Matrix",
        "",
        "> Auto-generated by `.github/scripts/spec-traceability.py` from `spec/*.md`, `@Spec(...)` source annotations, and leading `// DOMAIN-xx:` comments.",
        "",
    ]

    total = len(specs)
    v01_must = [s for s in specs.values() if s.target == "0.1" and s.priority == "must"]
    v01_mapped = [s for s in v01_must if s.impl_refs]

    lines.append(f"- **Total specs:** {total}")
    lines.append(f"- **`0.1` `must` specs with code annotations (`@Spec` / `// ID:`):** {len(v01_mapped)}/{len(v01_must)}")
    lines.append("")
    lines.append("| Spec ID | Kind | Target | Priority | Evidence | Implementation (`@Spec` / `// ID:`) | Tests (`@Spec`) |")
    lines.append("|---|---|---|---|---|---|---|")

    for sid in specs:
        s = specs[sid]
        impl = ", ".join(f"`{pathlib.Path(p).name}`" for p in sorted(s.impl_refs)) or "—"
        tests = ", ".join(f"`{pathlib.Path(p).name}`" for p in sorted(s.test_refs)) or "—"
        link = f"[{s.spec_id}]({pathlib.Path(s.spec_file).name})"
        lines.append(f"| {link} | `{s.kind}` | `{s.target}` | `{s.priority}` | `{s.evidence}` | {impl} | {tests} |")

    lines.append("")
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--check",
        action="store_true",
        help="Read-only verification: fail on unknown IDs, broken Verified-by refs, missing test links, or stale TRACEABILITY.md",
    )
    args = parser.parse_args()

    specs = parse_specs()
    test_stems = collect_test_class_stems()
    unknown_refs = scan_kotlin_sources(specs)
    verified_by_errors = validate_verified_by(specs, test_stems)
    output_md = render_markdown(specs)

    out_path = SPEC_DIR / "TRACEABILITY.md"
    errors: list[str] = []
    errors.extend(unknown_refs)
    errors.extend(verified_by_errors)

    unmapped_impl = [
        s.spec_id
        for s in specs.values()
        if s.target == "0.1" and s.priority == "must" and not s.impl_refs and s.spec_id not in NON_KOTLIN_IMPL_SPECS
    ]
    if unmapped_impl:
        errors.append(f"0.1 must specs missing @Spec or // ID: code link: {', '.join(unmapped_impl)}")

    unmapped_tests = [
        s.spec_id
        for s in specs.values()
        if s.evidence in ("verified-test", "verified-live")
        and not s.test_refs
        and s.spec_id not in NON_KOTLIN_TEST_SPECS
    ]
    if unmapped_tests:
        errors.append(f"verified-test/verified-live specs missing @Spec test link: {', '.join(unmapped_tests)}")

    if args.check:
        if not out_path.exists() or out_path.read_text(encoding="utf-8") != output_md:
            errors.append("spec/TRACEABILITY.md is out of date; run: python3 .github/scripts/spec-traceability.py")
        if errors:
            for err in errors:
                print(f"ERROR: {err}", file=sys.stderr)
            return 1
        print(f"Spec traceability check PASSED ({len(specs)} specs verified).")
        return 0

    out_path.write_text(output_md, encoding="utf-8")
    print(f"Wrote {out_path.relative_to(ROOT)} ({len(specs)} specs indexed).")
    for err in errors:
        print(f"WARNING: {err}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
