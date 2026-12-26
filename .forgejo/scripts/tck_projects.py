"""The TCK runner projects a component's root pom declares, for tck-nightly.yml.

`ci.tck.projects` lists Maven projects (reactor paths, comma-separated), each run with -Ptck. The
property was named `ci.tck.modules` before #764 (in identifiers, "module" means a Java module): the
old name is still read when the new one is missing, with a warning, and ignored, with a warning,
when both are set. The fallback goes once no pom uses the old name.

Tests: tck-projects-test.py.
"""
import xml.etree.ElementTree as ET

NEW = "ci.tck.projects"
OLD = "ci.tck.modules"


def read(pom_path):
    """-> (the runner project paths, a warning or None)."""
    root = ET.parse(pom_path).getroot()
    props = {}
    for el in root:
        if el.tag.split("}")[-1] == "properties":
            for p in el:
                if isinstance(p.tag, str):
                    props[p.tag.split("}")[-1]] = (p.text or "").strip()
    warning = None
    if NEW in props:
        value = props[NEW]
        if OLD in props:
            warning = f"{pom_path} declares both {NEW} and {OLD}: {OLD} is ignored, remove it"
    elif OLD in props:
        value = props[OLD]
        warning = (f"{pom_path} declares {OLD}, renamed {NEW} (#764): rename the property, "
                   f"the old name will stop being read")
    else:
        value = ""
    return [m.strip() for m in value.split(",") if m.strip()], warning
