#!/usr/bin/env bash
# Verifies that the version numbers hardcoded across the documentation stay in
# sync with the reactor's actual version, instead of drifting silently the way
# docs/en/antora.yml and README_EN.md did (0.3.0-SNAPSHOT documented as the
# current snapshot while 0.4.0-SNAPSHOT had already shipped; 0.2.0 documented
# as the latest release while 0.3.0 had already been released to Central).
#
# Run from the repository root. Exits non-zero on the first mismatch found so
# it can gate CI (see .forgejo/workflows/pr.yml, unconditional step — it must
# run even on docs-only PRs, which is exactly where this class of bug creeps in).
set -euo pipefail
cd "$(dirname "$0")"

fail() { echo "check-doc-versions: $*" >&2; exit 1; }

# 1. Reactor version, straight from the root pom.xml.
POM_VERSION=$(python3 - <<'PY'
import re, sys, xml.etree.ElementTree as ET
root = ET.parse("pom.xml").getroot()
ns = root.tag[1:].split("}", 1)[0] if root.tag.startswith("{") else ""
v = root.find(f"{{{ns}}}version") if ns else root.find("version")
if v is None or not v.text:
    sys.exit("root <version> not found")
print(v.text.strip())
PY
)
[[ "$POM_VERSION" == *-SNAPSHOT ]] || fail "pom.xml version '$POM_VERSION' is not a -SNAPSHOT; is this script running against a release tag by mistake?"

# 2. docs/en/antora.yml attributes must track that same version.
ANTORA=docs/en/antora.yml
PROJECT_VERSION=$(sed -nE 's/^[[:space:]]*project-version:[[:space:]]*([^[:space:]]+)[[:space:]]*$/\1/p' "$ANTORA")
RELEASE_VERSION=$(sed -nE 's/^[[:space:]]*release-version:[[:space:]]*([^[:space:]]+)[[:space:]]*$/\1/p' "$ANTORA")
[[ -n "$PROJECT_VERSION" ]] || fail "'project-version' attribute not found in $ANTORA"
[[ -n "$RELEASE_VERSION" ]] || fail "'release-version' attribute not found in $ANTORA"
[[ "$PROJECT_VERSION" == "$POM_VERSION" ]] || fail "$ANTORA: project-version ($PROJECT_VERSION) != pom.xml version ($POM_VERSION) — update $ANTORA on every version bump"
[[ "$RELEASE_VERSION" != *-SNAPSHOT ]] || fail "$ANTORA: release-version ($RELEASE_VERSION) must be a released version, not a SNAPSHOT"

# release-version must be strictly older than the in-dev project-version
# (compares as tuples of ints, e.g. 0.3.0 < 0.4.0-SNAPSHOT -> (0,3,0,1,0) < (0,4,0,1,0)).
# A release candidate x.y.z-RCn ranks below x.y.z, so 0.4.0-RC1 < 0.4.0-SNAPSHOT.
python3 - "$RELEASE_VERSION" "$PROJECT_VERSION" <<'PY'
import re, sys
def tup(v):
    v = re.sub(r"-SNAPSHOT$", "", v)
    m = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)(?:-RC(\d+))?", v)
    if not m:
        sys.exit(f"unsupported version format: {v}")
    base = tuple(int(g) for g in m.groups()[:3])
    return base + ((0, int(m.group(4))) if m.group(4) else (1, 0))
release, project = sys.argv[1], sys.argv[2]
if tup(release) >= tup(project):
    sys.exit(f"release-version ({release}) must be older than project-version ({project})")
PY

# 3. README_EN.md pins the vidocq-runtime-maven-plugin example to the latest
#    *released* version — it must match release-version (it is plain Markdown,
#    so it cannot use the Antora {release-version} attribute directly).
README=README_EN.md
README_PINNED=$(sed -nE 's#.*<version>([0-9]+\.[0-9]+\.[0-9]+(-RC[0-9]+)?)</version>.*#\1#p' "$README" | head -1)
[[ -n "$README_PINNED" ]] || fail "no pinned <version> found in $README's vidocq-runtime-maven-plugin snippet"
[[ "$README_PINNED" == "$RELEASE_VERSION" ]] || fail "$README pins vidocq-runtime-maven-plugin to $README_PINNED, but the latest released version is $RELEASE_VERSION"

# 4. Example poms must reference ${project.version} for their Docker image
#    tags, never a hardcoded literal that will inevitably fall out of date.
while IFS= read -r -d '' pom; do
  if grep -qE '<imageTag>vidocq/[a-zA-Z-]+:[0-9]+\.[0-9]+\.[0-9]+' "$pom"; then
    fail "$pom hardcodes a version in <imageTag> — use \${project.version} instead"
  fi
done < <(find vidocq-runtime-examples -maxdepth 2 -name pom.xml -print0)

# 5. SECURITY.md decides which lines receive fixes, not the version being built.
# Markdown ends each row with a pipe. AsciiDoc starts each cell with one, even
# when the text of the cell continues on the next line.
python3 - <<'PY'
from pathlib import Path
import re, sys

def support_table(path, marker):
    text = Path(path).read_text(encoding="utf-8")
    _, heading, rest = text.partition(f"\n{marker} Supported versions\n")
    if not heading:
        sys.exit(f"check-doc-versions: missing Supported versions section in {path}")
    section = rest.partition(f"\n{marker} ")[0]
    if marker == "==":
        parts = section.split("|===")
        if len(parts) != 3:
            sys.exit(f"check-doc-versions: expected one Supported versions table in {path}")
        table = parts[1]
    else:
        table = "\n".join(line.rstrip().removesuffix("|") for line in section.splitlines()
                          if line.startswith("|") and not re.fullmatch(r"\|[-:| ]+", line))
    cells = [" ".join(cell.split()) for cell in table.split("|")[1:]]
    if len(cells) < 4 or len(cells) % 2 or not all(cells):
        sys.exit(f"check-doc-versions: missing or malformed Supported versions table in {path}")
    return list(zip(cells[::2], cells[1::2]))

page = "docs/en/modules/ROOT/pages/security.adoc"
policy = support_table("SECURITY.md", "##")
published = support_table(page, "==")
if published != policy:
    sys.exit(f"check-doc-versions: {page}: Supported versions must match SECURITY.md\n"
             f"  expected: {policy}\n  found:    {published}")
PY

echo "check-doc-versions: OK (project-version=$POM_VERSION, release-version=$RELEASE_VERSION)"
