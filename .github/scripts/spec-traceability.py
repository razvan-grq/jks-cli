#!/usr/bin/env python3
"""
Portable specification traceability generator & strict verifier for jnkscli.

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
from collections.abc import Iterator
from dataclasses import dataclass, field

ROOT = pathlib.Path(__file__).resolve().parents[2]
SPEC_DIR = ROOT / "spec"
SOURCE_ROOTS = ("core", "os", "jenkins", "cli")

AXES_PREFIX = "- **Axes:**"
VERIFIED_BY_PREFIX = "- **Verified by:**"
EXCLUDED_REF_PREFIXES = ("cross-agent/", "memory/")

SPEC_HEADING_RE = re.compile(r"^###[ \t]+([A-Z]+-\d{2})[ \t]+[—–-][ \t]+(\S.*)$")
BACKTICK_RE = re.compile(r"`([^`]+)`")
SPEC_ANNOTATION_RE = re.compile(r"@Spec\(([^)]+)\)", re.DOTALL)
QUOTED_ID_RE = re.compile(r'"([A-Z]+-\d{2})"')
LEADING_COMMENT_ID_RE = re.compile(r"([A-Z]+-\d{2})[ \t]*:")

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


def _apply_metadata_line(line: str, current: SpecItem) -> None:
    if line.startswith(AXES_PREFIX):
        axes_text = line.removeprefix(AXES_PREFIX).strip()
        parts = [p.strip().strip("`") for p in axes_text.split("|")]
        if len(parts) >= 4:
            current.kind, current.target, current.priority, current.evidence = parts[:4]
        return
    if line.startswith(VERIFIED_BY_PREFIX):
        verified_text = line.removeprefix(VERIFIED_BY_PREFIX).strip()
        current.verified_by_refs = BACKTICK_RE.findall(verified_text)


def _parse_spec_file(md_path: pathlib.Path, items: dict[str, SpecItem]) -> None:
    current: SpecItem | None = None
    for line in md_path.read_text(encoding="utf-8").splitlines():
        heading_match = SPEC_HEADING_RE.match(line)
        if heading_match:
            spec_id, title = heading_match.group(1), heading_match.group(2).strip()
            current = SpecItem(spec_id=spec_id, title=title, spec_file=f"spec/{md_path.name}")
            items[spec_id] = current
        elif current is not None:
            _apply_metadata_line(line, current)


def parse_specs() -> dict[str, SpecItem]:
    items: dict[str, SpecItem] = {}
    for md in sorted(SPEC_DIR.glob("*.md")):
        if md.name not in ("INDEX.md", "TRACEABILITY.md"):
            _parse_spec_file(md, items)
    return items


def _iter_kotlin_files() -> Iterator[tuple[pathlib.Path, str, bool]]:
    for root_name in SOURCE_ROOTS:
        root_path = ROOT / root_name
        if not root_path.exists():
            continue
        for kt in sorted(root_path.rglob("*.kt")):
            rel = kt.relative_to(ROOT).as_posix()
            is_test = "/src/test/" in rel or "/src/integrationTest/" in rel or "/src/testFixtures/" in rel
            yield kt, rel, is_test


def collect_test_class_stems() -> set[str]:
    return {kt.stem for kt, _, is_test in _iter_kotlin_files() if is_test}


def _extract_leading_comment_ids(text: str, known_domains: set[str]) -> set[str]:
    ids: set[str] = set()
    for line in text.splitlines():
        stripped = line.lstrip()
        if not stripped.startswith("//"):
            continue
        comment_body = stripped[2:].lstrip()
        cm = LEADING_COMMENT_ID_RE.match(comment_body)
        if cm and cm.group(1).split("-")[0] in known_domains:
            ids.add(cm.group(1))
    return ids


def _extract_spec_ids(text: str, is_test: bool, known_domains: set[str]) -> set[str]:
    found_ids = {
        q.group(1)
        for ann in SPEC_ANNOTATION_RE.finditer(text)
        for q in QUOTED_ID_RE.finditer(ann.group(1))
    }
    if not is_test:
        found_ids.update(_extract_leading_comment_ids(text, known_domains))
    return found_ids


def _record_spec_refs(
    specs: dict[str, SpecItem],
    rel: str,
    is_test: bool,
    found_ids: set[str],
) -> list[str]:
    unknown: list[str] = []
    for sid in sorted(found_ids):
        if sid not in specs:
            unknown.append(f"{rel}: unknown spec ID '{sid}'")
        elif is_test:
            specs[sid].test_refs.add(rel)
        else:
            specs[sid].impl_refs.add(rel)
    return unknown


def scan_kotlin_sources(specs: dict[str, SpecItem]) -> list[str]:
    unknown_refs: list[str] = []
    known_domains = {sid.split("-")[0] for sid in specs}
    for kt, rel, is_test in _iter_kotlin_files():
        if kt.name == "SpecAnnotation.kt":
            continue
        text = kt.read_text(encoding="utf-8")
        found_ids = _extract_spec_ids(text, is_test, known_domains)
        unknown_refs.extend(_record_spec_refs(specs, rel, is_test, found_ids))
    return unknown_refs


def _validate_single_ref(spec: SpecItem, ref: str, test_stems: set[str]) -> str | None:
    if ref.startswith(EXCLUDED_REF_PREFIXES):
        return f"{spec.spec_file} ({spec.spec_id}): 'Verified by' cites git-excluded path '{ref}'"
    if "/" in ref or "." in ref:
        if not (ROOT / ref).exists():
            return f"{spec.spec_file} ({spec.spec_id}): 'Verified by' path '{ref}' does not exist"
        return None
    if ref not in test_stems:
        return f"{spec.spec_file} ({spec.spec_id}): 'Verified by' test class '{ref}' not found in repo"
    return None


def validate_verified_by(specs: dict[str, SpecItem], test_stems: set[str]) -> list[str]:
    errors: list[str] = []
    for spec in specs.values():
        if spec.evidence in ("planned", "unverified"):
            continue
        for ref in spec.verified_by_refs:
            err = _validate_single_ref(spec, ref, test_stems)
            if err is not None:
                errors.append(err)
    return errors


def render_markdown(specs: dict[str, SpecItem]) -> str:
    total = len(specs)
    v01_must = [s for s in specs.values() if s.target == "0.1" and s.priority == "must"]
    v01_mapped = [s for s in v01_must if s.impl_refs]

    lines: list[str] = [
        "# Specification Traceability Matrix",
        "",
        "> Auto-generated by `.github/scripts/spec-traceability.py` from `spec/*.md`, `@Spec(...)` source annotations, and leading `// DOMAIN-xx:` comments.",
        "",
    ]
    lines.extend(
        [
            f"- **Total specs:** {total}",
            f"- **`0.1` `must` specs with code annotations (`@Spec` / `// ID:`):** {len(v01_mapped)}/{len(v01_must)}",
            "",
            "| Spec ID | Kind | Target | Priority | Evidence | Implementation (`@Spec` / `// ID:`) | Tests (`@Spec`) |",
            "|---|---|---|---|---|---|---|",
        ]
    )

    for spec in specs.values():
        impl = ", ".join(f"`{pathlib.Path(p).name}`" for p in sorted(spec.impl_refs)) or "—"
        tests = ", ".join(f"`{pathlib.Path(p).name}`" for p in sorted(spec.test_refs)) or "—"
        link = f"[{spec.spec_id}]({pathlib.Path(spec.spec_file).name})"
        lines.append(
            f"| {link} | `{spec.kind}` | `{spec.target}` | `{spec.priority}` | `{spec.evidence}` | {impl} | {tests} |"
        )

    lines.append("")
    return "\n".join(lines)


def _collect_validation_errors(
    specs: dict[str, SpecItem],
    unknown_refs: list[str],
    verified_by_errors: list[str],
) -> list[str]:
    errors: list[str] = [*unknown_refs, *verified_by_errors]

    unmapped_impl = [
        s.spec_id
        for s in specs.values()
        if s.target == "0.1"
        and s.priority == "must"
        and not s.impl_refs
        and s.spec_id not in NON_KOTLIN_IMPL_SPECS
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

    return errors


def _run_check_mode(
    out_path: pathlib.Path,
    output_md: str,
    errors: list[str],
    spec_count: int,
) -> int:
    all_errors = list(errors)
    if not out_path.exists() or out_path.read_text(encoding="utf-8") != output_md:
        all_errors.append("spec/TRACEABILITY.md is out of date; run: python3 .github/scripts/spec-traceability.py")
    if all_errors:
        for err in all_errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1
    print(f"Spec traceability check PASSED ({spec_count} specs verified).")
    return 0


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
    errors = _collect_validation_errors(specs, unknown_refs, verified_by_errors)

    out_path = SPEC_DIR / "TRACEABILITY.md"
    if args.check:
        return _run_check_mode(out_path, output_md, errors, len(specs))

    out_path.write_text(output_md, encoding="utf-8")
    print(f"Wrote {out_path.relative_to(ROOT)} ({len(specs)} specs indexed).")
    for err in errors:
        print(f"WARNING: {err}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
