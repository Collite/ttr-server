#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Self-test for scripts/approve-all.sh (S2.3 T4, D-184): the request bodies it derives from a `GET /automation/`
# descriptor, and how it reports the dev route's answers — through a fake `curl` on PATH, no service needed.
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
script="$here/approve-all.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
fail() { echo "approve-all.selftest: FAIL — $*" >&2; exit 1; }

cat >"$work/descriptor.json" <<'EOF'
{
  "recipes": [
    {"name": "release_order", "fingerprints": {"text": "t1", "values": "v1", "labels": "l1"}},
    {"name": "no_golden", "fingerprints": {"text": "t2", "values": "v2", "labels": ""}}
  ],
  "programs": [{"name": "release_on_placement", "fingerprint": "p1"}],
  "deployments": [{"name": "release_native_event", "fingerprint": "d1"}]
}
EOF

# 1. --dry-run: two approvals per recipe (recipe + values), one per deployment, none per program; nothing sent.
dry=$(bash "$script" --dry-run --descriptor "$work/descriptor.json" --note seed)
[ "$(wc -l <<<"$dry" | tr -d ' ')" = 5 ] || fail "dry run: expected 5 bodies, got: $dry"
grep -qx '{"objectKind":"recipe","object":"release_order","fps":{"text":"t1","values":"v1"},"kind":"recipe","note":"seed"}' <<<"$dry" ||
  fail "dry run: recipe body"
grep -qx '{"objectKind":"recipe","object":"release_order","fps":{"text":"t1","values":"v1"},"kind":"values","note":"seed"}' <<<"$dry" ||
  fail "dry run: values body"
grep -qx '{"objectKind":"deployment","object":"release_native_event","kind":"deployment","fps":{"fp":"d1"},"note":"seed"}' <<<"$dry" ||
  fail "dry run: deployment body"

# A fake curl: GET /automation/ serves the descriptor; the POST answers 201, or 409 golden-required for `no_golden`
# (kind recipe), or $FAKE_STATUS for every POST when set. Every POST body is logged.
mkdir -p "$work/bin"
cat >"$work/bin/curl" <<'EOF'
#!/usr/bin/env bash
out=""; data=""; post=0; url=""
while [ $# -gt 0 ]; do
  case "$1" in
    -o) out=$2; shift 2 ;;
    -w | -H) shift 2 ;;
    --data) data=$2; shift 2 ;;
    -X) [ "$2" = POST ] && post=1; shift 2 ;;
    -*) shift ;;
    *) url=$1; shift ;;
  esac
done
if [ "$post" = 0 ]; then cat "$FAKE_DESCRIPTOR"; exit 0; fi
echo "$data" >>"$FAKE_LOG"
case "$url" in */automation/dev/approvals) ;; *) echo "unexpected url $url" >&2; exit 9 ;; esac
if [ -n "${FAKE_STATUS:-}" ]; then echo '{}' >"$out"; printf '%s' "$FAKE_STATUS"; exit 0; fi
if [[ "$data" == *'"object":"no_golden"'*'"kind":"recipe"'* ]]; then
  echo '{"error":{"code":"golden-required","message":"no golden"}}' >"$out"; printf 409
elif [[ "$data" == *'"objectKind":"llm_call"'* || "$data" == *'"objectKind":"decision_table"'* ]]; then
  echo '{"error":{"code":"bad-request","message":"no such kind"}}' >"$out"; printf 400
else
  echo '{"id":"00000000-0000-0000-0000-000000000001"}' >"$out"; printf 201
fi
EOF
chmod +x "$work/bin/curl"
export FAKE_DESCRIPTOR="$work/descriptor.json" FAKE_LOG="$work/posts.log"
export AUTOMATION_URL="https://automation.test/" AUTOMATION_TOKEN="tok"

# 2. Live: four approved, `no_golden`'s recipe approval refused 409 golden-required; exit 1 lists it.
: >"$FAKE_LOG"
set +e
out=$(PATH="$work/bin:$PATH" bash "$script" 2>&1)
rc=$?
set -e
[ "$rc" = 1 ] || fail "golden-required: expected exit 1, got $rc: $out"
[ "$(wc -l <"$FAKE_LOG" | tr -d ' ')" = 5 ] || fail "golden-required: expected 5 POSTs"
grep -q 'approve-all: 4 approved, 1 refused' <<<"$out" || fail "golden-required: summary: $out"
grep -q 'recipe no_golden (recipe): 409 golden-required' <<<"$out" || fail "golden-required: refusal line: $out"

# 3. Dev routes off: the first 404 stops the run (one POST), exit 1, and says why.
: >"$FAKE_LOG"
set +e
out=$(FAKE_STATUS=404 PATH="$work/bin:$PATH" bash "$script" 2>&1)
rc=$?
set -e
[ "$rc" = 1 ] || fail "404: expected exit 1, got $rc"
[ "$(wc -l <"$FAKE_LOG" | tr -d ' ')" = 1 ] || fail "404: expected one POST before stopping"
grep -q 'AUTOMATION_DEV_ROUTES=true is needed' <<<"$out" || fail "404: reason: $out"

# 4. `workflows`: each approval once over all deployments, on the fingerprint its kind is judged by, after the bodies of
# the old arrays. What is not served as it is named is never a body: it is listed and the exit is 1, dry run or not.
jq '. + {workflows: [
  {deployment: "release", workflow: "release", asks: [
    {objectKind: "workflow", object: "release", kind: "workflow", fingerprint: "w1"},
    {objectKind: "workflow", object: "release", kind: "values", fingerprint: "w2"},
    {objectKind: "recipe", object: "check", kind: "recipe", fingerprint: "c1"},
    {objectKind: "recipe", object: "check", kind: "values", fingerprint: "c2"},
    {objectKind: "rule_set", object: "who", kind: "rule_set", fingerprint: "r1"},
    {objectKind: "context", object: "history", kind: "context", fingerprint: "h1"},
    {objectKind: "deployment", object: "release", kind: "deployment", fingerprint: "e1"}]},
  {deployment: "check", recipe: "check", asks: [
    {objectKind: "recipe", object: "check", kind: "recipe", fingerprint: "c1"},
    {objectKind: "recipe", object: "check", kind: "values", fingerprint: "c2"},
    {objectKind: "deployment", object: "check", kind: "deployment", fingerprint: "e2"}]}]}' \
  "$work/descriptor.json" >"$work/workflows.json"
cat >"$work/expected" <<'EOF'
{"objectKind":"workflow","object":"release","kind":"workflow","fps":{"text":"w1"},"note":"seed"}
{"objectKind":"workflow","object":"release","kind":"values","fps":{"values":"w2"},"note":"seed"}
{"objectKind":"recipe","object":"check","kind":"recipe","fps":{"text":"c1"},"note":"seed"}
{"objectKind":"recipe","object":"check","kind":"values","fps":{"values":"c2"},"note":"seed"}
{"objectKind":"rule_set","object":"who","kind":"rule_set","fps":{"fp":"r1"},"note":"seed"}
{"objectKind":"context","object":"history","kind":"context","fps":{"fp":"h1"},"note":"seed"}
{"objectKind":"deployment","object":"release","kind":"deployment","fps":{"fp":"e1"},"note":"seed"}
{"objectKind":"deployment","object":"check","kind":"deployment","fps":{"fp":"e2"},"note":"seed"}
EOF
both=$(bash "$script" --dry-run --descriptor "$work/workflows.json" --note seed)
[ "$both" = "$dry"$'\n'"$(cat "$work/expected")" ] || fail "workflows: bodies: $both"

jq '.workflows[].asks += [{objectKind: "recipe", object: "gone", kind: "recipe", fingerprint: "g1", served: false}]' \
  "$work/workflows.json" >"$work/unserved.json"
set +e
out=$(bash "$script" --dry-run --descriptor "$work/unserved.json" --note seed 2>"$work/err")
rc=$?
set -e
[ "$rc" = 1 ] || fail "not served, dry run: expected exit 1, got $rc"
[ "$out" = "$both" ] || fail "not served, dry run: bodies: $out"
[ "$(grep -c 'recipe gone (recipe): not served' "$work/err")" = 1 ] || fail "not served, dry run: $(cat "$work/err")"

: >"$FAKE_LOG"
set +e
out=$(FAKE_STATUS=201 FAKE_DESCRIPTOR="$work/unserved.json" PATH="$work/bin:$PATH" bash "$script" --note seed 2>&1)
rc=$?
set -e
[ "$rc" = 1 ] || fail "not served: expected exit 1, got $rc: $out"
[ "$(cat "$FAKE_LOG")" = "$both" ] || fail "not served: sent: $(cat "$FAKE_LOG")"
grep -q 'approve-all: 13 approved, 1 refused' <<<"$out" || fail "not served: summary: $out"
[ "$(grep -c '^  recipe gone (recipe): not served' <<<"$out")" = 1 ] || fail "not served: listed once: $out"

# Only the refusals of the service end the run early; what is not served is listed before the first of them.
: >"$FAKE_LOG"
set +e
out=$(FAKE_STATUS=403 FAKE_DESCRIPTOR="$work/unserved.json" PATH="$work/bin:$PATH" bash "$script" 2>&1)
rc=$?
set -e
[ "$rc" = 1 ] || fail "403: expected exit 1, got $rc"
[ "$(wc -l <"$FAKE_LOG" | tr -d ' ')" = 1 ] || fail "403: expected one POST before stopping"
grep -q '^  recipe gone (recipe): not served' <<<"$out" || fail "403: what is not served is not listed: $out"

# 5. The old arrays empty: `workflows` alone is approved; of nothing but unserved pieces no body, and exit 1.
jq '. + {recipes: [], programs: [], deployments: []}' "$work/workflows.json" >"$work/new.json"
only=$(bash "$script" --dry-run --descriptor "$work/new.json" --note seed)
[ "$only" = "$(cat "$work/expected")" ] || fail "workflows alone: bodies: $only"

# What the service cannot approve is sent and refused, listed, and does not keep the rest from being sent.
jq '.workflows[0].asks |= [
  {objectKind: "llm_call", object: "read", kind: "llm_call", fingerprint: "l1"},
  {objectKind: "decision_table", object: "pays", kind: "decision_table", fingerprint: "t1"}] + .' \
  "$work/new.json" >"$work/llm.json"
: >"$FAKE_LOG"
set +e
out=$(FAKE_DESCRIPTOR="$work/llm.json" PATH="$work/bin:$PATH" bash "$script" --note seed 2>&1)
rc=$?
set -e
[ "$rc" = 1 ] || fail "LLM call: expected exit 1, got $rc: $out"
[ "$(cat "$FAKE_LOG")" = '{"objectKind":"llm_call","object":"read","kind":"llm_call","fps":{"fp":"l1"},"note":"seed"}
{"objectKind":"decision_table","object":"pays","kind":"decision_table","fps":{"fp":"t1"},"note":"seed"}
'"$(cat "$work/expected")" ] || fail "LLM call: sent: $(cat "$FAKE_LOG")"
grep -q 'approve-all: 8 approved, 2 refused' <<<"$out" || fail "LLM call: summary: $out"
grep -q '^  llm_call read (llm_call): 400 bad-request' <<<"$out" || fail "LLM call: not listed: $out"
grep -q '^  decision_table pays (decision_table): 400 bad-request' <<<"$out" || fail "unknown kind: not listed: $out"

jq '.workflows = [{deployment: "d", workflow: "gone", asks: [
  {objectKind: "recipe", object: "gone", kind: "recipe", served: false}]}]' \
  "$work/new.json" >"$work/nothing.json"
for args in "" "--dry-run"; do
  : >"$FAKE_LOG"
  set +e
  # shellcheck disable=SC2086 # no argument at all when empty
  out=$(FAKE_DESCRIPTOR="$work/nothing.json" PATH="$work/bin:$PATH" bash "$script" $args 2>&1)
  rc=$?
  set -e
  [ "$rc" = 1 ] || fail "only unserved $args: expected exit 1, got $rc: $out"
  [ ! -s "$FAKE_LOG" ] || fail "only unserved $args: sent: $(cat "$FAKE_LOG")"
  grep -q 'recipe gone (recipe): not served' <<<"$out" || fail "only unserved $args: not listed: $out"
  if grep -q 'nothing is served' <<<"$out"; then fail "only unserved $args: $out"; fi
done

out=$(jq '.workflows = []' "$work/new.json" | bash "$script" --dry-run --descriptor /dev/stdin) ||
  fail "nothing served: expected exit 0"
[ "$out" = "approve-all: nothing is served" ] || fail "nothing served: $out"

# 6. Without URL/token (and not a dry run from a file) it refuses with exit 2 and sends nothing.
set +e
AUTOMATION_URL="" AUTOMATION_TOKEN="" PATH="$work/bin:$PATH" bash "$script" >/dev/null 2>&1
rc=$?
set -e
[ "$rc" = 2 ] || fail "no environment: expected exit 2, got $rc"

echo "approve-all.selftest: PASS"
