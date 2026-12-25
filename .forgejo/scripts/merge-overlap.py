#!/usr/bin/env python3
"""Do the commits main received since a pull request's validation touch what that pull request builds?

Usage: merge-overlap.py <validated base> <new base> <validated head>

The merge-bot's push mode (Vidocq/ci, merge-bot/push-mode.sh) runs it from main, in a checkout of the pull request
rebased onto main, before it pushes the rebased head to main without validating it again. Exit 0: nothing in common,
push. Exit 1: both sides changed the same module, so the rebased head is validated again first; the output names them.

The rule: both sides changed a file of the same module (a file belongs to the nearest folder holding a pom.xml, the
root's for a file outside every module). A pom.xml that other modules name as their <parent> counts as a change of
every module that inherits from it, down the whole chain: the root pom or vidocq-parent changed on one side meets any
module on the other. The files gitflow-incremental-builder ignores (gib.excludePathsMatching in .mvn/maven.config:
documentation, .forgejo/ and api-inventory-excludes.txt) count for neither side.

Why not every module downstream of each side: the runtime's integration tests and the coverage modules depend on
nearly everything, so two pull requests nearly always meet there. On the 36 pull requests merged from 2026-12-03 to
2026-12-05, each against the one merged before it, that rule validated 33 again, "one side depends on the other" 29,
this one 11 (the maintainer's choice, 2026-12-05). A change on one side that breaks the other through a dependency
(an API removed upstream, still used downstream) is not seen here: main's build sees it.

A pom.xml under a src/ folder (a test fixture, a TCK resource) is not a module of the reactor.
"""
import re
import subprocess
import sys
from collections import defaultdict, deque
from pathlib import Path

IGNORED = re.compile(r"(.*\.md|.*\.adoc|.*/docs/.*|\.forgejo/.*|api-inventory-excludes\.txt)")
ARTIFACT = re.compile(r"<artifactId>\s*([^<\s]+)\s*</artifactId>")
SHOWN = 8


def changed(a, b):
    out = subprocess.run(["git", "diff", "--name-only", f"{a}...{b}"], capture_output=True, text=True, check=True)
    return [f for f in out.stdout.splitlines() if f and not IGNORED.fullmatch(f)]


def own_artifact(text):
    """The project's artifactId: the first one outside <parent>."""
    body = re.sub(r"<parent>.*?</parent>", "", text, count=1, flags=re.S)
    match = ARTIFACT.search(body)
    return match.group(1) if match else None


def reactor(root):
    """{module folder: set of the folders of the modules naming it as their <parent>}, relative to root ("." for the
    root)."""
    folders, names, text = {}, {}, {}
    for pom in root.rglob("pom.xml"):
        rel = pom.parent.relative_to(root)
        if "src" in rel.parts or "target" in rel.parts or any(p.startswith(".") for p in rel.parts):
            continue
        content = pom.read_text(encoding="utf-8", errors="replace")
        artifact = own_artifact(content)
        if artifact:
            folder = rel.as_posix() if rel.parts else "."
            folders[artifact] = folder
            names[folder] = artifact
            text[folder] = content
    children = defaultdict(set)
    for folder, content in text.items():
        parent = re.search(r"<parent>.*?</parent>", content, flags=re.S)
        named = ARTIFACT.search(parent.group(0)) if parent else None
        if named and named.group(1) in folders and folders[named.group(1)] != folder:
            children[folders[named.group(1)]].add(folder)
    return {folder: children[folder] for folder in names}


def module_of(path, modules):
    parts = path.split("/")[:-1]
    while parts:
        folder = "/".join(parts)
        if folder in modules:
            return folder
        parts.pop()
    return "."


def touched(files, children):
    """The modules the files change: a file's module, and for a parent pom.xml every module inheriting from it."""
    modules, todo = set(), deque()
    for f in files:
        module = module_of(f, children)
        modules.add(module)
        if f == ("pom.xml" if module == "." else module + "/pom.xml"):
            todo.append(module)
    while todo:
        for child in children.get(todo.popleft(), ()):
            if child not in modules:
                modules.add(child)
                todo.append(child)
    return modules


def main(argv):
    if len(argv) != 3:
        print(__doc__.splitlines()[2], file=sys.stderr)
        return 2
    validated_base, new_base, validated_head = argv
    children = reactor(Path.cwd())
    base_files = changed(validated_base, new_base)
    pr_files = changed(validated_base, validated_head)
    if not base_files:
        print("main received documentation only since the validation")
        return 0
    if not pr_files:
        print("the pull request changes documentation only")
        return 0
    base = touched(base_files, children)
    pr = touched(pr_files, children)
    common = sorted(base & pr)
    if common:
        shown = ", ".join(common[:SHOWN]) + (f" and {len(common) - SHOWN} more" if len(common) > SHOWN else "")
        print(f"main and this pull request both changed {len(common)} module(s): {shown}")
        return 1
    print(f"main changed {len(base)} module(s), this pull request {len(pr)}: none in common")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
