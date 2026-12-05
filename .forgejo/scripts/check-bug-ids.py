#!/usr/bin/env python3
"""Fails when a pull request adds a bug id that another entry already holds.

Usage: check-bug-ids.py BASE [HEAD [TIP]]   (git revisions; HEAD defaults to HEAD)

A bug id (`BUG-YYYYMMDD-NN`, the heading of an entry of a BUG.md) is unique across the monorepo and the repositories
around it (workspace AGENTS.md). Several sessions pick ids at the same time, and two picked the same one twice on
2026-12-05 (BUG-20261205-91 for Dirac and Chappe, BUG-20261205-95 for Vauban and Dirac). The ids of every BUG.md at
BASE and at HEAD are counted: an id that has more headings at HEAD than at BASE, and more than one at HEAD, was added
next to an entry that holds it already. Take the next free id. The ids that were already duplicated at BASE, from
before the monorepo, when each repository numbered its own bugs, fail nothing.

TIP, for a pull request, is the target branch as it is now, ahead of BASE (the merge base): an id the pull request adds
must not be the heading of an entry there either, which another pull request merged since. Two pull requests still
open with the same new id both pass: main's build runs this check after each push, and warns.

Exits 1 and names each such id with its files, 0 otherwise.
"""
import re
import subprocess
import sys
from collections import Counter, defaultdict

HEADING = re.compile(r"^#{2,4}\s+(BUG-\d{8}-\d+)\b", re.M)


def headings(rev):
    """{id: [file, ...]} of the headings of every BUG.md at the revision."""
    files = subprocess.run(["git", "ls-tree", "-r", "--name-only", rev], capture_output=True, text=True,
                           check=True).stdout.split()
    found = defaultdict(list)
    for name in files:
        if name == "BUG.md" or name.endswith("/BUG.md"):
            text = subprocess.run(["git", "show", f"{rev}:{name}"], capture_output=True, text=True,
                                  check=True).stdout
            for bug in HEADING.findall(text):
                found[bug].append(name)
    return found


def main(argv):
    if not 1 <= len(argv) <= 3:
        print(__doc__.splitlines()[2], file=sys.stderr)
        return 2
    base, head = argv[0], argv[1] if len(argv) >= 2 else "HEAD"
    before = Counter({bug: len(where) for bug, where in headings(base).items()})
    after = headings(head)
    clashes = {bug: after[bug] for bug, where in after.items() if len(where) > 1 and len(where) > before[bug]}
    if len(argv) == 3:
        tip = headings(argv[2])
        for bug, where in after.items():
            if len(where) > before[bug] and len(tip.get(bug, ())) > before[bug]:
                clashes.setdefault(bug, sorted(set(where) | set(tip[bug])))
    for bug in sorted(clashes):
        print(f"::error title=Bug id::{bug} is the heading of more than one entry "
              f"({', '.join(sorted(clashes[bug]))}): give the new one the next free id")
    print(f"{len(after)} bug ids, {len(clashes)} added where another entry holds them already")
    return 1 if clashes else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
