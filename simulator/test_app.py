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
        "captures_held": 0,
        "duplicate_capture_attempts": 0,
        "capture_requests_received": 0,
        "capture_per_outcome": {outcome: 0 for outcome in simulator.CAPTURE_OUTCOMES},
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


def create_authorization(key="auth-key", amount_minor=100, scenario="approve"):
    set_config(forced_scenario=scenario, fixed_latency_ms=0)
    return client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": key},
        json={"reference": "intent", "amount_minor": amount_minor, "currency": "INR"},
    )


def send_capture(authorization_id, key="capture-key", amount_minor=100):
    return client.post(
        f"/v1/authorizations/{authorization_id}/capture",
        headers={"Idempotency-Key": key},
        json={"amount_minor": amount_minor},
    )


@pytest.mark.parametrize(
    ("scenario", "expected_status", "held"),
    [
        ("capture_success", 200, 1),
        ("capture_declined", 200, 0),
        ("timeout_before_processing", 504, 0),
        ("timeout_after_success", 504, 1),
        ("5xx_before_processing", 503, 0),
        ("5xx_after_success", 502, 1),
    ],
)
def test_capture_outcome_side_effects(scenario, expected_status, held):
    authorization = create_authorization()
    set_config(forced_capture_scenario=scenario, timeout_delay_ms=0, fixed_latency_ms=0)
    response = send_capture(authorization.json()["id"], key=scenario)

    stats = client.get("/sim/stats").json()
    assert response.status_code == expected_status
    assert stats["captures_held"] == held
    assert stats["capture_per_outcome"][scenario] == 1


def test_capture_replays_stored_result_and_rejects_changed_body(monkeypatch):
    authorization = create_authorization()
    set_config(forced_capture_scenario="timeout_after_success", timeout_delay_ms=0)
    headers = {"Idempotency-Key": "capture-replay"}
    body = {"amount_minor": 100}

    first = client.post(
        f"/v1/authorizations/{authorization.json()['id']}/capture",
        headers=headers,
        json=body,
    )
    assert first.status_code == 504

    def unexpected_latency(_key):
        pytest.fail("idempotent capture replay must not calculate latency")

    monkeypatch.setattr(simulator, "_latency_ms", unexpected_latency)
    replay = client.post(
        f"/v1/authorizations/{authorization.json()['id']}/capture",
        headers=headers,
        json=body,
    )
    mismatch = client.post(
        f"/v1/authorizations/{authorization.json()['id']}/capture",
        headers=headers,
        json={"amount_minor": 101},
    )

    assert replay.status_code == 200
    assert replay.json()["status"] == "captured"
    assert mismatch.status_code == 422
    stats = client.get("/sim/stats").json()
    assert stats["captures_held"] == 1
    assert stats["capture_requests_received"] == 3
    assert stats["capture_per_outcome"]["timeout_after_success"] == 1


def test_capture_rejects_unknown_authorization_wrong_amount_and_declined_authorization():
    unknown = send_capture("missing-authorization")
    assert unknown.status_code == 404

    authorization = create_authorization()
    wrong_amount = send_capture(authorization.json()["id"], key="wrong-amount", amount_minor=101)
    assert wrong_amount.status_code == 422

    declined = create_authorization(key="declined-auth", scenario="decline")
    not_capturable = send_capture(declined.json()["id"], key="declined-capture")
    assert not_capturable.status_code == 409
    assert not_capturable.json()["code"] == "not_capturable"
    assert client.get("/sim/stats").json()["captures_held"] == 0


def test_second_capture_with_a_different_key_is_rejected_and_counted():
    authorization = create_authorization()
    first = send_capture(authorization.json()["id"], key="capture-one")
    second = send_capture(authorization.json()["id"], key="capture-two")

    assert first.status_code == 200
    assert second.status_code == 409
    assert second.json()["code"] == "already_captured"
    stats = client.get("/sim/stats").json()
    assert stats["captures_held"] == 1
    assert stats["duplicate_capture_attempts"] == 1


def test_concurrent_same_key_creates_one_capture():
    authorization = create_authorization()
    set_config(forced_capture_scenario="capture_success", fixed_latency_ms=20)
    body = {"amount_minor": 100}

    async def send_many():
        import httpx

        transport = httpx.ASGITransport(app=simulator.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as session:
            return await asyncio.gather(*[
                session.post(
                    f"/v1/authorizations/{authorization.json()['id']}/capture",
                    headers={"Idempotency-Key": "same-capture"},
                    json=body,
                )
                for _ in range(25)
            ])

    responses = asyncio.run(send_many())
    assert all(response.status_code == 200 for response in responses)
    assert len({response.json()["id"] for response in responses}) == 1
    stats = client.get("/sim/stats").json()
    assert stats["captures_held"] == 1
    assert stats["duplicate_capture_attempts"] == 0


def test_concurrent_different_keys_create_at_most_one_capture():
    authorization = create_authorization()
    set_config(forced_capture_scenario="capture_success", fixed_latency_ms=20)

    async def send_many():
        import httpx

        transport = httpx.ASGITransport(app=simulator.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as session:
            return await asyncio.gather(*[
                session.post(
                    f"/v1/authorizations/{authorization.json()['id']}/capture",
                    headers={"Idempotency-Key": f"capture-{index}"},
                    json={"amount_minor": 100},
                )
                for index in range(25)
            ])

    responses = asyncio.run(send_many())
    assert sum(response.status_code == 200 for response in responses) == 1
    assert sum(response.status_code == 409 for response in responses) == 24
    stats = client.get("/sim/stats").json()
    assert stats["captures_held"] == 1
    assert stats["duplicate_capture_attempts"] == 24


def test_capture_configuration_validation_and_auth_configuration_compatibility():
    values = simulator.SimulatorConfig().model_dump()
    assert values["capture_outcomes"] == {
        "capture_success": 1.0,
        "capture_declined": 0.0,
        "timeout_before_processing": 0.0,
        "timeout_after_success": 0.0,
        "five_xx_before_processing": 0.0,
        "five_xx_after_success": 0.0,
    }
    values["capture_outcomes"]["capture_success"] = 0.5
    assert client.post("/sim/config", json=values).status_code == 422

    values = simulator.SimulatorConfig().model_dump()
    values["approve_probability"] = 0.5
    values["decline_probability"] = 0.4
    assert client.post("/sim/config", json=values).status_code == 200
    assert client.get("/sim/config").json()["capture_outcomes"]["5xx_before_processing"] == 0.0


def test_capture_status_enquiry_and_status_failure():
    authorization = create_authorization()
    set_config(forced_capture_scenario="capture_success", fixed_latency_ms=0)
    capture_response = send_capture(authorization.json()["id"], key="known-capture")

    assert client.get("/v1/captures/by-key/known-capture").json() == capture_response.json()
    assert client.get("/v1/captures/by-key/missing").status_code == 404

    updated = client.get("/sim/config").json()
    updated["status_enquiry_failure_rate"] = 1.0
    assert client.post("/sim/config", json=updated).status_code == 200
    assert client.get("/v1/captures/by-key/known-capture").status_code == 503


def test_capture_outcome_is_deterministic_across_resets():
    capture_outcomes = {
        "capture_success": 0.5,
        "capture_declined": 0.5,
        "timeout_before_processing": 0.0,
        "timeout_after_success": 0.0,
        "five_xx_before_processing": 0.0,
        "five_xx_after_success": 0.0,
    }

    def run_capture():
        set_config(
            seed=1234,
            forced_scenario="approve",
            fixed_latency_ms=0,
            capture_outcomes=capture_outcomes,
        )
        authorization = client.post(
            "/v1/authorizations",
            headers={"Idempotency-Key": "stable-auth"},
            json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
        )
        response = send_capture(authorization.json()["id"], key="stable-capture")
        return response.status_code, response.json()

    first = run_capture()
    client.post("/sim/reset")
    second = run_capture()
    assert first == second


def test_sim_reset_clears_capture_records_stats_and_configuration():
    authorization = create_authorization()
    set_config(forced_capture_scenario="capture_success")
    send_capture(authorization.json()["id"], key="reset-capture")
    assert client.get("/sim/stats").json()["captures_held"] == 1

    client.post("/sim/reset")
    assert client.get("/sim/stats").json() == {
        "authorisations_held": 0,
        "requests_received": 0,
        "per_outcome": {outcome: 0 for outcome in simulator.OUTCOMES},
        "captures_held": 0,
        "duplicate_capture_attempts": 0,
        "capture_requests_received": 0,
        "capture_per_outcome": {outcome: 0 for outcome in simulator.CAPTURE_OUTCOMES},
    }
    assert client.get("/v1/captures/by-key/reset-capture").status_code == 404
