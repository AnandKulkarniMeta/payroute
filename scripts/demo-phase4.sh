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
APP_INTERNAL_WEBHOOK_URL="http://app:8080/v1/webhooks/simpsp"
CURRENT_STEP="startup"
DEMO_STACK_STARTED=false

on_error() {
    status=$?
    printf 'FAIL step %s: command failed at line %s (exit %s)\n' "$CURRENT_STEP" "$LINENO" "$status" >&2
    exit "$status"
}
trap on_error ERR

restore_simulator_test_mode() {
    local exit_status=$?
    if [[ "$DEMO_STACK_STARTED" == true ]]; then
        export SIM_TEST_MODE=false
        if ! docker_compose_quiet up --detach --force-recreate simulator; then
            printf 'FAIL cleanup: could not recreate simulator with SIM_TEST_MODE=false\n' >&2
            exit_status=1
        else
            local attempt
            local healthy=false
            for attempt in $(seq 1 30); do
                if curl --silent --show-error --fail "$SIMULATOR_URL/health" 2>/dev/null \
                        | python -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status")=="UP" else 1)' 2>/dev/null; then
                    healthy=true
                    break
                fi
                sleep 1
            done
            if [[ "$healthy" != true ]]; then
                printf 'FAIL cleanup: simulator did not become healthy after disabling test mode\n' >&2
                exit_status=1
            else
                printf 'Simulator restarted with test-only webhook controls disabled.\n'
            fi
        fi
    fi
    exit "$exit_status"
}
trap restore_simulator_test_mode EXIT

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

assert_equal() {
    local actual="$1"
    local expected="$2"
    local description="$3"
    [[ "$actual" == "$expected" ]] || fail_step "$description: expected '$expected', got '$actual'"
}

json_field() {
    local field="$1"
    python -c 'import json,sys; print(json.load(sys.stdin)[sys.argv[1]])' "$field"
}

set_simulator_config() {
    local auth_scenario="$1"
    local capture_scenario="$2"
    local delivery_mode="$3"
    local pending_enabled="$4"
    local pending_delay="$5"
    local result_delay="$6"
    local duplicate_probability="$7"
    local drop_probability="$8"
    local payload
    payload=$(python - "$SIM_WEBHOOK_SECRET" "$APP_INTERNAL_WEBHOOK_URL" \
        "$auth_scenario" "$capture_scenario" "$delivery_mode" "$pending_enabled" \
        "$pending_delay" "$result_delay" "$duplicate_probability" "$drop_probability" <<'PY'
import json
import sys

secret, target, auth, capture, mode, pending, pending_delay, result_delay, duplicate, drop = sys.argv[1:]
print(json.dumps({
    "seed": 1,
    "approve_probability": 1.0,
    "decline_probability": 0.0,
    "timeout_before_processing_probability": 0.0,
    "timeout_after_success_probability": 0.0,
    "five_xx_before_processing_probability": 0.0,
    "five_xx_after_success_probability": 0.0,
    "latency_mu": 4.0,
    "latency_sigma": 0.0,
    "fixed_latency_ms": 0,
    "timeout_delay_ms": 0,
    "forced_scenario": auth,
    "capture_outcomes": {
        "capture_success": 1.0,
        "capture_declined": 0.0,
        "timeout_before_processing": 0.0,
        "timeout_after_success": 0.0,
        "5xx_before_processing": 0.0,
        "5xx_after_success": 0.0,
    },
    "forced_capture_scenario": capture,
    "status_enquiry_failure_rate": 0.0,
    "webhooks": {
        "enabled": True,
        "target_url": target,
        "secret": secret,
        "delivery_mode": mode,
        "pending_events_enabled": pending == "true",
        "pending_delay_ms": int(pending_delay),
        "result_delay_ms": int(result_delay),
        "jitter_ms": 0,
        "duplicate_probability": float(duplicate),
        "duplicate_delay_ms": 0,
        "drop_probability": float(drop),
        "max_delivery_attempts": 3,
        "retry_backoff_ms": 50,
    },
}))
PY
)
    curl --silent --show-error --fail \
        --request POST "$SIMULATOR_URL/sim/config" \
        --header 'Content-Type: application/json' \
        --data-binary "$payload" >/dev/null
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
    curl --silent --show-error \
        --output "$output_file" \
        --write-out '%{http_code}' \
        --request POST "$APP_URL/v1/payment-intents/$intent_id/$path" \
        --header "X-API-Key: $API_KEY"
}

db_owner() {
    docker compose exec -T postgres psql \
        --username "$DB_OWNER" --dbname payroute \
        --no-psqlrc --no-align --tuples-only \
        --set ON_ERROR_STOP=1 "$@"
}

db_scalar() {
    db_owner --command "$1"
}

issue_admin_token() {
    python - "$JWT_SECRET" "$JWT_ISSUER" <<'PY'
import base64
import hashlib
import hmac
import json
import sys
import time

secret, issuer = sys.argv[1:]
encode = lambda value: base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")
header = encode(json.dumps({"alg": "HS256", "typ": "JWT"}, separators=(",", ":")).encode())
now = int(time.time())
payload = encode(json.dumps({
    "sub": "phase4-demo-admin",
    "iss": issuer,
    "role": "ADMIN",
    "iat": now,
    "exp": now + 3600,
}, separators=(",", ":")).encode())
unsigned = f"{header}.{payload}"
signature = encode(hmac.new(secret.encode(), unsigned.encode("ascii"), hashlib.sha256).digest())
print(f"{unsigned}.{signature}")
PY
}

admin_get_events() {
    local query="$1"
    curl --silent --show-error --fail \
        "$APP_URL/v1/admin/webhook-events?$query" \
        --header "Authorization: Bearer $ADMIN_TOKEN"
}

admin_event_outcome() {
    local intent_id="$1"
    local event_type="$2"
    admin_get_events "intentId=$intent_id&size=100" \
        | python -c 'import json,sys; d=json.load(sys.stdin); matches=[e["processing_outcome"] for e in d["content"] if e["event_type"]==sys.argv[1]]; print(matches[-1] if matches else "MISSING")' "$event_type"
}

print_admin_events() {
    local intent_id="$1"
    admin_get_events "intentId=$intent_id&size=100" \
        | python -c 'import json,sys; d=json.load(sys.stdin); [print("{} | {} | {}".format(e["event_type"], e["event_id"], e["processing_outcome"])) for e in d["content"]]'
}

wait_for_intent_state() {
    local intent_id="$1"
    local expected="$2"
    local attempt
    local response
    local state
    for attempt in $(seq 1 60); do
        if response=$(curl --silent --show-error "$APP_URL/v1/payment-intents/$intent_id" \
                --header "X-API-Key: $API_KEY" 2>/dev/null); then
            state=$(printf '%s' "$response" | python -c 'import json,sys; print(json.load(sys.stdin)["state"])')
            [[ "$state" == "$expected" ]] && return 0
        fi
        sleep 0.5
    done
    fail_step "intent $intent_id did not reach $expected"
}

wait_for_delivery_acks() {
    local target="$1"
    local attempt
    local acknowledged
    for attempt in $(seq 1 60); do
        acknowledged=$(curl --silent --show-error --fail "$SIMULATOR_URL/sim/stats" | json_field deliveries_acked)
        (( acknowledged >= target )) && return 0
        sleep 0.5
    done
    fail_step "simulator deliveries_acked did not reach $target"
}

sim_stat() {
    curl --silent --show-error --fail "$SIMULATOR_URL/sim/stats" | json_field "$1"
}

print_intent() {
    api_get_intent "$1" | python -m json.tool
}

print_transition_history() {
    api_get_intent "$1" | python -c '
import json,sys
for transition in json.load(sys.stdin)["transitions"]:
    print("{actor}: {fromState} -> {toState} ({cause})".format(**transition))
'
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

post_webhook() {
    local body="$1"
    local signature="${2:-}"
    local -a arguments=(
        --silent --show-error --output /dev/null --write-out '%{http_code}'
        --request POST "$APP_URL/v1/webhooks/simpsp"
        --header 'Content-Type: application/json'
        --data-binary "$body"
    )
    if [[ -n "$signature" ]]; then
        arguments+=(--header "X-Sim-Signature: $signature")
    fi
    curl "${arguments[@]}"
}

signature_for() {
    local secret="$1"
    local timestamp="$2"
    local body="$3"
    python - "$secret" "$timestamp" "$body" <<'PY'
import hashlib
import hmac
import sys

secret, timestamp, body = sys.argv[1:]
message = timestamp.encode("ascii") + b"." + body.encode("utf-8")
print("t={},v1={}".format(
    timestamp,
    hmac.new(secret.encode("utf-8"), message, hashlib.sha256).hexdigest(),
))
PY
}

wait_for_health() {
    local attempt
    for attempt in $(seq 1 90); do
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

case "$(uname -s)" in
    MINGW*|MSYS*) DEMO_SHELL='Git Bash' ;;
    Linux*)
        if [[ -n "${WSL_DISTRO_NAME:-}" ]]; then DEMO_SHELL='WSL Bash'; else DEMO_SHELL='Bash'; fi
        ;;
    *) DEMO_SHELL='Bash' ;;
esac
printf 'Environment: %s, PAYROUTE_PORT=%s\n' "$DEMO_SHELL" "$APP_PORT"
printf 'PayRoute Phase 4 webhook demo\n'
printf 'The demo recreates Compose containers and preserves the PostgreSQL volume.\n'

printf '\nStarting a fresh Compose stack in simulator test mode for protected attack demonstrations.\n'
export SIM_TEST_MODE=true
docker_compose_quiet down --remove-orphans
DEMO_STACK_STARTED=true
docker_compose_quiet build --quiet
docker_compose_quiet up --detach --quiet-pull
wait_for_health || fail_step 'application and simulator did not become healthy'
SIM_WEBHOOK_SECRET=$(docker compose exec -T simulator printenv SIM_WEBHOOK_SECRET | tr -d '\r')
JWT_SECRET=$(docker compose exec -T payroute printenv PAYROUTE_JWT_SECRET | tr -d '\r')
JWT_ISSUER=$(docker compose exec -T payroute printenv PAYROUTE_JWT_ISSUER | tr -d '\r')
DB_OWNER=$(docker compose exec -T postgres printenv POSTGRES_USER | tr -d '\r')
ADMIN_TOKEN=$(issue_admin_token)
reset_response=$(curl --silent --show-error --fail --request POST "$SIMULATOR_URL/sim/reset")
assert_equal "$(printf '%s' "$reset_response" | json_field status)" "reset" 'simulator reset'
printf 'Fresh Compose containers are healthy; simulator state has been reset.\n'

begin_step 1 'Run a normal authorization and capture; inspect the acknowledged push events.'
set_simulator_config approve capture_success push false 0 250 0.0 0.0
create_intent "phase4-normal-$(python -c 'import uuid; print(uuid.uuid4())')"
NORMAL_INTENT_ID="$CREATED_INTENT_ID"
confirm_file=$(mktemp)
confirm_status=$(api_post_state confirm "$NORMAL_INTENT_ID" "$confirm_file")
assert_equal "$confirm_status" "200" 'normal confirm HTTP status'
assert_equal "$(cat "$confirm_file" | json_field state)" "AUTHORISED" 'normal authorization state'
capture_file=$(mktemp)
capture_status=$(api_post_state capture "$NORMAL_INTENT_ID" "$capture_file")
assert_equal "$capture_status" "200" 'normal capture HTTP status'
assert_equal "$(cat "$capture_file" | json_field state)" "CAPTURED" 'normal capture state'
rm -f "$confirm_file" "$capture_file"
wait_for_delivery_acks 2
assert_equal "$(admin_event_outcome "$NORMAL_INTENT_ID" authorization.approved)" "ALREADY_APPLIED" 'normal authorization webhook outcome'
assert_equal "$(admin_event_outcome "$NORMAL_INTENT_ID" capture.captured)" "ALREADY_APPLIED" 'normal capture webhook outcome'
print_admin_events "$NORMAL_INTENT_ID"
pass_step 'normal synchronous flow completed and both push webhooks were stored as ALREADY_APPLIED'

begin_step 2 'Resolve UNKNOWN authorization from a push webhook and print its transition history.'
set_simulator_config timeout_after_success capture_success push false 0 300 0.0 0.0
create_intent "phase4-auth-unknown-$(python -c 'import uuid; print(uuid.uuid4())')"
AUTH_UNKNOWN_INTENT_ID="$CREATED_INTENT_ID"
auth_unknown_file=$(mktemp)
auth_unknown_status=$(api_post_state confirm "$AUTH_UNKNOWN_INTENT_ID" "$auth_unknown_file")
assert_equal "$auth_unknown_status" "202" 'unknown authorization HTTP status'
assert_equal "$(cat "$auth_unknown_file" | json_field state)" "UNKNOWN" 'initial authorization state'
rm -f "$auth_unknown_file"
printf 'Intent before webhook:\n'
print_intent "$AUTH_UNKNOWN_INTENT_ID"
wait_for_intent_state "$AUTH_UNKNOWN_INTENT_ID" AUTHORISED
printf 'Intent after webhook:\n'
print_intent "$AUTH_UNKNOWN_INTENT_ID"
printf 'Transition history:\n'
print_transition_history "$AUTH_UNKNOWN_INTENT_ID"
assert_equal "$(admin_event_outcome "$AUTH_UNKNOWN_INTENT_ID" authorization.approved)" "APPLIED" 'authorization webhook outcome'
pass_step 'authorization timeout returned UNKNOWN and its signed push webhook resolved it to AUTHORISED'

begin_step 3 'Resolve UNKNOWN capture by webhook; verify one ledger entry, trial balance, and ledger invariants.'
set_simulator_config approve timeout_after_success push false 0 1500 0.0 0.0
create_intent "phase4-capture-unknown-$(python -c 'import uuid; print(uuid.uuid4())')"
CAPTURE_UNKNOWN_INTENT_ID="$CREATED_INTENT_ID"
capture_confirm_file=$(mktemp)
capture_confirm_status=$(api_post_state confirm "$CAPTURE_UNKNOWN_INTENT_ID" "$capture_confirm_file")
assert_equal "$capture_confirm_status" "200" 'capture scenario authorization HTTP status'
assert_equal "$(cat "$capture_confirm_file" | json_field state)" "AUTHORISED" 'capture scenario authorization state'
rm -f "$capture_confirm_file"
capture_unknown_file=$(mktemp)
capture_unknown_status=$(api_post_state capture "$CAPTURE_UNKNOWN_INTENT_ID" "$capture_unknown_file")
assert_equal "$capture_unknown_status" "202" 'unknown capture HTTP status'
assert_equal "$(cat "$capture_unknown_file" | json_field state)" "UNKNOWN" 'initial capture state'
rm -f "$capture_unknown_file"
initial_capture_entries=$(db_scalar "SELECT count(*) FROM ledger_entry WHERE intent_id = '$CAPTURE_UNKNOWN_INTENT_ID' AND entry_type = 'CAPTURE';")
assert_equal "$initial_capture_entries" "0" 'ledger entries before capture webhook'
printf 'Intent before webhook:\n'
print_intent "$CAPTURE_UNKNOWN_INTENT_ID"
wait_for_intent_state "$CAPTURE_UNKNOWN_INTENT_ID" CAPTURED
printf 'Intent after webhook:\n'
print_intent "$CAPTURE_UNKNOWN_INTENT_ID"
capture_entries=$(db_scalar "SELECT count(*) FROM ledger_entry WHERE intent_id = '$CAPTURE_UNKNOWN_INTENT_ID' AND entry_type = 'CAPTURE';")
assert_equal "$capture_entries" "1" 'capture ledger entry count'
printf 'Capture ledger entry and postings:\n'
db_owner --command "
    SELECT entry.id || ' | ' || entry.idempotency_key || ' | ' ||
           account.code || ' | debit=' || posting.debit_minor || ' | credit=' || posting.credit_minor
    FROM ledger_entry entry
    JOIN posting ON posting.entry_id = entry.id
    JOIN account ON account.id = posting.account_id
    WHERE entry.intent_id = '$CAPTURE_UNKNOWN_INTENT_ID'
      AND entry.entry_type = 'CAPTURE'
    ORDER BY posting.line_no;"
printf 'Trial balance:\n'
print_trial_balance
assert_ledger_invariants
printf 'Ledger invariants: PASS\n'
pass_step 'UNKNOWN capture resolved, exactly one ledger entry was posted, and all ledger invariants passed'

begin_step 4 'Drop every webhook during a silent capture and show the PSP-held outcome for Phase 5.'
set_simulator_config approve timeout_after_success push false 0 250 0.0 1.0
captures_before=$(sim_stat captures_held)
drops_before=$(sim_stat deliveries_dropped)
create_intent "phase4-dropped-capture-$(python -c 'import uuid; print(uuid.uuid4())')"
DROPPED_INTENT_ID="$CREATED_INTENT_ID"
dropped_confirm_file=$(mktemp)
dropped_confirm_status=$(api_post_state confirm "$DROPPED_INTENT_ID" "$dropped_confirm_file")
assert_equal "$dropped_confirm_status" "200" 'dropped scenario authorization HTTP status'
rm -f "$dropped_confirm_file"
dropped_capture_file=$(mktemp)
dropped_capture_status=$(api_post_state capture "$DROPPED_INTENT_ID" "$dropped_capture_file")
assert_equal "$dropped_capture_status" "202" 'dropped scenario capture HTTP status'
assert_equal "$(cat "$dropped_capture_file" | json_field state)" "UNKNOWN" 'dropped scenario final state'
rm -f "$dropped_capture_file"
assert_equal "$(api_get_intent "$DROPPED_INTENT_ID" | json_field state)" "UNKNOWN" 'dropped intent remains unresolved'
assert_equal "$(db_scalar "SELECT count(*) FROM ledger_entry WHERE intent_id = '$DROPPED_INTENT_ID' AND entry_type = 'CAPTURE';")" "0" 'dropped capture ledger entry count'
assert_equal "$(sim_stat captures_held)" "$((captures_before + 1))" 'simulator held capture count'
assert_equal "$(sim_stat deliveries_dropped)" "$((drops_before + 2))" 'dropped authorization and capture webhook count'
printf 'Intent %s remains UNKNOWN; simulator captures_held=%s, deliveries_dropped=%s.\n' \
    "$DROPPED_INTENT_ID" "$(sim_stat captures_held)" "$(sim_stat deliveries_dropped)"
printf 'This is what the Phase 5 resolver will fix.\n'
pass_step 'simulator held the capture but dropped its webhook; PayRoute remains UNKNOWN without a ledger entry'

begin_step 5 'Duplicate every push delivery; prove two acknowledgements per event and one ledger entry.'
set_simulator_config approve capture_success push false 0 250 1.0 0.0
acks_before=$(sim_stat deliveries_acked)
created_before=$(sim_stat webhook_events_created)
create_intent "phase4-duplicates-$(python -c 'import uuid; print(uuid.uuid4())')"
DUPLICATE_INTENT_ID="$CREATED_INTENT_ID"
duplicate_confirm_file=$(mktemp)
duplicate_confirm_status=$(api_post_state confirm "$DUPLICATE_INTENT_ID" "$duplicate_confirm_file")
assert_equal "$duplicate_confirm_status" "200" 'duplicate scenario confirm HTTP status'
rm -f "$duplicate_confirm_file"
duplicate_capture_file=$(mktemp)
duplicate_capture_status=$(api_post_state capture "$DUPLICATE_INTENT_ID" "$duplicate_capture_file")
assert_equal "$duplicate_capture_status" "200" 'duplicate scenario capture HTTP status'
rm -f "$duplicate_capture_file"
wait_for_delivery_acks "$((acks_before + 4))"
created_delta=$(($(sim_stat webhook_events_created) - created_before))
acks_delta=$(($(sim_stat deliveries_acked) - acks_before))
assert_equal "$created_delta" "2" 'new stored simulator event count'
assert_equal "$acks_delta" "$((created_delta * 2))" 'duplicate delivery acknowledgements'
duplicate_rows=$(db_scalar "SELECT count(*) FROM psp_webhook_event WHERE intent_id = '$DUPLICATE_INTENT_ID';")
assert_equal "$duplicate_rows" "2" 'one stored app row per unique event'
duplicate_ledger_entries=$(db_scalar "SELECT count(*) FROM ledger_entry WHERE intent_id = '$DUPLICATE_INTENT_ID' AND entry_type = 'CAPTURE';")
assert_equal "$duplicate_ledger_entries" "1" 'duplicate scenario capture ledger entry count'
printf 'Simulator stored events=%s, deliveries_acked=%s; app event rows=%s; capture ledger entries=%s.\n' \
    "$created_delta" "$acks_delta" "$duplicate_rows" "$duplicate_ledger_entries"
pass_step 'each event was acknowledged twice, stored once, and capture posted exactly one ledger entry'

begin_step 6 'Deliver result before pending; verify the late pending event is informational and state is unchanged.'
set_simulator_config approve capture_success push true 1200 250 0.0 0.0
late_acks_before=$(sim_stat deliveries_acked)
late_created_before=$(sim_stat webhook_events_created)
create_intent "phase4-late-pending-$(python -c 'import uuid; print(uuid.uuid4())')"
LATE_PENDING_INTENT_ID="$CREATED_INTENT_ID"
late_confirm_file=$(mktemp)
late_confirm_status=$(api_post_state confirm "$LATE_PENDING_INTENT_ID" "$late_confirm_file")
assert_equal "$late_confirm_status" "200" 'late-pending confirm HTTP status'
assert_equal "$(cat "$late_confirm_file" | json_field state)" "AUTHORISED" 'state before late pending'
rm -f "$late_confirm_file"
late_created_delta=$(($(sim_stat webhook_events_created) - late_created_before))
assert_equal "$late_created_delta" "2" 'late-pending event count'
wait_for_delivery_acks "$((late_acks_before + 2))"
assert_equal "$(admin_event_outcome "$LATE_PENDING_INTENT_ID" authorization.pending)" "IGNORED_INFORMATIONAL" 'late pending outcome'
assert_equal "$(admin_event_outcome "$LATE_PENDING_INTENT_ID" authorization.approved)" "ALREADY_APPLIED" 'authorization result outcome'
assert_equal "$(api_get_intent "$LATE_PENDING_INTENT_ID" | json_field state)" "AUTHORISED" 'state after late pending'
print_admin_events "$LATE_PENDING_INTENT_ID"
pass_step 'the delayed pending delivery arrived after the result, was IGNORED_INFORMATIONAL, and did not change state'

begin_step 7 'Reject tampered, wrong-secret, expired, and unsigned held deliveries without storing any event.'
set_simulator_config approve capture_success hold false 0 0 0.0 0.0
create_intent "phase4-attacks-$(python -c 'import uuid; print(uuid.uuid4())')"
ATTACK_INTENT_ID="$CREATED_INTENT_ID"
attack_confirm_file=$(mktemp)
attack_confirm_status=$(api_post_state confirm "$ATTACK_INTENT_ID" "$attack_confirm_file")
assert_equal "$attack_confirm_status" "200" 'held attack setup confirm HTTP status'
rm -f "$attack_confirm_file"
attack_key=$(db_scalar "SELECT psp_idempotency_key FROM payment_attempt WHERE intent_id = '$ATTACK_INTENT_ID' AND operation = 'AUTH' ORDER BY attempt_no DESC LIMIT 1;")
event_list=$(curl --silent --show-error --fail "$SIMULATOR_URL/sim/webhooks/events")
attack_event_id=$(printf '%s' "$event_list" | python -c '
import json,sys
key=sys.argv[1]
events=[event for event in json.load(sys.stdin) if event["data"]["idempotency_key"]==key]
print(events[-1]["event_id"] if events else "MISSING")
' "$attack_key")
[[ "$attack_event_id" != MISSING ]] || fail_step 'simulator did not retain the held authorization event'
delivery=$(curl --silent --show-error --fail "$SIMULATOR_URL/sim/webhooks/events/$attack_event_id/delivery")
attack_body=$(printf '%s' "$delivery" | python -c 'import json,sys; print(json.load(sys.stdin)["body"], end="")')
valid_signature=$(printf '%s' "$delivery" | python -c 'import json,sys; print(json.load(sys.stdin)["headers"]["X-Sim-Signature"])')
events_before_attacks=$(db_scalar "SELECT count(*) FROM psp_webhook_event;")

tampered_body=$(printf '%s' "$attack_body" | python -c '
import sys
body=sys.stdin.read()
if "evt_" not in body:
    raise SystemExit("event id prefix not found")
print(body.replace("evt_", "eft_", 1), end="")
')
tampered_status=$(post_webhook "$tampered_body" "$valid_signature")
assert_equal "$tampered_status" "401" 'tampered-body response'

current_timestamp=$(python -c 'import time; print(int(time.time()))')
wrong_secret=$(python -c 'import secrets; print(secrets.token_hex(32))')
wrong_signature=$(signature_for "$wrong_secret" "$current_timestamp" "$attack_body")
unset wrong_secret
wrong_secret_status=$(post_webhook "$attack_body" "$wrong_signature")
assert_equal "$wrong_secret_status" "401" 'wrong-secret response'

old_delivery=$(curl --silent --show-error --fail \
    "$SIMULATOR_URL/sim/webhooks/events/$attack_event_id/delivery?timestamp=1")
old_signature=$(printf '%s' "$old_delivery" | python -c 'import json,sys; print(json.load(sys.stdin)["headers"]["X-Sim-Signature"])')
old_timestamp_status=$(post_webhook "$attack_body" "$old_signature")
assert_equal "$old_timestamp_status" "401" 'old-timestamp response'

missing_signature_status=$(post_webhook "$attack_body")
assert_equal "$missing_signature_status" "401" 'missing-signature response'
assert_equal "$(db_scalar "SELECT count(*) FROM psp_webhook_event;")" "$events_before_attacks" 'stored event count after rejected attacks'
printf 'tampered=%s wrong_secret=%s old_timestamp=%s unsigned=%s; app event rows unchanged at %s.\n' \
    "$tampered_status" "$wrong_secret_status" "$old_timestamp_status" \
    "$missing_signature_status" "$events_before_attacks"
pass_step 'all four invalid deliveries returned 401 and none claimed an event id in the database'

begin_step 8 'Emit a signed mismatched capture event; verify MISMATCH is visible and state remains unchanged.'
set_simulator_config approve timeout_after_success hold false 0 0 0.0 0.0
create_intent "phase4-mismatch-$(python -c 'import uuid; print(uuid.uuid4())')"
MISMATCH_INTENT_ID="$CREATED_INTENT_ID"
mismatch_confirm_file=$(mktemp)
mismatch_confirm_status=$(api_post_state confirm "$MISMATCH_INTENT_ID" "$mismatch_confirm_file")
assert_equal "$mismatch_confirm_status" "200" 'mismatch scenario authorization HTTP status'
rm -f "$mismatch_confirm_file"
mismatch_capture_file=$(mktemp)
mismatch_capture_status=$(api_post_state capture "$MISMATCH_INTENT_ID" "$mismatch_capture_file")
assert_equal "$mismatch_capture_status" "202" 'mismatch scenario capture HTTP status'
assert_equal "$(cat "$mismatch_capture_file" | json_field state)" "UNKNOWN" 'mismatch scenario initial state'
rm -f "$mismatch_capture_file"
mismatch_key=$(db_scalar "SELECT psp_idempotency_key FROM payment_attempt WHERE intent_id = '$MISMATCH_INTENT_ID' AND operation = 'CAPTURE' ORDER BY attempt_no DESC LIMIT 1;")
authorization_id=$(db_scalar "SELECT psp_ref FROM payment_attempt WHERE intent_id = '$MISMATCH_INTENT_ID' AND operation = 'AUTH' AND state = 'SUCCEEDED' ORDER BY attempt_no DESC LIMIT 1;")
mismatch_event_id="evt_demo_mismatch_$(python -c 'import uuid; print(uuid.uuid4().hex)')"
mismatch_payload=$(python - "$mismatch_key" "$MISMATCH_INTENT_ID" "$authorization_id" "$mismatch_event_id" <<'PY'
import json
import sys

key, intent_id, authorization_id, event_id = sys.argv[1:]
print(json.dumps({
    "type": "capture.captured",
    "idempotency_key": key,
    "reference": intent_id,
    "authorization_id": authorization_id,
    "capture_id": "capture-demo-mismatch",
    "amount_minor": 1201,
    "currency": "INR",
    "decline_code": None,
    "event_id": event_id,
}))
PY
)
mismatch_delivery=$(curl --silent --show-error --fail \
    --request POST "$SIMULATOR_URL/sim/webhooks/emit" \
    --header 'Content-Type: application/json' \
    --data-binary "$mismatch_payload")
mismatch_body=$(printf '%s' "$mismatch_delivery" | python -c 'import json,sys; print(json.load(sys.stdin)["body"], end="")')
mismatch_signature=$(printf '%s' "$mismatch_delivery" | python -c 'import json,sys; print(json.load(sys.stdin)["headers"]["X-Sim-Signature"])')
mismatch_response_file=$(mktemp)
mismatch_response_status=$(curl --silent --show-error \
    --output "$mismatch_response_file" --write-out '%{http_code}' \
    --request POST "$APP_URL/v1/webhooks/simpsp" \
    --header 'Content-Type: application/json' \
    --header "X-Sim-Signature: $mismatch_signature" \
    --data-binary "$mismatch_body")
assert_equal "$mismatch_response_status" "200" 'mismatch event HTTP status'
assert_equal "$(cat "$mismatch_response_file" | json_field outcome)" "MISMATCH" 'mismatch event outcome'
rm -f "$mismatch_response_file"
assert_equal "$(api_get_intent "$MISMATCH_INTENT_ID" | json_field state)" "UNKNOWN" 'mismatch leaves intent unchanged'
assert_equal "$(db_scalar "SELECT count(*) FROM ledger_entry WHERE intent_id = '$MISMATCH_INTENT_ID' AND entry_type = 'CAPTURE';")" "0" 'mismatch creates no ledger entry'
assert_equal "$(admin_event_outcome "$MISMATCH_INTENT_ID" capture.captured)" "MISMATCH" 'mismatch visible in admin endpoint'
print_admin_events "$MISMATCH_INTENT_ID"
pass_step 'correctly signed amount mismatch was stored as MISMATCH; intent and ledger were unchanged'

printf '\nAll Phase 4 demo checks passed.\n'
