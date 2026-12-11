#!/usr/bin/env python3
"""Which Open Liberty integration test modules does a pull request leave to the nightly build?

Usage: git diff --name-only <merge base> HEAD | liberty-its.py [<reactor root>]

Prints `exclude=<list>` for $GITHUB_OUTPUT: the `*-it-openliberty` modules the pull request build leaves out, as a
`-pl` list (`!path,!path`), empty when it runs them all. The nightly build runs every one of them, and says so on Slack
when one fails, as it does for the TCKs.

Each one deploys a brick on Open Liberty, as its Reference page tells users to ("Deploying on an application server"):
what it checks breaks when the brick's dependencies change, rarely otherwise. It stays in the pull request build when
the pull request changes:
- a file of the module itself;
- a pom.xml of the same component (its dependencies, the exclusions the Reference page lists);
- the root pom or vidocq-parent/pom.xml, which manages the Liberty plugin and its configuration.
"""
import sys
from pathlib import Path

SUFFIX = "-it-openliberty"
EVERY_MODULE = {"pom.xml", "vidocq-parent/pom.xml"}


def modules(root):
    """The folders of the Open Liberty integration test modules, relative to root, sorted."""
    found = []
    for pom in root.rglob("pom.xml"):
        rel = pom.parent.relative_to(root)
        if rel.name.endswith(SUFFIX) and not {"src", "target"} & set(rel.parts):
            found.append(rel.as_posix())
    return sorted(found)


def component(module):
    """The component folder of a module: the folder above its `*-it-other-containers` grouping folder, else its
    parent."""
    parent = Path(module).parent
    if parent.name.endswith("-it-other-containers"):
        parent = parent.parent
    return parent.as_posix()


def kept(module, changed):
    if EVERY_MODULE & set(changed):
        return True
    comp = component(module) + "/"
    return any(f.startswith(module + "/") or (f.startswith(comp) and f.endswith("pom.xml")) for f in changed)


def left_out(root, changed):
    return [m for m in modules(root) if not kept(m, changed)]


def main(argv):
    root = Path(argv[1]) if len(argv) > 1 else Path.cwd()
    changed = [line.strip() for line in sys.stdin if line.strip()]
    out = left_out(root, changed)
    print("exclude=" + ",".join("!" + m for m in out))
    print(f"Open Liberty integration tests: {len(modules(root)) - len(out)} run, {len(out)} left to the nightly build",
          file=sys.stderr)


if __name__ == "__main__":
    main(sys.argv)
