#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# The breaking check against the last published tag, for both proto roots (`just docs-check`).
#
# The in-build gate (ProtoCompatSpec, `./gradlew :shared:proto:check`) compares the protos with the
# COMMITTED compat/wire-baseline.desc, which `just proto-baseline` refreshes in the same commit as a
# change. This script compares them with the baseline as it was committed at the newest tag matching
# the release line that is reachable from HEAD, and applies <root>/compat/accepted-breaks.txt. It
# prints every break with the line that accepts it; see docs/catalog/README.md "A breaking change".
#
# Usage: scripts/proto_breaking.sh            (both roots)
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

PATTERN='server-libs/v*'
ROOTS=(shared/proto shared/proto-llm)

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The newest tag on the release line in HEAD's history. CI fetches tags (fetch-depth: 0); a shallow
# clone without them has none, and the check says so and passes.
tag=$(git describe --tags --abbrev=0 --match "$PATTERN" HEAD 2>/dev/null || true)

status=0
for root in "${ROOTS[@]}"; do
    baseline=""
    if [ -n "$tag" ] && git cat-file -e "$tag:$root/compat/wire-baseline.desc" 2>/dev/null; then
        baseline="$work/$(basename "$root").desc"
        git show "$tag:$root/compat/wire-baseline.desc" >"$baseline"
    fi
    project=":${root//\//:}"
    if ! ./gradlew -q --console=plain "$project:generateProto" :shared:proto:protoBreaks \
        "-PprotoBreaks.root=$root" \
        "-PprotoBreaks.pattern=$PATTERN" \
        "-PprotoBreaks.tag=$tag" \
        "-PprotoBreaks.baseline=$baseline" \
        "-PprotoBreaks.current=$PWD/$root/build/descriptors/main.desc" \
        "-PprotoBreaks.accepted=$PWD/$root/compat/accepted-breaks.txt" 2>"$work/gradle.err"; then
        # The check's own lines are on stdout above; show Gradle's error only when it is not the
        # check's exit status (a compile error, a missing file).
        if ! grep -q "finished with non-zero exit value 1" "$work/gradle.err"; then
            cat "$work/gradle.err" >&2
        fi
        status=1
    fi
done

if [ "$status" -ne 0 ]; then
    echo "proto_breaking: FAILED. Fix the change, or accept the break with the line printed above." >&2
fi
exit "$status"
