#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The caller-key seed (values `keySeed`): the Job cannot wedge an ArgoCD sync, and a team whose vault key is missing
# fails at once, named. Renders the chart with helm, and runs files/key-seed.sh against a fake psql.
#
#   services/llm-gateway/k8s/tests/key-seed-test.sh      (CI: the `helm` job)
set -euo pipefail

cd "$(dirname "$0")/.."
rc=0
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
pass() { echo "✓ $1"; }
fail() { echo "✗ $1" >&2; rc=1; }

# --- the rendered Job: a deadline, and the key Secret mounted optional ---------------------------------------------
helm dependency build . >/dev/null 2>&1 || true
rendered=$(helm template gw . --set keySeed.enabled=true --set keySeed.secretStore.name=vault \
  --set 'keySeed.teams[0].team=golem' --set 'keySeed.teams[0].vaultKey=ttrk-golem' \
  --set 'keySeed.teams[1].team=docwh-pipeline' --set 'keySeed.teams[1].vaultKey=ttrk-docwh-pipeline')
job=$(awk '/^kind: Job/{f=1} f' <<<"$rendered")
grep -q 'activeDeadlineSeconds: 600' <<<"$job" && pass "the Job has a deadline (600 s)" || fail "the Job has no activeDeadlineSeconds"
grep -q 'optional: true' <<<"$job" && pass "the caller-keys Secret is mounted optional" || fail "the Secret volume is not optional"
grep -q 'value: "golem=ttrk-golem docwh-pipeline=ttrk-docwh-pipeline"' <<<"$job" && pass "the Job knows each team's vault key" ||
  fail "VAULT_KEYS is not rendered"
custom=$(helm template gw . --set keySeed.enabled=true --set keySeed.secretStore.name=vault \
  --set 'keySeed.teams[0].team=golem' --set 'keySeed.teams[0].vaultKey=ttrk-golem' --set keySeed.deadlineSeconds=120)
grep -q 'activeDeadlineSeconds: 120' <<<"$custom" && pass "the deadline is a value" || fail "keySeed.deadlineSeconds is ignored"

# --- the script: a missing key fails at once, naming the team ------------------------------------------------------
mkdir -p "$work/bin" "$work/keys"
cat >"$work/bin/psql" <<'PSQL'
#!/usr/bin/env bash
# a gateway whose governance knows only golem: virtual_keys exists, docwh-pipeline is not a team yet
args="$*"
case "$args" in
  *string_agg*) echo "golem" ;;
  *to_regclass*) echo "f" ;;
  *) echo "psql must not be reached: $args" >&2; exit 3 ;;
esac
PSQL
chmod +x "$work/bin/psql"
printf 'ttrk-%s' "golemsecret" >"$work/keys/golem"

run() { PATH="$work/bin:$PATH" KEYS_DIR="$work/keys" TEAMS="golem docwh-pipeline" VAULT_KEYS="golem=ttrk-golem docwh-pipeline=ttrk-docwh-pipeline" \
  REVOKE_STALE=true WAIT_TRIES=2 WAIT_SECONDS=0 timeout 20 bash files/key-seed.sh 2>&1; }

out=$(run) && fail "a missing key file exited 0" || true
grep -q "no key for team docwh-pipeline (vault key ttrk-docwh-pipeline)" <<<"$out" && pass "a missing key fails at once, naming the team and its vault key" ||
  fail "the missing-key message: $out"
grep -q "waiting for virtual_keys" <<<"$out" && fail "it waited for the gateway before checking the keys" || true

printf 'ttrk-%s' "docwhpipelinesecret" >"$work/keys/docwh-pipeline"
out=$(run) && fail "a team missing from governance exited 0" || true
grep -q "teams missing from governance: docwh-pipeline" <<<"$out" && pass "the bounded wait fails naming the missing team" ||
  fail "the missing-team message: $out"

# --- a key's own limits: what the chart gives the Job --------------------------------------------------------------
# From a values file, as a cluster's values arrive.
render() { # $1 = the entries of keySeed.teams, as YAML
  printf 'keySeed:\n  enabled: true\n  secretStore: { name: vault }\n  teams:\n%s\n' "$1" >"$work/values.yaml"
  helm template gw . -f "$work/values.yaml" 2>&1
}
entry() { echo "    - { team: $1, vaultKey: ttrk-$1${2:+, $2} }"; }

out=$(render "$(entry automation 'budgetUsd: 20, rpmLimit: 60')") || true
grep -q 'name: BUDGETS, value: "automation=20.000000"' <<<"$out" && grep -q 'name: RPM_LIMITS, value: "automation=60"' <<<"$out" &&
  pass "both limits reach the Job" || fail "both limits: $(grep -E 'BUDGETS|RPM_LIMITS|Error' <<<"$out")"
out=$(render "$(entry automation 'budgetUsd: 0.5')") || true
grep -q 'name: BUDGETS, value: "automation=0.500000"' <<<"$out" && ! grep -q 'name: RPM_LIMITS' <<<"$out" &&
  pass "one limit alone, a budget with a fraction" || fail "one limit: $(grep -E 'BUDGETS|RPM_LIMITS|Error' <<<"$out")"
out=$(render "$(entry golem)") || true
grep -q 'name: TEAMS, value: "golem"' <<<"$out" && ! grep -qE 'name: (BUDGETS|RPM_LIMITS)' <<<"$out" &&
  pass "an entry without limits adds nothing to the Job" || fail "no limit: $(grep -E 'TEAMS|BUDGETS|RPM_LIMITS|Error' <<<"$out")"
out=$(render "$(entry golem; entry automation 'budgetUsd: 20, rpmLimit: 60')") || true
grep -q 'name: BUDGETS, value: "automation=20.000000"' <<<"$out" && grep -q 'name: RPM_LIMITS, value: "automation=60"' <<<"$out" &&
  pass "of two teams only the one with limits is named" || fail "two teams: $(grep -E 'BUDGETS|RPM_LIMITS|Error' <<<"$out")"

refused=0
for bad in 'budgetUsd:' 'rpmLimit:' 'budgetUsd: 0' 'budgetUsd: -1' 'budgetUsd: "20"' 'budgetUsd: abc' 'budgetUsd: null' 'budgetUsd: 0.0000001' \
  'budgetUsd: 1000000' 'rpmLimit: 0' 'rpmLimit: -5' 'rpmLimit: "60"' 'rpmLimit: abc' 'rpmLimit: 1.5' 'rpmLimit: null' \
  'rpmLimit: 3000000000'; do
  if out=$(render "$(entry automation "$bad")"); then
    fail "the chart renders with $bad"
  elif grep -q "team automation: ${bad%%:*} must be" <<<"$out"; then
    refused=$((refused + 1))
  else
    fail "$bad is refused without naming the team and the field: $out"
  fi
done
[ "$refused" = 16 ] && pass "the chart refuses a field left empty, 0, less, a text and the rest, naming the team and the field (16 cases)" || true

if out=$(render "$(entry automation 'budgetUSD: 20')"); then
  fail "the chart renders with a misspelled field"
else
  grep -q "team automation: unknown field budgetUSD" <<<"$out" && pass "the chart refuses a field it does not know, naming the team and the field" ||
    fail "the unknown field is refused without naming the team and the field: $out"
fi

# --- a key's own limits: what the script writes --------------------------------------------------------------------
mkdir -p "$work/seedbin"
cat >"$work/seedbin/psql" <<'PSQL'
#!/usr/bin/env bash
# A gateway that is ready. Each INSERT's arguments go to $LOG; a key belongs to $FAKE_OWNER, else to who inserted it.
case " $* " in
  *" -tAc "*) echo t ;;
  *" -tA "*) cat >/dev/null; echo "${FAKE_OWNER:-$(cat "$LOG.team")}" ;;
  *" -c "*) echo "$*" >>"$LOG" ;;
  *)
    sql=$(cat)
    echo "$sql" >>"$LOG.sql"
    if grep -q '^INSERT' <<<"$sql"; then
      for arg in "$@"; do case "$arg" in team=*) echo "${arg#team=}" >"$LOG.team" ;; esac; done
      echo "insert $*" >>"$LOG"
    fi
    ;;
esac
PSQL
chmod +x "$work/seedbin/psql"
seed() { : >"$work/log"; : >"$work/log.sql"; PATH="$work/seedbin:$PATH" LOG="$work/log" KEYS_DIR="$work/keys" TEAMS="golem docwh-pipeline" \
  VAULT_KEYS="golem=ttrk-golem docwh-pipeline=ttrk-docwh-pipeline" REVOKE_STALE=true WAIT_TRIES=2 WAIT_SECONDS=0 \
  timeout 20 bash files/key-seed.sh 2>&1; }

out=$(BUDGETS="docwh-pipeline=20.000000" RPM_LIMITS="docwh-pipeline=60" seed) || fail "the seed with limits failed: $out"
grep -qE '^insert .* team=docwh-pipeline .* budget=20\.000000 -v rpm=60$' "$work/log" && pass "a team's limits are written with its key" ||
  fail "the insert with limits: $(cat "$work/log")"
grep -qE '^insert .* team=golem .* budget= -v rpm=$' "$work/log" && pass "the team beside it names none" ||
  fail "the insert beside it: $(cat "$work/log")"
grep -q 'budget_usd, rpm_limit' "$work/log" && pass "the final list shows both limits" || fail "the final list has no limits"
out=$(seed) || fail "the seed without limits failed: $out"
[ "$(grep -cE '^insert .* budget= -v rpm=$' "$work/log")" = 2 ] && pass "without BUDGETS and RPM_LIMITS no limit is named" ||
  fail "the inserts without limits: $(cat "$work/log")"

# A limit that is not named stays. The stand-in runs no SQL, so the statements themselves are held to it: a key that
# is there keeps its own value where none is given, and nothing else assigns the two columns.
sql=$(tr -s ' \n' ' ' <"$work/log.sql")
for column in budget_usd rpm_limit; do
  kept=$(grep -oF "$column = COALESCE(EXCLUDED.$column, virtual_keys.$column)" <<<"$sql" | wc -l || true)
  assigned=$(grep -oE "$column *=" <<<"$sql" | wc -l || true)
  if [ "$kept" -gt 0 ] && [ "$assigned" -eq "$kept" ]; then
    pass "a limit that is not named stays: $column"
  else
    fail "the statements do not keep $column where none is named"
  fi
done

refused=0
for bad in BUDGETS=golem=0 BUDGETS=golem=0.0 BUDGETS=golem=-1 BUDGETS=golem=abc BUDGETS=golem= BUDGETS=golem=0.0000001 \
  RPM_LIMITS=golem=0 RPM_LIMITS=golem=-5 RPM_LIMITS=golem=1.5 RPM_LIMITS=golem=abc RPM_LIMITS=golem= RPM_LIMITS=golem=3000000000; do
  case "$bad" in BUDGETS=*) field=budgetUsd ;; *) field=rpmLimit ;; esac
  export "${bad%%=*}=${bad#*=}"
  if out=$(seed); then
    fail "the script runs with $bad"
  elif grep -q "team golem: $field must be" <<<"$out" && [ ! -s "$work/log" ]; then
    refused=$((refused + 1))
  else
    fail "$bad: not refused before the first write, by team and field: $out"
  fi
  unset BUDGETS RPM_LIMITS
done
[ "$refused" = 12 ] && pass "the script refuses the same before its first write (12 cases)" || true

out=$(FAKE_OWNER=hermes BUDGETS="golem=20.000000" seed) && fail "another team's key was taken" || true
grep -q "team golem's key is registered to team 'hermes'" <<<"$out" && pass "another team's key is refused as before" ||
  fail "the other team's key: $out"

exit $rc
