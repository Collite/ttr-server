#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Rebuild services/automation/src/test/resources/compiled-bundles-current: the bundles `ttrp build` makes of the sample workflows of
# Collite/ttr-core at the tag of this repository's grammar pin, and of the texts beside them in texts/.
#
#   scripts/rebuild-automation-fixtures.sh <ttrp-cli> <checkout of Collite/ttr-core>
#
# The CLI is org.tatrman:ttrp-cli:<pin>:dist@zip in the Maven registry this build takes org.tatrman from. The result is
# committed and never edited by hand. `compiled-bundles` beside it is not rebuilt: it stays as compiler 0.23.0 made it.
set -euo pipefail

usage="usage: $0 <ttrp-cli> <checkout of Collite/ttr-core>"
cli="${1:?$usage}"
core="${2:?$usage}"
repo_root="$(cd "$(dirname "$0")/.." && pwd)"
target="$repo_root/services/automation/src/test/resources/compiled-bundles-current"
pin="$(awk -F '"' '/^tatrman-grammar[[:space:]]*=/ { print $2 }' "$repo_root/gradle/libs.versions.toml")"
tag="grammar/v$pin"
sample="packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero/hartland"

if [ "$("$cli" --version)" != "ttrp $pin" ]; then
    echo "the compiler must be the grammar pin's, $pin" >&2
    exit 1
fi
git -C "$core" rev-parse --verify --quiet "refs/tags/$tag^{commit}" > /dev/null || {
    echo "$core has no tag $tag" >&2
    exit 1
}

scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
project="$scratch/project"
texts="$project/models/hartland"
commit="$scratch/commit"
mkdir -p "$project/models" "$commit/model/queries" "$commit/model/worlds" "$commit/automation"
git -C "$core" archive "refs/tags/$tag" "$sample" | tar -x -C "$scratch"
mv "$scratch/$sample" "$texts"
cp "$target/texts/"*.ttrp "$texts/workflows/"
cp "$target/texts/"*.ttrm "$texts/automation/"
cp "$target/texts/recipes/"*.ttrp "$texts/recipes/"
cp "$target/texts/rules/"*.ttrp "$texts/rules/"
printf '[ttrp]\nworld = "hartland.worlds.hero"\n' > "$project/modeler.toml"

# As a commit of a model repository has them.
cp "$texts/model/"*.ttrm "$commit/model/"
cp "$texts/queries/"*.ttrm "$commit/model/queries/"
cp "$texts/worlds/"*.ttrm "$commit/model/worlds/"
cp "$texts/automation/"*.ttrm "$commit/automation/"
for text in "$texts/recipes/"*.ttrp "$texts/workflows/"*.ttrp; do
    name="$(basename "$text" .ttrp)"
    "$cli" build "$text" --out "$scratch/out/$name"
    mkdir "$commit/automation/$name"
    cp -R "$scratch/out/$name/$name.bundle" "$commit/automation/$name/"
done

# Everything is built: only now is the repository changed.
rm -rf "${target:?}/model" "${target:?}/automation"
cp -R "$commit/model" "$commit/automation" "$target/"
