#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The rebuild script changes the committed bundles only when the right compiler has built every one of them.
set -euo pipefail
repo_root="$(cd "$(dirname "$0")/.." && pwd)"
probe="$(mktemp -d)"
trap 'rm -rf "$probe"' EXIT
fixtures=services/automation/src/test/resources/compiled-bundles-current
sample=packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero/hartland
pin="$(awk -F '"' '/^tatrman-grammar[[:space:]]*=/ { print $2 }' "$repo_root/gradle/libs.versions.toml")"

commit() { git -C "$1" -c user.name=selftest -c user.email=selftest@invalid commit -q -m probe; }

server="$probe/server"
mkdir -p "$server/scripts" "$server/gradle" "$server/$fixtures"
cp "$repo_root/scripts/rebuild-automation-fixtures.sh" "$server/scripts/"
cp "$repo_root/gradle/libs.versions.toml" "$server/gradle/"
cp -R "$repo_root/$fixtures/." "$server/$fixtures/"
git -C "$server" init -q
git -C "$server" add -A
commit "$server"

core="$probe/core"
mkdir -p "$core/$sample"/{model,queries,worlds,automation,workflows,recipes,rules}
for folder in model queries worlds automation; do echo "model probe" > "$core/$sample/$folder/probe.ttrm"; done
echo "workflow from_the_tag {}" > "$core/$sample/workflows/from_the_tag.ttrp"
echo "recipe {}" > "$core/$sample/recipes/recipe_of_the_tag.ttrp"
echo "rules of_the_tag() {}" > "$core/$sample/rules/of_the_tag.ttrp"
git -C "$core" init -q
git -C "$core" add -A
commit "$core"

cat > "$probe/ttrp" <<'CLI'
#!/usr/bin/env bash
set -euo pipefail
if [ "$1" = --version ]; then
    echo "ttrp $PROBE_VERSION"
    exit 0
fi
name="$(basename "$2" .ttrp)"
[ "$name" != "$PROBE_BROKEN" ] || exit 1
# A recipe is compiled with the rule sets beside it: those of the tag and those of the texts.
[ -f "$(dirname "$2")/../rules/of_the_tag.ttrp" ] && [ -f "$(dirname "$2")/../rules/line_band.ttrp" ] || exit 1
mkdir -p "$4/$name.bundle"
echo "{}" > "$4/$name.bundle/manifest.json"
CLI
chmod +x "$probe/ttrp"

refused() {
    if bash "$server/scripts/rebuild-automation-fixtures.sh" "$probe/ttrp" "$core" > "$probe/output" 2>&1; then
        echo "FAIL: $1 did not stop the rebuild" >&2
        exit 1
    fi
    [ -z "$(git -C "$server" status --porcelain)" ] || { echo "FAIL: $1 left the bundles changed" >&2; exit 1; }
    echo "PASS: $1 stops the rebuild, and the bundles are untouched"
}

export PROBE_VERSION="$pin" PROBE_BROKEN=
refused "a checkout without the tag"
git -C "$core" tag "grammar/v$pin"
PROBE_VERSION=0.0.1 refused "another compiler"
PROBE_BROKEN=rate_steps refused "a text that does not build"
PROBE_BROKEN=line_fits refused "a recipe that does not build"

bash "$server/scripts/rebuild-automation-fixtures.sh" "$probe/ttrp" "$core"
[ -f "$server/$fixtures/automation/from_the_tag/from_the_tag.bundle/manifest.json" ]
[ -f "$server/$fixtures/automation/ask_agent/ask_agent.bundle/manifest.json" ]
[ -f "$server/$fixtures/automation/recipe_of_the_tag/recipe_of_the_tag.bundle/manifest.json" ]
[ -f "$server/$fixtures/automation/line_fits/line_fits.bundle/manifest.json" ]
[ ! -e "$server/$fixtures/automation/release_order" ]
[ -f "$server/$fixtures/README.md" ]
echo "PASS: every text is built and replaces what was there"
