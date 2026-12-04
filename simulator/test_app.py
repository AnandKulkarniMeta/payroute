import asyncio
import os

import pytest
from fastapi.testclient import TestClient

os.environ["SIM_TEST_MODE"] = "true"
import app as simulator

client = TestClient(simulator.app)


def set_config(**values):
    current = simulator.SimulatorConfig().model_dump()
    current.update(values)
    response = client.post("/sim/config", json=current)
    assert response.status_code == 200, response.text


@pytest.fixture(autouse=True)
def reset_simulator():
    client.post("/sim/reset")
    yield
    client.post("/sim/reset")


def test_authorization_is_idempotent_and_rejects_changed_body():
    set_config(forced_scenario="approve", fixed_latency_ms=100)
    headers = {"Idempotency-Key": "order-1"}
    body = {"reference": "intent-1", "amount_minor": 1200, "currency": "INR"}
    first = client.post("/v1/authorizations", headers=headers, json=body)
    second = client.post("/v1/authorizations", headers=headers, json=body)
    mismatch = client.post(
        "/v1/authorizations",
        headers=headers,
        json={**body, "amount_minor": 1201},
    )
    assert first.status_code == second.status_code == 200
    assert first.json() == second.json()
    assert mismatch.status_code == 422
    assert client.get("/sim/stats").json()["authorisations_held"] == 1


def test_replay_after_lost_success_response_returns_stored_authorization():
    set_config(forced_scenario="timeout_after_success", timeout_delay_ms=0)
    headers = {"Idempotency-Key": "lost-response"}
    body = {"reference": "intent-1", "amount_minor": 1200, "currency": "INR"}
    first = client.post("/v1/authorizations", headers=headers, json=body)
    replay = client.post("/v1/authorizations", headers=headers, json=body)
    assert first.status_code == 504
    assert replay.status_code == 200
    assert replay.json()["status"] == "approved"
    assert client.get("/sim/stats").json()["authorisations_held"] == 1


def test_concurrent_same_key_creates_one_authorisation():
    set_config(forced_scenario="approve", fixed_latency_ms=20)
    body = {"reference": "intent-1", "amount_minor": 1200, "currency": "INR"}

    async def send_many():
        import httpx

        transport = httpx.ASGITransport(app=simulator.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as session:
            return await asyncio.gather(*[
                session.post("/v1/authorizations", headers={"Idempotency-Key": "same"}, json=body)
                for _ in range(25)
            ])

    responses = asyncio.run(send_many())
    assert all(response.status_code == 200 for response in responses)
    assert len({response.json()["id"] for response in responses}) == 1
    assert client.get("/sim/stats").json()["authorisations_held"] == 1


@pytest.mark.parametrize(
    ("scenario", "expected_status", "held"),
    [
        ("approve", 200, 1),
        ("decline", 200, 0),
        ("timeout_before_processing", 504, 0),
        ("timeout_after_success", 504, 1),
        ("5xx_before_processing", 503, 0),
        ("5xx_after_success", 502, 1),
    ],
)
def test_outcome_side_effects(scenario, expected_status, held):
    set_config(forced_scenario=scenario, timeout_delay_ms=0, fixed_latency_ms=0)
    response = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": scenario},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )
    assert response.status_code == expected_status
    assert client.get("/sim/stats").json()["authorisations_held"] == held


def test_probability_validation_for_config():
    values = simulator.SimulatorConfig().model_dump()
    values["approve_probability"] = 0.1
    assert client.post("/sim/config", json=values).status_code == 422


def test_test_header_only_allowed_in_test_mode(monkeypatch):
    monkeypatch.setattr(simulator, "test_mode", False)
    response = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": "scenario", "X-Sim-Scenario": "approve"},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )
    assert response.status_code == 403


def test_test_header_forces_scenario_in_test_mode():
    response = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": "scenario", "X-Sim-Scenario": "approve"},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )
    assert response.status_code == 200
    assert client.get("/sim/stats").json()["per_outcome"]["approve"] == 1


def test_status_enquiry_stats_and_reset():
    set_config(forced_scenario="approve", fixed_latency_ms=0)
    body = {"reference": "intent", "amount_minor": 100, "currency": "INR"}
    created = client.post("/v1/authorizations", headers={"Idempotency-Key": "known"}, json=body)
    assert client.get("/v1/authorizations/by-key/known").json() == created.json()
    assert client.get("/v1/authorizations/by-key/missing").status_code == 404
    assert client.get("/sim/stats").json()["per_outcome"]["approve"] == 1
    client.post("/sim/reset")
    assert client.get("/sim/stats").json() == {
        "authorisations_held": 0,
        "requests_received": 0,
        "per_outcome": {outcome: 0 for outcome in simulator.OUTCOMES},
    }


def test_status_enquiry_failure_is_deterministic_and_does_not_change_record():
    set_config(forced_scenario="approve", fixed_latency_ms=0, status_enquiry_failure_rate=1.0)
    body = {"reference": "intent", "amount_minor": 100, "currency": "INR"}
    created = client.post("/v1/authorizations", headers={"Idempotency-Key": "status-check"}, json=body)
    assert created.status_code == 200
    assert client.get("/v1/authorizations/by-key/status-check").status_code == 503

    updated = client.get("/sim/config").json()
    updated["status_enquiry_failure_rate"] = 0.0
    assert client.post("/sim/config", json=updated).status_code == 200
    assert client.get("/v1/authorizations/by-key/status-check").status_code == 200
    assert client.get("/sim/stats").json()["authorisations_held"] == 1


def test_seeded_outcome_repeats_across_resets():
    set_config(seed=1234, forced_scenario="approve")
    first_latency = simulator._latency_ms("stable")
    body = {"reference": "intent", "amount_minor": 100, "currency": "INR"}
    first = client.post("/v1/authorizations", headers={"Idempotency-Key": "stable"}, json=body)
    client.post("/sim/reset")
    set_config(seed=1234, forced_scenario="approve")
    second = client.post("/v1/authorizations", headers={"Idempotency-Key": "stable"}, json=body)
    assert (first.status_code, first.text) == (second.status_code, second.text)
    assert simulator._latency_ms("stable") == first_latency
