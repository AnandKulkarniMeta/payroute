import asyncio
import hashlib
import json
import math
import os
from statistics import NormalDist
import uuid
from typing import Literal

from fastapi import FastAPI, Header, HTTPException, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field, model_validator

Outcome = Literal[
    "approve",
    "decline",
    "timeout_before_processing",
    "timeout_after_success",
    "5xx_before_processing",
    "5xx_after_success",
]
CaptureOutcome = Literal[
    "capture_success",
    "capture_declined",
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
CAPTURE_OUTCOMES: tuple[CaptureOutcome, ...] = (
    "capture_success",
    "capture_declined",
    "timeout_before_processing",
    "timeout_after_success",
    "5xx_before_processing",
    "5xx_after_success",
)
DECLINE_CODES = ("insufficient_funds", "do_not_honour", "card_expired")
CAPTURE_DECLINE_CODES = ("authorization_expired", "capture_not_allowed")
ID_NAMESPACE = uuid.UUID("11111111-2222-3333-4444-555555555555")


class CaptureOutcomeProbabilities(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)

    capture_success: float = Field(default=1.0, ge=0, le=1)
    capture_declined: float = Field(default=0.0, ge=0, le=1)
    timeout_before_processing: float = Field(default=0.0, ge=0, le=1)
    timeout_after_success: float = Field(default=0.0, ge=0, le=1)
    five_xx_before_processing: float = Field(
        default=0.0, ge=0, le=1, alias="5xx_before_processing"
    )
    five_xx_after_success: float = Field(
        default=0.0, ge=0, le=1, alias="5xx_after_success"
    )

    @model_validator(mode="after")
    def probabilities_sum_to_one(self):
        if not math.isclose(sum(self.probabilities), 1.0, rel_tol=0.0, abs_tol=1e-9):
            raise ValueError("capture outcome probabilities must sum to 1.0")
        return self

    @property
    def probabilities(self) -> tuple[float, ...]:
        return (
            self.capture_success,
            self.capture_declined,
            self.timeout_before_processing,
            self.timeout_after_success,
            self.five_xx_before_processing,
            self.five_xx_after_success,
        )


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
    capture_outcomes: CaptureOutcomeProbabilities = Field(default_factory=CaptureOutcomeProbabilities)
    forced_capture_scenario: CaptureOutcome | None = None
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
    amount_minor: int
    outcome: Outcome
    response: AuthorizationResponse


class CaptureRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    amount_minor: int = Field(gt=0)


class CaptureResponse(BaseModel):
    id: str
    authorization_id: str
    status: Literal["captured", "declined"]
    decline_code: str | None


class StoredCaptureRequest(BaseModel):
    request_hash: str
    response_status: int
    response_body: dict[str, str | None] | None


app = FastAPI(title="PayRoute PSP Simulator", version="1.0.0")
config = SimulatorConfig()
records: dict[str, StoredAuthorization] = {}
capture_requests: dict[str, StoredCaptureRequest] = {}
capture_status_records: dict[str, CaptureResponse] = {}
capture_key_by_authorization: dict[str, str] = {}
authorisations_held = 0
requests_received = 0
captures_held = 0
duplicate_capture_attempts = 0
capture_requests_received = 0
outcome_counts = {outcome: 0 for outcome in OUTCOMES}
capture_outcome_counts = {outcome: 0 for outcome in CAPTURE_OUTCOMES}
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


def _capture_scenario_for(key: str) -> CaptureOutcome:
    if config.forced_capture_scenario is not None:
        return config.forced_capture_scenario
    choice = _uniform(config.seed, f"{key}:capture")
    cumulative = 0.0
    for outcome, probability in zip(
        CAPTURE_OUTCOMES,
        config.capture_outcomes.probabilities,
        strict=True,
    ):
        cumulative += probability
        if choice < cumulative:
            return outcome
    return CAPTURE_OUTCOMES[-1]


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


def _capture_request_hash(request: CaptureRequest) -> str:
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


def _stored_capture_request(key: str, request_hash: str) -> StoredCaptureRequest | None:
    existing = capture_requests.get(key)
    if existing is not None and existing.request_hash != request_hash:
        raise HTTPException(status_code=422, detail="Idempotency-Key reused with a different request body")
    return existing


def _find_authorization(authorization_id: str) -> StoredAuthorization | None:
    return next(
        (record for record in records.values() if record.response.id == authorization_id),
        None,
    )


def _capture_error(status_code: int, code: str, detail: str | None = None) -> JSONResponse:
    body = {"code": code} if detail is None else {"code": code, "detail": detail}
    return JSONResponse(status_code=status_code, content=body)


def _capture_response(
    authorization_id: str,
    idempotency_key: str,
    status: Literal["captured", "declined"],
    decline_code: str | None = None,
) -> CaptureResponse:
    return CaptureResponse(
        id=str(uuid.uuid5(ID_NAMESPACE, f"capture:{idempotency_key}")),
        authorization_id=authorization_id,
        status=status,
        decline_code=decline_code,
    )


def _json_response(response: StoredCaptureRequest) -> Response:
    if response.response_body is None:
        return Response(status_code=response.response_status)
    return JSONResponse(status_code=response.response_status, content=response.response_body)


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
        amount_minor=request.amount_minor,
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


@app.post("/v1/authorizations/{authorization_id}/capture", response_model=CaptureResponse)
async def capture(
    authorization_id: str,
    request: CaptureRequest,
    idempotency_key: str | None = Header(default=None, alias="Idempotency-Key"),
):
    global captures_held, duplicate_capture_attempts, capture_requests_received
    if not idempotency_key:
        raise HTTPException(status_code=400, detail="Idempotency-Key header is required")

    capture_requests_received += 1
    request_hash = _capture_request_hash(request)
    existing = _stored_capture_request(idempotency_key, request_hash)
    if existing is not None:
        return _json_response(existing)

    authorization = _find_authorization(authorization_id)
    if authorization is None:
        raise HTTPException(status_code=404, detail="Authorization not found")
    if authorization.response.status != "approved":
        return _capture_error(409, "not_capturable")
    if request.amount_minor != authorization.amount_minor:
        raise HTTPException(status_code=422, detail="amount_minor must equal the authorized amount")

    if authorization_id in capture_key_by_authorization:
        duplicate_capture_attempts += 1
        result = StoredCaptureRequest(
            request_hash=request_hash,
            response_status=409,
            response_body={"code": "already_captured"},
        )
        capture_requests[idempotency_key] = result
        return _json_response(result)

    scenario = _capture_scenario_for(idempotency_key)
    capture_outcome_counts[scenario] += 1
    delay_ms = (
        config.timeout_delay_ms
        if scenario.startswith("timeout_")
        else _latency_ms(f"{idempotency_key}:capture")
    )

    if scenario in ("timeout_before_processing", "5xx_before_processing"):
        status_code = 504 if scenario == "timeout_before_processing" else 503
        capture_requests[idempotency_key] = StoredCaptureRequest(
            request_hash=request_hash,
            response_status=status_code,
            response_body=None,
        )
        await asyncio.sleep(delay_ms / 1000)
        return Response(status_code=status_code)

    if scenario == "capture_declined":
        decline_uniform = _uniform(config.seed, f"{idempotency_key}:capture:decline")
        decline_code = CAPTURE_DECLINE_CODES[
            min(int(decline_uniform * len(CAPTURE_DECLINE_CODES)), len(CAPTURE_DECLINE_CODES) - 1)
        ]
        result = _capture_response(authorization_id, idempotency_key, "declined", decline_code)
    else:
        result = _capture_response(authorization_id, idempotency_key, "captured")
        captures_held += 1
        capture_key_by_authorization[authorization_id] = idempotency_key

    capture_status_records[idempotency_key] = result
    stored_result = StoredCaptureRequest(
        request_hash=request_hash,
        response_status=200,
        response_body=result.model_dump(mode="json"),
    )
    capture_requests[idempotency_key] = stored_result

    if scenario in ("timeout_after_success", "5xx_after_success"):
        await asyncio.sleep(delay_ms / 1000)
        return Response(status_code=504 if scenario == "timeout_after_success" else 502)

    await asyncio.sleep(delay_ms / 1000)
    return _json_response(stored_result)


@app.get("/v1/authorizations/by-key/{key}", response_model=AuthorizationResponse)
async def get_authorization_by_key(key: str):
    status_uniform = _uniform(config.seed, f"{key}:status")
    if status_uniform < config.status_enquiry_failure_rate:
        raise HTTPException(status_code=503, detail="Status enquiry temporarily unavailable")
    record = records.get(key)
    if record is None:
        raise HTTPException(status_code=404, detail="Authorization not found")
    return record.response


@app.get("/v1/captures/by-key/{key}", response_model=CaptureResponse)
async def get_capture_by_key(key: str):
    status_uniform = _uniform(config.seed, f"{key}:capture:status")
    if status_uniform < config.status_enquiry_failure_rate:
        raise HTTPException(status_code=503, detail="Status enquiry temporarily unavailable")
    record = capture_status_records.get(key)
    if record is None:
        raise HTTPException(status_code=404, detail="Capture not found")
    return record


@app.get("/sim/stats")
async def stats():
    return {
        "authorisations_held": authorisations_held,
        "requests_received": requests_received,
        "per_outcome": dict(outcome_counts),
        "captures_held": captures_held,
        "duplicate_capture_attempts": duplicate_capture_attempts,
        "capture_requests_received": capture_requests_received,
        "capture_per_outcome": dict(capture_outcome_counts),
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
    global captures_held, duplicate_capture_attempts, capture_requests_received
    records.clear()
    capture_requests.clear()
    capture_status_records.clear()
    capture_key_by_authorization.clear()
    authorisations_held = 0
    requests_received = 0
    captures_held = 0
    duplicate_capture_attempts = 0
    capture_requests_received = 0
    for outcome in outcome_counts:
        outcome_counts[outcome] = 0
    for outcome in capture_outcome_counts:
        capture_outcome_counts[outcome] = 0
    config = SimulatorConfig()
    return {"status": "reset"}


@app.get("/health")
async def health():
    return {"status": "UP"}
