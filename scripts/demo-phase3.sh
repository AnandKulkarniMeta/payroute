#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"

env_value() {
    local name="$1"
    local fallback="$2"
    local value
    value=$(printenv "$name" 2>/dev/null || true)
    if [[ -f .env ]]; then
        if [[ -z "$value" ]]; then
            value=$(sed -n "s/^${name}=//p" .env | tail -n 1)
        fi
    fi
    printf '%s' "${value:-$fallback}"
}

API_KEY="$(env_value PAYROUTE_API_KEY '')"
if [[ -z "$API_KEY" ]]; then
    printf 'Set PAYROUTE_API_KEY in the environment or .env (see .env.example).\n' >&2
    exit 2
fi
APP_PORT="$(env_value PAYROUTE_PORT 8090)"
SIMULATOR_PORT="$(env_value SIMULATOR_PORT 8000)"
APP_URL="http://localhost:${APP_PORT}"
SIMULATOR_URL="http://localhost:${SIMULATOR_PORT}"
DB_OWNER="$(env_value PAYROUTE_FLYWAY_DB_USER payroute)"

CURRENT_STEP="startup"
on_error() {
    status=$?
    printf 'FAIL step %s: command failed at line %s (exit %s)\n' "$CURRENT_STEP" "$LINENO" "$status" >&2
    exit "$status"
}
trap on_error ERR

fail_step() {
    printf 'FAIL step %s: %s\n' "$CURRENT_STEP" "$1" >&2
    exit 1
}

begin_step() {
    CURRENT_STEP="$1"
    printf '\nStep %s: %s\n' "$1" "$2"
}

pass_step() {
    printf 'PASS step %s: %s\n' "$CURRENT_STEP" "$1"
}

docker_compose_quiet() {
    local output_file
    local status
    output_file=$(mktemp)
    if docker compose "$@" >"$output_file" 2>&1; then
        rm -f "$output_file"
    else
        status=$?
        cat "$output_file" >&2
        rm -f "$output_file"
        return "$status"
    fi
}

set_simulator_config() {
    local auth_scenario="$1"
    local capture_scenario="$2"
    local payload
    payload=$(printf \
        '{"seed":1,"approve_probability":1.0,"decline_probability":0.0,"timeout_before_processing_probability":0.0,"timeout_after_success_probability":0.0,"five_xx_before_processing_probability":0.0,"five_xx_after_success_probability":0.0,"latency_mu":4.0,"latency_sigma":0.0,"fixed_latency_ms":0,"timeout_delay_ms":0,"forced_scenario":"%s","capture_outcomes":{"capture_success":1.0,"capture_declined":0.0,"timeout_before_processing":0.0,"timeout_after_success":0.0,"5xx_before_processing":0.0,"5xx_after_success":0.0},"forced_capture_scenario":"%s","status_enquiry_failure_rate":0.0}' \
        "$auth_scenario" "$capture_scenario")
    curl --silent --show-error --fail \
        --request POST "$SIMULATOR_URL/sim/config" \
        --header 'Content-Type: application/json' \
        --data "$payload" >/dev/null
}

json_field() {
    local field="$1"
    python -c 'import json,sys; print(json.load(sys.stdin)[sys.argv[1]])' "$field"
}

api_get_intent() {
    curl --silent --show-error --fail \
        "$APP_URL/v1/payment-intents/$1" \
        --header "X-API-Key: $API_KEY"
}

create_intent() {
    local idempotency_key="$1"
    local response
    response=$(curl --silent --show-error --fail \
        --request POST "$APP_URL/v1/payment-intents" \
        --header "X-API-Key: $API_KEY" \
        --header "Idempotency-Key: $idempotency_key" \
        --header 'Content-Type: application/json' \
        --data '{"amountMinor":1200,"currency":"INR","paymentMethod":"UPI"}')
    CREATED_MERCHANT_ID=$(printf '%s' "$response" | json_field merchantId)
    CREATED_INTENT_ID=$(printf '%s' "$response" | json_field id)
    printf 'Created intent %s for merchant %s.\n' "$CREATED_INTENT_ID" "$CREATED_MERCHANT_ID"
}

api_post_state() {
    local path="$1"
    local intent_id="$2"
    local output_file="$3"
    local status
    status=$(curl --silent --show-error \
        --output "$output_file" \
        --write-out '%{http_code}' \
        --request POST "$APP_URL/v1/payment-intents/$intent_id/$path" \
        --header "X-API-Key: $API_KEY")
    printf '%s' "$status"
}

db_owner() {
    docker exec payroute-postgres psql \
        --username "$DB_OWNER" --dbname payroute \
        --no-psqlrc --no-align --tuples-only \
        --set ON_ERROR_STOP=1 "$@"
}

db_app() {
    docker exec payroute-postgres sh -c \
        'export PGPASSWORD="$PAYROUTE_APP_DB_PASSWORD"; exec psql -h 127.0.0.1 -U payroute_app -d payroute --no-psqlrc --no-align --tuples-only -v ON_ERROR_STOP=1 "$@"' \
        sh "$@"
}

db_scalar() {
    db_owner --command "$1"
}

assert_equal() {
    local actual="$1"
    local expected="$2"
    local description="$3"
    [[ "$actual" == "$expected" ]] || fail_step "$description: expected '$expected', got '$actual'"
}

expect_db_error() {
    local connection="$1"
    local sql="$2"
    local expected="$3"
    local label="$4"
    local output
    if [[ "$connection" == "app" ]]; then
        if output=$(db_app --command "$sql" 2>&1); then
            fail_step "$label unexpectedly succeeded"
        fi
    else
        if output=$(db_owner --command "$sql" 2>&1); then
            fail_step "$label unexpectedly succeeded"
        fi
    fi
    printf '%s\n' "$output"
    [[ "$output" == *"$expected"* ]] || fail_step "$label returned an unexpected database error"
}

wait_for_health() {
    local attempt
    for attempt in $(seq 1 60); do
        if curl --silent --show-error --fail "$APP_URL/actuator/health" 2>/dev/null \
                | python -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status")=="UP" else 1)' 2>/dev/null \
            && curl --silent --show-error --fail "$SIMULATOR_URL/health" 2>/dev/null \
                | python -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status")=="UP" else 1)' 2>/dev/null; then
            return 0
        fi
        sleep 2
    done
    return 1
}

print_trial_balance() {
    db_owner --command "
        SELECT code || ' | debit=' || total_debit || ' | credit=' || total_credit
               || ' | balance=' || balance
        FROM account_balance
        WHERE code LIKE 'PSP_RECEIVABLE:%:INR'
           OR code LIKE 'MERCHANT_PAYABLE:%:INR'
        ORDER BY code;"
}

assert_ledger_invariants() {
    local invalid_entries
    local totals
    invalid_entries=$(db_scalar "
        SELECT count(*) FROM (
            SELECT entry.id
            FROM ledger_entry entry
            LEFT JOIN posting ON posting.entry_id = entry.id
            GROUP BY entry.id, entry.line_count
            HAVING count(posting.id) <> entry.line_count
                OR coalesce(min(posting.line_no), 0) <> 1
                OR coalesce(max(posting.line_no), 0) <> entry.line_count
                OR coalesce(sum(posting.debit_minor), 0) <> coalesce(sum(posting.credit_minor), 0)
        ) invalid_entries;")
    assert_equal "$invalid_entries" "0" 'unbalanced or incomplete ledger entries'
    totals=$(db_scalar "SELECT coalesce(sum(debit_minor),0) || '|' || coalesce(sum(credit_minor),0) FROM posting;")
    [[ "${totals%%|*}" == "${totals##*|}" ]] || fail_step "global debits and credits differ: $totals"
}

printf 'PayRoute Phase 3 demo (host API port %s)\n' "$APP_PORT"
printf 'This demo leaves the PostgreSQL named volume intact.\n'

begin_step 1 'Recreate the Compose stack, wait for health, reset the simulator, and set explicit deterministic config.'
docker_compose_quiet down --remove-orphans
docker_compose_quiet build --quiet
docker_compose_quiet up --detach --quiet-pull
wait_for_health || fail_step 'application and simulator did not become healthy'
reset_response=$(curl --silent --show-error --fail --request POST "$SIMULATOR_URL/sim/reset")
[[ "$(printf '%s' "$reset_response" | json_field status)" == "reset" ]] || fail_step 'simulator reset did not succeed'
set_simulator_config approve capture_success
pass_step 'fresh Compose services are healthy; simulator was reset and configured explicitly'

begin_step 2 'Create a payment, authorize it, and capture it with the deterministic simulator.'
set_simulator_config approve capture_success
create_intent "phase3-demo-primary-$(python -c 'import uuid; print(uuid.uuid4())')"
PRIMARY_INTENT_ID="$CREATED_INTENT_ID"
PRIMARY_MERCHANT_ID="$CREATED_MERCHANT_ID"
confirm_file=$(mktemp)
confirm_status=$(api_post_state confirm "$PRIMARY_INTENT_ID" "$confirm_file")
[[ "$confirm_status" == "200" ]] || fail_step "confirm returned HTTP $confirm_status: $(cat "$confirm_file")"
assert_equal "$(cat "$confirm_file" | json_field state)" "AUTHORISED" 'authorization state'
capture_file=$(mktemp)
capture_status=$(api_post_state capture "$PRIMARY_INTENT_ID" "$capture_file")
[[ "$capture_status" == "200" ]] || fail_step "capture returned HTTP $capture_status: $(cat "$capture_file")"
assert_equal "$(cat "$capture_file" | json_field state)" "CAPTURED" 'capture state'
rm -f "$confirm_file" "$capture_file"
printf 'Intent %s: AUTHORISED -> CAPTURED\n' "$PRIMARY_INTENT_ID"
pass_step 'confirm and capture returned HTTP 200 with the expected states'

begin_step 3 'Verify one capture ledger entry and its two correct postings.'
set_simulator_config approve capture_success
PRIMARY_ENTRY_COUNT=$(db_scalar "
    SELECT count(*) FROM ledger_entry
    WHERE intent_id = '$PRIMARY_INTENT_ID' AND entry_type = 'CAPTURE';")
assert_equal "$PRIMARY_ENTRY_COUNT" "1" 'capture ledger entry count'
POSTING_ROWS=$(db_scalar "
    SELECT posting.line_no || '|' || account.code || '|' ||
           posting.debit_minor || '|' || posting.credit_minor
    FROM ledger_entry
    JOIN posting ON posting.entry_id = ledger_entry.id
    JOIN account ON account.id = posting.account_id
    WHERE ledger_entry.intent_id = '$PRIMARY_INTENT_ID'
      AND ledger_entry.entry_type = 'CAPTURE'
    ORDER BY posting.line_no;")
EXPECTED_POSTINGS=$(printf '1|PSP_RECEIVABLE:simpsp:INR|1200|0\n2|MERCHANT_PAYABLE:%s:INR|0|1200' "$PRIMARY_MERCHANT_ID")
assert_equal "$POSTING_ROWS" "$EXPECTED_POSTINGS" 'capture posting lines'
printf '%s\n' "$POSTING_ROWS"
pass_step 'exactly one capture entry has the expected debit and credit postings'

begin_step 4 'Print trial balance and verify all current ledger entries balance.'
set_simulator_config approve capture_success
print_trial_balance
assert_ledger_invariants
pass_step 'all entries have complete sequential lines and equal debits/credits; global trial balance balances'

begin_step 5 'Prove payroute_app is denied UPDATE, DELETE, and TRUNCATE.'
set_simulator_config approve capture_success
DEBIT_ACCOUNT_ID=$(db_scalar "
    SELECT posting.account_id
    FROM ledger_entry
    JOIN posting ON posting.entry_id = ledger_entry.id
    WHERE ledger_entry.intent_id = '$PRIMARY_INTENT_ID' AND posting.line_no = 1;")
PRIMARY_ENTRY_ID=$(db_scalar "
    SELECT id FROM ledger_entry
    WHERE intent_id = '$PRIMARY_INTENT_ID' AND entry_type = 'CAPTURE';")
expect_db_error app "UPDATE account SET code = code WHERE id = '$DEBIT_ACCOUNT_ID';" \
    'permission denied' 'payroute_app UPDATE'
expect_db_error app "DELETE FROM ledger_entry WHERE id = '$PRIMARY_ENTRY_ID';" \
    'permission denied' 'payroute_app DELETE'
expect_db_error app 'TRUNCATE posting;' 'permission denied' 'payroute_app TRUNCATE'
pass_step 'the restricted application role was denied all three mutation attempts'

begin_step 6 'Verify owner triggers and distinguish native foreign-key TRUNCATE refusals.'
set_simulator_config approve capture_success
expect_db_error owner "UPDATE account SET code = code WHERE id = '$DEBIT_ACCOUNT_ID';" \
    'append-only; UPDATE is not permitted' 'owner UPDATE account'
expect_db_error owner "DELETE FROM ledger_entry WHERE id = '$PRIMARY_ENTRY_ID';" \
    'append-only; DELETE is not permitted' 'owner DELETE ledger_entry'
expect_db_error owner 'TRUNCATE account;' \
    'cannot truncate a table referenced in a foreign key constraint' 'owner TRUNCATE account'
expect_db_error owner 'TRUNCATE ledger_entry;' \
    'cannot truncate a table referenced in a foreign key constraint' 'owner TRUNCATE ledger_entry'
expect_db_error owner 'TRUNCATE posting;' \
    'append-only; TRUNCATE is not permitted' 'owner TRUNCATE posting'
expect_db_error owner 'TRUNCATE account, ledger_entry, posting;' \
    'append-only; TRUNCATE is not permitted' 'owner multi-table TRUNCATE'
expect_db_error owner 'TRUNCATE account CASCADE;' \
    'append-only; TRUNCATE is not permitted' 'owner TRUNCATE account CASCADE'
pass_step 'owner row/TRUNCATE triggers fired; account and ledger_entry single-table TRUNCATE were native FK refusals'

begin_step 7 'Insert one unbalanced entry and prove PostgreSQL rejects it at COMMIT.'
set_simulator_config approve capture_success
unbalanced_key="phase3-demo-unbalanced-$(python -c 'import uuid; print(uuid.uuid4())')"
unbalanced_sql="
BEGIN;
INSERT INTO ledger_entry (
    id, idempotency_key, content_hash, intent_id, entry_type, currency,
    line_count, effective_at, created_at, reverses_entry_id
) VALUES (
    gen_random_uuid(), '$unbalanced_key', 'demo-unbalanced', '$PRIMARY_INTENT_ID',
    'REVERSAL', 'INR', 2, now(), now(), '$PRIMARY_ENTRY_ID'
);
INSERT INTO posting (id, entry_id, line_no, account_id, debit_minor, credit_minor)
SELECT gen_random_uuid(), id, 1, '$DEBIT_ACCOUNT_ID', 100, 0
FROM ledger_entry WHERE idempotency_key = '$unbalanced_key';
COMMIT;"
if unbalanced_output=$(db_owner --command "$unbalanced_sql" 2>&1); then
    fail_step 'unbalanced entry unexpectedly committed'
fi
printf '%s\n' "$unbalanced_output"
[[ "$unbalanced_output" == *'violates balanced and complete postings'* ]] \
    || fail_step 'unbalanced insert failed for a reason other than the deferred balance constraint'
remaining_unbalanced=$(db_scalar "SELECT count(*) FROM ledger_entry WHERE idempotency_key = '$unbalanced_key';")
assert_equal "$remaining_unbalanced" "0" 'unbalanced transaction rollback'
pass_step 'the deferred ledger constraint rejected the unbalanced entry at COMMIT and rolled back the transaction'

begin_step 8 'Force a successful PSP capture with a lost response and verify UNKNOWN/no ledger/held capture.'
set_simulator_config approve timeout_after_success
CAPTURES_BEFORE=$(curl --silent --show-error --fail "$SIMULATOR_URL/sim/stats" | json_field captures_held)
create_intent "phase3-demo-silent-$(python -c 'import uuid; print(uuid.uuid4())')"
SILENT_INTENT_ID="$CREATED_INTENT_ID"
silent_confirm_file=$(mktemp)
silent_confirm_status=$(api_post_state confirm "$SILENT_INTENT_ID" "$silent_confirm_file")
[[ "$silent_confirm_status" == "200" ]] || fail_step "silent-case confirm returned HTTP $silent_confirm_status"
assert_equal "$(cat "$silent_confirm_file" | json_field state)" "AUTHORISED" 'silent-case authorization state'
silent_capture_file=$(mktemp)
silent_capture_status=$(api_post_state capture "$SILENT_INTENT_ID" "$silent_capture_file")
[[ "$silent_capture_status" == "202" ]] || fail_step "silent capture returned HTTP $silent_capture_status: $(cat "$silent_capture_file")"
assert_equal "$(cat "$silent_capture_file" | json_field state)" "UNKNOWN" 'silent capture state'
silent_ledger_count=$(db_scalar "
    SELECT count(*) FROM ledger_entry
    WHERE intent_id = '$SILENT_INTENT_ID' AND entry_type = 'CAPTURE';")
assert_equal "$silent_ledger_count" "0" 'silent capture ledger entry count'
CAPTURES_AFTER=$(curl --silent --show-error --fail "$SIMULATOR_URL/sim/stats" | json_field captures_held)
assert_equal "$CAPTURES_AFTER" "$((CAPTURES_BEFORE + 1))" 'simulator held capture count'
printf 'Intent %s is UNKNOWN with no ledger entry; simulator captures_held=%s -> %s.\n' \
    "$SILENT_INTENT_ID" "$CAPTURES_BEFORE" "$CAPTURES_AFTER"
printf 'This is what the Phase 5 resolver will fix.\n'
rm -f "$silent_confirm_file" "$silent_capture_file"
pass_step 'PSP held the capture, response was ambiguous, and PayRoute did not post the ledger entry'

begin_step 9 'Run final ledger invariants and print the final trial balance.'
set_simulator_config approve capture_success
silent_final=$(api_get_intent "$SILENT_INTENT_ID" | json_field state)
assert_equal "$silent_final" "UNKNOWN" 'silent capture final state'
primary_final_entries=$(db_scalar "
    SELECT count(*) FROM ledger_entry
    WHERE intent_id = '$PRIMARY_INTENT_ID' AND entry_type = 'CAPTURE';")
assert_equal "$primary_final_entries" "1" 'successful capture final ledger count'
silent_final_entries=$(db_scalar "
    SELECT count(*) FROM ledger_entry
    WHERE intent_id = '$SILENT_INTENT_ID' AND entry_type = 'CAPTURE';")
assert_equal "$silent_final_entries" "0" 'silent capture final ledger count'
assert_ledger_invariants
print_trial_balance
pass_step 'final states, capture counts, ledger invariants, and trial balance all match'

printf '\nAll Phase 3 demo checks passed.\n'
