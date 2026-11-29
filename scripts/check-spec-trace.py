#!/usr/bin/env python3
"""Constitution VI: every FR/SC in a spec is named by at least one automated test.

For each specs/NNN-*/spec.md, collects requirement IDs (FR-NNN, SC-NNN) and looks for "NNN/ID" in test sources
(any path containing /src/test/ or ending in .test.ts / .test.tsx / _test.py). IDs that need a person's
environment can be declared in that spec's tasks.md test catalogue as a row "| SC-003 | manual: why |".

Exit code 0 when every ID is covered, 1 otherwise. Usage: scripts/check-spec-trace.py [spec-number ...]
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
ID = re.compile(r"\*\*((?:FR|SC)-\d{3}):?\*\*")
SKIP_DIRS = {"node_modules", "target", ".git", "dist", "build"}


def test_files():
    for p in ROOT.rglob("*"):
        if any(part in SKIP_DIRS for part in p.parts) or not p.is_file():
            continue
        s = p.as_posix()
        if "/src/test/" in s or s.endswith((".test.ts", ".test.tsx", "_test.py")):
            yield p


def main(argv):
    wanted = set(argv[1:])
    corpus = "\n".join(f.read_text(errors="ignore") for f in test_files())
    failed = False
    for spec in sorted(ROOT.glob("specs/[0-9][0-9][0-9]-*/spec.md")):
        number = spec.parent.name[:3]
        if wanted and number not in wanted:
            continue
        ids = sorted(set(ID.findall(spec.read_text())))
        tasks = spec.parent / "tasks.md"
        manual = set()
        if tasks.exists():
            # Only a catalogue row of the form "| SC-003 | manual: ... |" declares an ID manual, so mentioning
            # another ID in that row's text can't exempt it.
            for line in tasks.read_text().splitlines():
                cells = [c.strip() for c in line.strip().strip("|").split("|")]
                if len(cells) >= 2 and re.fullmatch(r"(?:FR|SC)-\d{3}", cells[0]) \
                        and cells[1].lower().startswith("manual"):
                    manual.add(cells[0])
        missing = [i for i in ids if f"{number}/{i}" not in corpus and i not in manual]
        covered = len(ids) - len(missing)
        print(f"spec {spec.parent.name}: {covered}/{len(ids)} requirement IDs covered"
              + (f" ({len(manual & set(ids))} manual)" if manual & set(ids) else ""))
        for i in missing:
            print(f"  MISSING test for {number}/{i}")
        failed |= bool(missing)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
