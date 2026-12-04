import asyncio
import hashlib
import json
import math
import os
from statistics import NormalDist
import uuid
from typing import Literal

from fastapi import FastAPI, Header, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field, model_validator

Outcome = Literal[
    "approve",
    "decline",
    "timeout_before_processing",
    "timeout_after_success",
    "5xx_before_processing",
    "5xx_after_success",
]

OUTCOMES: tuple[Outcome, ...] = (
    "approve",
    "decline",
    "timeout_before_processing",
    "timeout_after_success",
    "5xx_before_processing",
    "5xx_after_success",
)
DECLINE_CODES = ("insufficient_funds", "do_not_honour", "card_expired")
ID_NAMESPACE = uuid.UUID("11111111-2222-3333-4444-555555555555")


class SimulatorConfig(BaseModel):
    model_config = ConfigDict(extra="forbid")

    seed: int = 1
    approve_probability: float = Field(default=0.80, ge=0, le=1)
    decline_probability: float = Field(default=0.10, ge=0, le=1)
    timeout_before_processing_probability: float = Field(default=0.02, ge=0, le=1)
    timeout_after_success_probability: float = Field(default=0.02, ge=0, le=1)
    five_xx_before_processing_probability: float = Field(default=0.03, ge=0, le=1)
    five_xx_after_success_probability: float = Field(default=0.03, ge=0, le=1)
    latency_mu: float = 4.0
    latency_sigma: float = Field(default=0.25, ge=0)
    fixed_latency_ms: int | None = Field(default=None, ge=0)
    timeout_delay_ms: int = Field(default=3000, ge=0)
    forced_scenario: Outcome | None = None
    status_enquiry_failure_rate: float = Field(default=0.0, ge=0, le=1)

    @model_validator(mode="after")
    def probabilities_sum_to_one(self):
        total = sum(self.probabilities)
        if not math.isclose(total, 1.0, rel_tol=0.0, abs_tol=1e-9):
            raise ValueError(f"outcome probabilities must sum to 1.0 (got {total})")
        return self

    @property
    def probabilities(self) -> tuple[float, ...]:
        return (
            self.approve_probability,
            self.decline_probability,
            self.timeout_before_processing_probability,
            self.timeout_after_success_probability,
            self.five_xx_before_processing_probability,
            self.five_xx_after_success_probability,
        )


class AuthorizationRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    reference: str = Field(min_length=1)
    amount_minor: int = Field(gt=0)
    currency: str = Field(min_length=3, max_length=3)


class AuthorizationResponse(BaseModel):
    id: str
    status: Literal["approved", "declined"]
    decline_code: str | None


class StoredAuthorization(BaseModel):
    request_hash: str
    outcome: Outcome
    response: AuthorizationResponse


app = FastAPI(title="PayRoute PSP Simulator", version="1.0.0")
config = SimulatorConfig()
records: dict[str, StoredAuthorization] = {}
authorisations_held = 0
requests_received = 0
outcome_counts = {outcome: 0 for outcome in OUTCOMES}
test_mode = os.getenv("SIM_TEST_MODE", "false").lower() == "true"


def _uniforms(seed: int, key: str) -> tuple[float, float]:
    digest = hashlib.sha256(f"{seed}:{key}".encode("utf-8")).digest()
    scale = float(1 << 64)
    return (
        int.from_bytes(digest[0:8], "big") / scale,
        int.from_bytes(digest[8:16], "big") / scale,
    )


def _uniform(seed: int, key: str) -> float:
    digest = hashlib.sha256(f"{seed}:{key}".encode("utf-8")).digest()
    return int.from_bytes(digest[0:8], "big") / float(1 << 64)


def _scenario_for(key: str) -> Outcome:
    if config.forced_scenario is not None:
        return config.forced_scenario
    choice, _ = _uniforms(config.seed, key)
    cumulative = 0.0
    for outcome, probability in zip(OUTCOMES, config.probabilities, strict=True):
        cumulative += probability
        if choice < cumulative:
            return outcome
    return OUTCOMES[-1]


def _latency_ms(key: str) -> int:
    if config.fixed_latency_ms is not None:
        return config.fixed_latency_ms
    _, uniform = _uniforms(config.seed, key)
    normal = NormalDist().inv_cdf(min(max(uniform, 1e-15), 1 - 1e-15))
    return max(0, round(math.exp(config.latency_mu + config.latency_sigma * normal)))


def _request_hash(request: AuthorizationRequest) -> str:
    canonical = json.dumps(
        request.model_dump(mode="json"),
        sort_keys=True,
        separators=(",", ":"),
        ensure_ascii=False,
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _stored_authorization(key: str, request_hash: str) -> StoredAuthorization | None:
    existing = records.get(key)
    if existing is not None and existing.request_hash != request_hash:
        raise HTTPException(status_code=422, detail="Idempotency-Key reused with a different request body")
    return existing


@app.post("/v1/authorizations", response_model=AuthorizationResponse)
async def authorize(
    request: AuthorizationRequest,
    response: Response,
    idempotency_key: str | None = Header(default=None, alias="Idempotency-Key"),
    sim_scenario: Outcome | None = Header(default=None, alias="X-Sim-Scenario"),
):
    global authorisations_held, requests_received
    if not idempotency_key:
        raise HTTPException(status_code=400, detail="Idempotency-Key header is required")
    if sim_scenario is not None and not test_mode:
        raise HTTPException(status_code=403, detail="X-Sim-Scenario is available only in simulator test mode")

    requests_received += 1
    request_hash = _request_hash(request)

    # There is deliberately no await between checking and storing the key. A single
    # event loop therefore serializes this critical section for concurrent requests.
    existing = _stored_authorization(idempotency_key, request_hash)
    if existing is not None:
        return existing.response

    scenario = sim_scenario or _scenario_for(idempotency_key)
    outcome_counts[scenario] += 1
    delay_ms = config.timeout_delay_ms if scenario.startswith("timeout_") else _latency_ms(idempotency_key)

    if scenario == "timeout_before_processing":
        await asyncio.sleep(delay_ms / 1000)
        return Response(status_code=504)

    if scenario == "5xx_before_processing":
        await asyncio.sleep(delay_ms / 1000)
        return Response(status_code=503)

    decline_code = None
    status: Literal["approved", "declined"] = "approved"
    if scenario == "decline":
        decline_uniform = _uniform(config.seed, f"{idempotency_key}:decline")
        decline_code = DECLINE_CODES[min(int(decline_uniform * len(DECLINE_CODES)), len(DECLINE_CODES) - 1)]
        status = "declined"
    else:
        authorisations_held += 1

    result = AuthorizationResponse(
        id=str(uuid.uuid5(ID_NAMESPACE, idempotency_key)),
        status=status,
        decline_code=decline_code,
    )
    records[idempotency_key] = StoredAuthorization(
        request_hash=request_hash,
        outcome=scenario,
        response=result,
    )

    if scenario.startswith("timeout_"):
        await asyncio.sleep(delay_ms / 1000)
        return Response(status_code=504)
    if scenario == "5xx_after_success":
        await asyncio.sleep(delay_ms / 1000)
        return Response(status_code=502)

    await asyncio.sleep(delay_ms / 1000)
    return result


@app.get("/v1/authorizations/by-key/{key}", response_model=AuthorizationResponse)
async def get_authorization_by_key(key: str):
    status_uniform = _uniform(config.seed, f"{key}:status")
    if status_uniform < config.status_enquiry_failure_rate:
        raise HTTPException(status_code=503, detail="Status enquiry temporarily unavailable")
    record = records.get(key)
    if record is None:
        raise HTTPException(status_code=404, detail="Authorization not found")
    return record.response


@app.get("/sim/stats")
async def stats():
    return {
        "authorisations_held": authorisations_held,
        "requests_received": requests_received,
        "per_outcome": dict(outcome_counts),
    }


@app.get("/sim/config", response_model=SimulatorConfig)
async def get_config():
    return config


@app.post("/sim/config", response_model=SimulatorConfig)
async def set_config(value: SimulatorConfig):
    global config
    config = value
    return config


@app.post("/sim/reset")
async def reset():
    global config, authorisations_held, requests_received
    records.clear()
    authorisations_held = 0
    requests_received = 0
    for outcome in outcome_counts:
        outcome_counts[outcome] = 0
    config = SimulatorConfig()
    return {"status": "reset"}


@app.get("/health")
async def health():
    return {"status": "UP"}
