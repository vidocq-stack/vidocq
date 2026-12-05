#!/usr/bin/env python3
"""Fails when a module compiles with an annotation processor of the reactor that Maven does not build before it.

Usage: check-processor-order.py EFFECTIVE_POM_XML
  (./mvnw -q -Dgib.disable=true help:effective-pom -Doutput=EFFECTIVE_POM_XML, with the profiles to check)

Maven orders the reactor by dependencies, plugins and plugin dependencies, not by <annotationProcessorPaths>. A
module that names a processor of the reactor in that list, without the processor being upstream of it otherwise,
compiles before its processor in a parallel build (-T): it fails on an empty repository, or compiles with an older
processor from the repository. In a sequential build it only works while the modules are declared in the right
order. The fix is a dependency of the maven-compiler-plugin on the processor, type pom, with every transitive
dependency excluded: it orders the reactor, and touches neither the module's classpath nor its published pom.

Reads the effective poms (each module after inheritance) and prints every such module with its processor.
Exits 1 when there is one, 0 otherwise, 2 when the file cannot be read.
"""
import re
import sys
import xml.etree.ElementTree as ET

NS = "{http://maven.apache.org/POM/4.0.0}"


def text(element, name):
    child = element.find(NS + name)
    return child.text.strip() if child is not None and child.text else None


def read(path):
    """{artifactId: (upstream artifactIds, processor artifactIds)} of every project in the effective pom."""
    content = open(path, encoding="utf-8").read()
    projects = {}
    for block in re.findall(r"<project\b.*?</project>", content, re.S):
        root = ET.fromstring(block)
        artifact = text(root, "artifactId")
        upstream, processors = set(), set()
        parent = root.find(NS + "parent")
        if parent is not None:
            upstream.add(text(parent, "artifactId"))
        for dep in root.findall(f"{NS}dependencies/{NS}dependency"):
            upstream.add(text(dep, "artifactId"))
        for plugin in root.findall(f"{NS}build/{NS}plugins/{NS}plugin"):
            upstream.add(text(plugin, "artifactId"))
            for dep in plugin.findall(f"{NS}dependencies/{NS}dependency"):
                upstream.add(text(dep, "artifactId"))
            for path in plugin.iter(NS + "path"):
                processors.add(text(path, "artifactId"))
        projects[artifact] = (upstream, processors)
    return projects


def missing(projects):
    """[(module, processor)]: a processor of the reactor the module compiles with, not upstream of it."""
    edges = {m: {u for u in up if u in projects and u != m} for m, (up, _) in projects.items()}
    closure = {}

    def above(module):
        if module not in closure:
            closure[module] = set()
            for u in edges[module]:
                closure[module] |= {u} | above(u)
        return closure[module]

    return sorted((m, p) for m, (_, procs) in projects.items() for p in procs
                  if p in projects and p != m and p not in above(m))


def main(argv):
    if len(argv) != 1:
        print(__doc__.splitlines()[2], file=sys.stderr)
        return 2
    try:
        projects = read(argv[0])
    except (OSError, ET.ParseError) as err:
        print(f"cannot read {argv[0]}: {err}", file=sys.stderr)
        return 2
    found = missing(projects)
    for module, processor in found:
        print(f"::error title=Processor build order::{module} compiles with {processor}, which Maven does not build "
              f"before it: add {processor} to the dependencies of its maven-compiler-plugin (type pom, every "
              f"transitive dependency excluded), next to its <annotationProcessorPaths>")
    print(f"{len(projects)} modules, {len(found)} compiling with a processor Maven does not build before them")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
