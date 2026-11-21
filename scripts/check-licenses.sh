#!/usr/bin/env bash
# Copyright 2026 3eAI Labs Ltd
# SPDX-License-Identifier: BUSL-1.1
#
# check-licenses.sh — licence gate for the engine (BUSL-1.1, AGPL-3.0-only four years after each version) and the
# client and worker libraries, the wire contract and the API signatures (Apache-2.0).
#
#   1. every source file carries the copyright line and the SPDX identifier of the directory it belongs to
#   2. every third-party runtime dependency of the engine has a licence that allows the Business Source License, a
#      commercial licence and AGPL-3.0-only, the Change License; a GPL-family dependency would rule the first two out
#   3. every third-party runtime dependency of the libraries has a permissive licence, since applications of any
#      licence link them
#   4. the libraries depend on nothing of the engine
#
#   5. deploy/image/THIRD-PARTY.txt lists every third-party library the image ships with its licence, and the
#      licence's text is in licenses/
#
# Usage: scripts/check-licenses.sh [tree]     (default: the tree this script is in)   exit 0 = PASS, 1 = FAIL
#        INVENTORY=write scripts/check-licenses.sh   writes deploy/image/THIRD-PARTY.txt from the dependencies
# MVN overrides the Maven command; MAVEN_REPO the local repository the POMs are read from.
set -euo pipefail
TREE="$(cd "${1:-$(dirname "${BASH_SOURCE[0]}")/..}" && pwd)"
MVN="${MVN:-mvn}"
MAVEN_REPO="${MAVEN_REPO:-$HOME/.m2/repository}"
ENGINE_ALLOWED="Apache-2.0 MIT BSD-2-Clause BSD-3-Clause ISC MPL-2.0 Bouncy-Castle"
LIBRARY_ALLOWED="Apache-2.0 MIT BSD-2-Clause BSD-3-Clause ISC Bouncy-Castle"
OWN_GROUP=com.3eai
COPYRIGHT='Copyright 2026 3eAI Labs Ltd'
fail=0
ok() { echo "PASS: $*"; }
ko() { echo "FAIL: $*"; fail=1; }

# The file types that carry a header; JSON, Markdown, API signatures, licence texts and ignore files carry none.
sources() {
  find "$@" \( -name target -o -name .git \) -prune -o -type f \
    \( -name '*.java' -o -name '*.xml' -o -name '*.properties' -o -name '*.yaml' -o -name '*.yml' \
       -o -name '*.sh' -o -name Dockerfile \) -print
}

header() { # header <SPDX id> <path>...
  local id="$1"; shift
  local present=() missing=""
  for p in "$@"; do [ -e "$TREE/$p" ] && present+=("$TREE/$p"); done
  [ "${#present[@]}" -eq 0 ] && { ko "no files found for the $id header in: $*"; return; }
  while IFS= read -r f; do
    if ! grep -q "$COPYRIGHT" "$f" || ! grep -Eq "SPDX-License-Identifier: ${id//./\\.}( -->)?\$" "$f"; then
      missing+="${f#"$TREE"/}"$'\n'
    fi
  done < <(sources "${present[@]}")
  if [ -z "$missing" ]; then ok "the $id header on every source file of: $*"
  else ko "files without the copyright line and the $id header:"; printf '  %s\n' $missing; fi
}

header BUSL-1.1 engine deploy/image scripts/check-licenses.sh .github/workflows/ci.yml .github/workflows/cla.yml
header Apache-2.0 client worker reactor docs/03_architecture/api docs/04_design/api

# The runtime dependencies of each module, resolved through the reactor so that an empty local repository works.
lists="$(mktemp -d)"; trap 'rm -rf "$lists"' EXIT
if ! $MVN -B -ntp -q -f "$TREE/reactor/pom.xml" -DskipTests -Djacoco.skip=true -Dspotbugs.skip=true \
     compile dependency:list -DincludeScope=runtime -DexcludeTransitive=false \
     -DoutputFile="target/deps-runtime.txt" -DappendOutput=false >"$lists/mvn.log" 2>&1; then
  ko "the dependency list could not be made:"; tail -20 "$lists/mvn.log"
else
  python3 - "$TREE" "$MAVEN_REPO" "$OWN_GROUP" "$ENGINE_ALLOWED" "$LIBRARY_ALLOWED" "${INVENTORY:-check}" <<'EOF' \
    || fail=1
import re, sys
from pathlib import Path

tree, repo, own = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3]
allowed = {"engine": set(sys.argv[4].split()), "client": set(sys.argv[5].split()), "worker": set(sys.argv[5].split())}

# Licence names as POMs write them, to SPDX identifiers.
NAMES = [
    (r"apache.*2", "Apache-2.0"),
    (r"^mit\b|the mit license", "MIT"),
    (r"bsd.*(2|two)[- ]clause|simplified bsd", "BSD-2-Clause"),
    (r"bsd.*(3|three)[- ]clause|new bsd|revised bsd|^bsd$|bsd license", "BSD-3-Clause"),
    (r"^isc\b", "ISC"),
    (r"mozilla public license.*2|mpl.?2", "MPL-2.0"),
    (r"bouncy castle", "Bouncy-Castle"),
]

def spdx(name):
    n = name.strip().lower()
    for pattern, ident in NAMES:
        if re.search(pattern, n):
            return ident
    return "UNKNOWN(" + name.strip() + ")"

def tag(text, name):
    m = re.search(r"<%s>\s*([^<]*?)\s*</%s>" % (name, name), text)
    return m.group(1) if m else None

def licences(group, artifact, version, seen=0):
    pom = repo / Path(*group.split(".")) / artifact / version / f"{artifact}-{version}.pom"
    if not pom.is_file() or seen > 10:
        return None
    text = re.sub(r"<!--.*?-->", "", pom.read_text(encoding="utf-8", errors="replace"), flags=re.S)
    block = re.search(r"<licenses>(.*?)</licenses>", text, re.S)
    if block:
        names = re.findall(r"<name>\s*([^<]*?)\s*</name>", block.group(1))
        if names:
            return names
    parent = re.search(r"<parent>(.*?)</parent>", text, re.S)
    if parent:
        p = parent.group(1)
        return licences(tag(p, "groupId"), tag(p, "artifactId"), tag(p, "version"), seen + 1)
    return None

failed = False
inventory = []
for module in ("client", "worker", "engine"):
    listing = tree / module / "target" / "deps-runtime.txt"
    if not listing.is_file():
        print(f"FAIL: {module}: no dependency list at {listing}"); failed = True; continue
    deps = re.findall(r"^\s+([\w.\-]+):([\w.\-]+):(?:[\w.\-]+:)?(?:[\w.\-]+:)?([\w.\-]+):(?:compile|runtime)",
                      listing.read_text(), re.M)
    bad = []
    print(f"{module} runtime dependencies:")
    for group, artifact, version in sorted(set(deps)):
        if group == own:
            if module != "engine" and artifact == "zoumadi-engine":
                bad.append(f"{group}:{artifact}:{version} is the engine")
            continue
        names = licences(group, artifact, version)
        idents = sorted({spdx(n) for n in names}) if names else ["UNKNOWN(no licence in the POM or its parents)"]
        print(f"  {group}:{artifact}:{version}  {', '.join(idents)}")
        if module == "engine":
            inventory.append((f"{artifact}-{version}.jar", f"{group}:{artifact}:{version}", idents))
        # A dependency offered under several licences passes when one of them is allowed.
        if not any(i in allowed[module] for i in idents):
            bad.append(f"{group}:{artifact}:{version} {', '.join(idents)}")
    if bad:
        failed = True
        print(f"FAIL: {module}: dependencies outside {' '.join(sorted(allowed[module]))}:")
        for b in bad:
            print("  " + b)
    else:
        print(f"PASS: {module}: every third-party runtime dependency is within {' '.join(sorted(allowed[module]))}")

# The image's inventory of the libraries it ships, and the text of each licence named in it.
HEAD = """Third-party libraries the image ships in /opt/zoumadi/lib, each with its licence. The licence texts are in
/usr/share/licenses/third-party/licenses/. Where a library's jar carries its own LICENSE or NOTICE file, the image
holds it under /usr/share/licenses/third-party/<jar>/META-INF/. Made by scripts/check-licenses.sh.

"""
lines, missing = [], []
for jar, coords, idents in sorted(inventory):
    texts = [f"licenses/{i}.txt" for i in idents]
    missing += [t for t in texts if not (tree / t).is_file()]
    lines.append(f"{jar}  {coords}  {', '.join(idents)}  {', '.join(texts)}")
expected = HEAD + "\n".join(lines) + "\n"
target = tree / "deploy" / "image" / "THIRD-PARTY.txt"
if sys.argv[6] == "write":
    target.write_text(expected)
    print(f"wrote {target}")
if missing:
    failed = True
    print("FAIL: licence texts missing from licenses/: " + " ".join(sorted(set(missing))))
if not target.is_file() or target.read_text() != expected:
    failed = True
    print("FAIL: deploy/image/THIRD-PARTY.txt does not list the engine's runtime libraries as they are; "
          "run INVENTORY=write scripts/check-licenses.sh")
else:
    print(f"PASS: deploy/image/THIRD-PARTY.txt lists the {len(lines)} libraries the image ships, each licence's text in licenses/")
sys.exit(1 if failed else 0)
EOF
fi

if [ "$fail" -eq 0 ]; then echo "check-licenses: PASS"; else echo "check-licenses: FAIL"; exit 1; fi
