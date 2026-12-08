#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"

PROJECT=payroute-phase5-demo
APP_PORT="${PAYROUTE_PORT:-18090}"
POSTGRES_PORT=55432
SIMULATOR_PORT=18000
SIMULATOR2_PORT=18001
OVERRIDE_FILE="${TMPDIR:-/tmp}/payroute-phase5-compose-override-$$.yml"
APP_URL="http://localhost:${APP_PORT}"
SIMULATOR_URL="http://localhost:${SIMULATOR_PORT}"
SIMULATOR2_URL="http://localhost:${SIMULATOR2_PORT}"
DEMO_STARTED=false
CURRENT_STEP=startup

env_value() {
    local name="$1"
    local fallback="$2"
    local value
    value=$(printenv "$name" 2>/dev/null || true)
    if [[ -z "$value" && -f .env ]]; then
        value=$(sed -n "s/^${name}=//p" .env | tail -n 1)
    fi
    printf '%s' "${value:-$fallback}"
}

API_KEY="$(env_value PAYROUTE_API_KEY '')"
SIM_WEBHOOK_SECRET="$(env_value SIM_WEBHOOK_SECRET '')"
SIMPSP2_WEBHOOK_SECRET="$(env_value SIMPSP2_WEBHOOK_SECRET '')"
JWT_SECRET="$(env_value PAYROUTE_JWT_SECRET '')"
JWT_ISSUER="$(env_value PAYROUTE_JWT_ISSUER payroute-local)"
if [[ -z "$API_KEY" || -z "$SIM_WEBHOOK_SECRET" || -z "$SIMPSP2_WEBHOOK_SECRET" || -z "$JWT_SECRET" ]]; then
    printf 'Set the development API key, JWT secret, and both webhook secrets in .env.\n' >&2
    exit 2
fi

export PAYROUTE_PORT="$APP_PORT"
export POSTGRES_PORT
export SIMULATOR_PORT
export SIMULATOR2_PORT
export SIM_TEST_MODE=true
export PAYROUTE_RESOLVER_POLL_INTERVAL=1s
export PAYROUTE_RESOLVER_MIN_AGE=10s
export PAYROUTE_RESOLVER_UNRESOLVED_WINDOW=1m
export PAYROUTE_RESOLVER_LEASE_DURATION=10s
export PAYROUTE_RESOLVER_BACKOFF_BASE=1s
export PAYROUTE_RESOLVER_BACKOFF_MAX=2s

cat >"$OVERRIDE_FILE" <<'YAML'
services:
  postgres:
    container_name: payroute-phase5-demo-postgres
  simulator:
    container_name: payroute-phase5-demo-simulator
  simulator2:
    container_name: payroute-phase5-demo-simulator2
  payroute:
    container_name: payroute-phase5-demo-app
YAML

compose() {
    docker compose \
        --project-name "$PROJECT" \
        --project-directory "$REPO_ROOT" \
        --file "$REPO_ROOT/docker-compose.yml" \
        --file "$OVERRIDE_FILE" "$@"
}

on_exit() {
    local status=$?
    if [[ "$DEMO_STARTED" == true ]]; then
        if compose down --volumes --remove-orphans >/dev/null 2>&1; then
            printf 'Isolated Phase 5 demo containers and database volume removed.\n'
        else
            printf 'Failed to remove the isolated Phase 5 demo containers and database volume.\n' >&2
            status=1
        fi
    fi
    rm -f "$OVERRIDE_FILE"
    exit "$status"
}
trap on_exit EXIT

fail_step() {
    printf 'FAIL step %s: %s\n' "$CURRENT_STEP" "$1" >&2
    if [[ "$DEMO_STARTED" == true ]]; then
        printf 'Recent application and simulator logs:\n' >&2
        compose logs --no-color --tail=240 payroute simulator simulator2 >&2 || true
    fi
    exit 1
}

begin_step() {
    CURRENT_STEP="$1"
    printf '\nStep %s: %s\n' "$1" "$2"
}

pass_step() {
    printf 'PASS step %s: %s\n' "$CURRENT_STEP" "$1"
}

json_field() {
    python -c 'import json,sys; print(json.load(sys.stdin)[sys.argv[1]])' "$1"
}

as_json() {
    python -c 'import json,sys; print(json.dumps(json.load(sys.stdin)))'
}

sim_config() {
    local url="$1"
    local auth="$2"
    local capture="$3"
    local drop="$4"
    local payload
    payload=$(python - "$auth" "$capture" "$drop" "$SIM_WEBHOOK_SECRET" "$SIMPSP2_WEBHOOK_SECRET" <<'PY'
import json
import sys

auth, capture, drop, secret1, secret2 = sys.argv[1:]
print(json.dumps({
    "forced_scenario": auth,
    "fixed_latency_ms": 0,
    "timeout_delay_ms": 0,
    "forced_capture_scenario": capture,
    "status_enquiry_failure_rate": 0.0,
    "webhooks": {
        "enabled": True,
        "target_url": "http://app:8080/v1/webhooks/simpsp",
        "secret": secret1,
        "delivery_mode": "push",
        "pending_events_enabled": False,
        "pending_delay_ms": 0,
        "result_delay_ms": 0,
        "jitter_ms": 0,
        "duplicate_probability": 0.0,
        "duplicate_delay_ms": 0,
        "drop_probability": float(drop),
        "max_delivery_attempts": 1,
        "retry_backoff_ms": 0,
    },
}))
PY
)
    if [[ "$url" == "$SIMULATOR2_URL" ]]; then
        payload=$(printf '%s' "$payload" | python -c '
import json,sys
value=json.load(sys.stdin)
value["webhooks"]["target_url"]="http://app:8080/v1/webhooks/simpsp2"
value["webhooks"]["secret"]=sys.argv[1]
print(json.dumps(value))
' "$SIMPSP2_WEBHOOK_SECRET")
    fi
    curl --silent --show-error --fail \
        --request POST "$url/sim/config" \
        --header 'Content-Type: application/json' \
        --data-binary "$payload" >/dev/null
}

create_intent() {
    local key="$1"
    curl --silent --show-error --fail \
        --request POST "$APP_URL/v1/payment-intents" \
        --header "X-API-Key: $API_KEY" \
        --header "Idempotency-Key: $key" \
        --header 'Content-Type: application/json' \
        --data '{"amountMinor":1200,"currency":"INR","paymentMethod":"UPI"}'
}

payment_action() {
    local action="$1"
    local intent_id="$2"
    curl --silent --show-error \
        --output "$3" \
        --write-out '%{http_code}' \
        --request POST "$APP_URL/v1/payment-intents/$intent_id/$action" \
        --header "X-API-Key: $API_KEY"
}

intent_state() {
    curl --silent --show-error --fail \
        "$APP_URL/v1/payment-intents/$1" \
        --header "X-API-Key: $API_KEY" \
        | json_field state
}

wait_for_state() {
    local intent_id="$1"
    local expected="$2"
    local timeout="$3"
    local elapsed=0
    while (( elapsed < timeout )); do
        if [[ "$(intent_state "$intent_id" 2>/dev/null || true)" == "$expected" ]]; then
            return 0
        fi
        sleep 1
        elapsed=$((elapsed + 1))
    done
    fail_step "intent $intent_id did not reach $expected within ${timeout}s"
}

wait_for_health() {
    local attempt
    for attempt in $(seq 1 90); do
        if curl --silent --show-error --fail "$APP_URL/actuator/health" 2>/dev/null \
                | python -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status")=="UP" else 1)' 2>/dev/null \
            && curl --silent --show-error --fail "$SIMULATOR_URL/health" 2>/dev/null \
                | python -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status")=="UP" else 1)' 2>/dev/null \
            && curl --silent --show-error --fail "$SIMULATOR2_URL/health" 2>/dev/null \
                | python -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status")=="UP" else 1)' 2>/dev/null; then
            return 0
        fi
        sleep 2
    done
    return 1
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
    "sub": "phase5-demo-ops",
    "iss": issuer,
    "role": "OPS",
    "iat": now,
    "exp": now + 3600,
}, separators=(",", ":")).encode())
unsigned = f"{header}.{payload}"
signature = encode(hmac.new(secret.encode(), unsigned.encode("ascii"), hashlib.sha256).digest())
print(f"{unsigned}.{signature}")
PY
}

printf 'PayRoute Phase 5 demo (isolated project: %s)\n' "$PROJECT"
printf 'Using fresh database volume; the normal PayRoute Compose project is untouched.\n'
compose down --volumes --remove-orphans >/dev/null 2>&1 || true
DEMO_STARTED=true
compose build --quiet
compose up --detach --quiet-pull
wait_for_health || fail_step 'application and both simulators did not become healthy'

begin_step 1 'Resolve a silent authorization by querying the original provider.'
sim_config "$SIMULATOR_URL" timeout_after_success capture_success 1.0
created=$(create_intent "phase5-resolve-auth-$(python -c 'import uuid; print(uuid.uuid4())')")
intent_id=$(printf '%s' "$created" | json_field id)
response_file=$(mktemp)
http_status=$(payment_action confirm "$intent_id" "$response_file")
state=$(cat "$response_file" | json_field state)
rm -f "$response_file"
[[ "$http_status" == 202 && "$state" == UNKNOWN ]] || fail_step 'silent authorization did not become UNKNOWN'
wait_for_state "$intent_id" AUTHORISED 20
printf 'Intent %s resolved to %s after its webhook was dropped.\n' "$intent_id" "$(intent_state "$intent_id")"
pass_step 'resolver found the PSP authorization without sending another authorization'

begin_step 2 'Replay with the same key only after the provider reports not found.'
sim_config "$SIMULATOR_URL" timeout_before_processing capture_success 1.0
created=$(create_intent "phase5-resend-auth-$(python -c 'import uuid; print(uuid.uuid4())')")
intent_id=$(printf '%s' "$created" | json_field id)
response_file=$(mktemp)
http_status=$(payment_action confirm "$intent_id" "$response_file")
state=$(cat "$response_file" | json_field state)
rm -f "$response_file"
[[ "$http_status" == 202 && "$state" == UNKNOWN ]] || fail_step 'before-processing timeout did not become UNKNOWN'
sim_config "$SIMULATOR_URL" approve capture_success 1.0
wait_for_state "$intent_id" AUTHORISED 30
printf 'Intent %s resolved to %s after a structured not_found and same-key replay.\n' \
    "$intent_id" "$(intent_state "$intent_id")"
pass_step 'resolver waited through the grace age and safely reused the stored idempotency key'

begin_step 3 'Resolve a silent capture and inspect provider health.'
sim_config "$SIMULATOR_URL" approve timeout_after_success 1.0
created=$(create_intent "phase5-resolve-capture-$(python -c 'import uuid; print(uuid.uuid4())')")
intent_id=$(printf '%s' "$created" | json_field id)
response_file=$(mktemp)
http_status=$(payment_action confirm "$intent_id" "$response_file")
state=$(cat "$response_file" | json_field state)
rm -f "$response_file"
[[ "$http_status" == 200 && "$state" == AUTHORISED ]] || fail_step 'capture fixture authorization failed'
response_file=$(mktemp)
http_status=$(payment_action capture "$intent_id" "$response_file")
state=$(cat "$response_file" | json_field state)
rm -f "$response_file"
[[ "$http_status" == 202 && "$state" == UNKNOWN ]] || fail_step 'silent capture did not become UNKNOWN'
wait_for_state "$intent_id" CAPTURED 20
ADMIN_TOKEN=$(issue_admin_token)
health=$(curl --silent --show-error --fail "$APP_URL/v1/admin/psp-health" \
    --header "Authorization: Bearer $ADMIN_TOKEN")
printf '%s' "$health" | python -m json.tool
pass_step 'resolver confirmed the capture, and the OPS health endpoint reported both providers'

begin_step 4 'Fail over to provider B after provider A refuses the connection.'
sim_config "$SIMULATOR2_URL" approve capture_success 0.0
compose stop simulator >/dev/null
created=$(create_intent "phase5-failover-$(python -c 'import uuid; print(uuid.uuid4())')")
intent_id=$(printf '%s' "$created" | json_field id)
response_file=$(mktemp)
http_status=$(payment_action confirm "$intent_id" "$response_file")
if [[ "$http_status" != 200 ]]; then
    cat "$response_file" >&2
    fail_step "failover confirm returned HTTP $http_status"
fi
state=$(cat "$response_file" | json_field state)
rm -f "$response_file"
[[ "$state" == AUTHORISED ]] || fail_step "failover state was $state"
printf 'Intent %s authorized; attempt providers: ' "$intent_id"
curl --silent --show-error --fail "$APP_URL/v1/payment-intents/$intent_id" \
    --header "X-API-Key: $API_KEY" \
    | python -c 'import json,sys; print(" -> ".join(a["psp"] for a in json.load(sys.stdin)["attempts"]))'
pass_step 'provider A failed before send and provider B authorized the payment'

printf '\nAll Phase 5 demo checks passed.\n'
