import asyncio
import hashlib
import hmac
import json
import os

import httpx
import pytest
from fastapi.testclient import TestClient

os.environ["SIM_TEST_MODE"] = "true"
import app as simulator

client = TestClient(simulator.app)
WEBHOOK_SECRET = "test-webhook-secret-that-is-at-least-32-bytes"


def set_config(**values):
    current = simulator.SimulatorConfig().model_dump()
    current.update(values)
    response = client.post("/sim/config", json=current)
    assert response.status_code == 200, response.text


def set_webhooks(**values):
    current = client.get("/sim/config").json()
    current["webhooks"].update(
        {
            "enabled": True,
            "secret": WEBHOOK_SECRET,
            "delivery_mode": "hold",
            **values,
        }
    )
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


def test_webhook_defaults_read_secret_and_target_from_environment(monkeypatch):
    secret = "environment-webhook-secret-with-at-least-32-characters"
    target_url = "http://app:8080/v1/webhooks/simpsp"
    monkeypatch.setenv("SIM_WEBHOOK_SECRET", secret)
    monkeypatch.setenv("SIM_WEBHOOK_TARGET_URL", target_url)

    webhook_config = simulator.WebhookConfig()

    assert webhook_config.secret == secret
    assert webhook_config.target_url == target_url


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
    missing = client.get("/v1/authorizations/by-key/missing")
    assert missing.status_code == 404
    assert missing.json() == {"code": "not_found"}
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
        "webhook_events_created": 0,
        "deliveries_attempted": 0,
        "deliveries_acked": 0,
        "deliveries_failed": 0,
        "deliveries_dropped": 0,
    }


def test_reset_uses_configured_simulator_seed(monkeypatch):
    monkeypatch.setenv("SIM_SEED", "8675309")
    assert simulator._default_config().seed == 8675309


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
    missing = client.get("/v1/captures/by-key/missing")
    assert missing.status_code == 404
    assert missing.json() == {"code": "not_found"}

    updated = client.get("/sim/config").json()
    updated["status_enquiry_failure_rate"] = 1.0
    assert client.post("/sim/config", json=updated).status_code == 200
    assert client.get("/v1/captures/by-key/known-capture").status_code == 503


def test_capture_before_processing_can_be_resubmitted_with_same_key():
    authorization = create_authorization()
    set_config(forced_capture_scenario="timeout_before_processing", fixed_latency_ms=0)

    first = send_capture(authorization.json()["id"], key="retry-same-capture")

    assert first.status_code == 504
    assert client.get("/v1/captures/by-key/retry-same-capture").json() == {"code": "not_found"}
    set_config(forced_capture_scenario="capture_success", fixed_latency_ms=0)
    retry = send_capture(authorization.json()["id"], key="retry-same-capture")
    assert retry.status_code == 200
    assert retry.json()["status"] == "captured"
    assert client.get("/sim/stats").json()["captures_held"] == 1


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
        "webhook_events_created": 0,
        "deliveries_attempted": 0,
        "deliveries_acked": 0,
        "deliveries_failed": 0,
        "deliveries_dropped": 0,
    }
    assert client.get("/v1/captures/by-key/reset-capture").status_code == 404


@pytest.mark.parametrize(
    ("scenario", "expected_status", "expected_final_type"),
    [
        ("approve", 200, "authorization.approved"),
        ("decline", 200, "authorization.declined"),
        ("timeout_after_success", 504, "authorization.approved"),
        ("5xx_after_success", 502, "authorization.approved"),
        ("timeout_before_processing", 504, None),
        ("5xx_before_processing", 503, None),
    ],
)
def test_authorization_webhook_events_follow_outcome(
    scenario, expected_status, expected_final_type
):
    set_config(forced_scenario=scenario, timeout_delay_ms=0, fixed_latency_ms=0)
    set_webhooks(pending_events_enabled=True)

    response = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": f"webhook-{scenario}"},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )

    assert response.status_code == expected_status
    events = client.get("/sim/webhooks/events").json()
    expected_types = (
        ["authorization.pending", expected_final_type]
        if expected_final_type is not None
        else []
    )
    assert [event["type"] for event in events] == expected_types
    if events:
        final_event = events[-1]
        expected_id = "evt_" + hashlib.sha256(
            f"1:webhook-{scenario}:{expected_final_type}".encode("utf-8")
        ).hexdigest()[:24]
        assert final_event["event_id"] == expected_id
        assert final_event["data"]["reference"] == "intent"
        assert final_event["data"]["amount_minor"] == 100
        assert final_event["data"]["currency"] == "INR"
        assert final_event["status"] == "held"
    assert client.get("/sim/stats").json()["webhook_events_created"] == len(expected_types)


def test_authorization_replay_does_not_create_additional_webhook_events():
    set_config(forced_scenario="approve", fixed_latency_ms=0)
    set_webhooks()
    headers = {"Idempotency-Key": "webhook-replay"}
    body = {"reference": "intent", "amount_minor": 100, "currency": "INR"}

    first = client.post("/v1/authorizations", headers=headers, json=body)
    replay = client.post("/v1/authorizations", headers=headers, json=body)

    assert first.status_code == replay.status_code == 200
    assert first.json() == replay.json()
    assert [event["type"] for event in client.get("/sim/webhooks/events").json()] == [
        "authorization.approved"
    ]
    assert client.get("/sim/stats").json()["webhook_events_created"] == 1


@pytest.mark.parametrize(
    ("scenario", "expected_status", "expected_final_type"),
    [
        ("capture_success", 200, "capture.captured"),
        ("capture_declined", 200, "capture.declined"),
        ("timeout_after_success", 504, "capture.captured"),
        ("5xx_after_success", 502, "capture.captured"),
        ("timeout_before_processing", 504, None),
        ("5xx_before_processing", 503, None),
    ],
)
def test_capture_webhook_events_follow_outcome_and_replay(
    scenario, expected_status, expected_final_type
):
    authorization = create_authorization()
    set_config(forced_capture_scenario=scenario, timeout_delay_ms=0, fixed_latency_ms=0)
    set_webhooks(pending_events_enabled=True)

    response = send_capture(authorization.json()["id"], key=f"webhook-{scenario}")
    replay = send_capture(authorization.json()["id"], key=f"webhook-{scenario}")

    assert response.status_code == expected_status
    expected_replay_status = (
        200 if expected_final_type == "capture.captured" else expected_status
    )
    assert replay.status_code == expected_replay_status
    events = client.get("/sim/webhooks/events").json()
    expected_types = (
        ["capture.pending", expected_final_type]
        if expected_final_type is not None
        else []
    )
    assert [event["type"] for event in events] == expected_types
    if events:
        result_data = events[-1]["data"]
        assert result_data["authorization_id"] == authorization.json()["id"]
        assert result_data["reference"] == "intent"
        assert result_data["amount_minor"] == 100
        assert result_data["currency"] == "INR"
        if expected_final_type == "capture.captured":
            assert result_data["capture_id"] is not None
        else:
            assert result_data["capture_id"] is None
    assert client.get("/sim/stats").json()["webhook_events_created"] == len(expected_types)


def test_webhook_delivery_signs_exact_utf8_body_bytes():
    set_config(forced_scenario="approve", fixed_latency_ms=0)
    set_webhooks()
    response = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": "signed-event"},
        json={"reference": "intent-\u00f1", "amount_minor": 100, "currency": "INR"},
    )
    assert response.status_code == 200

    event = client.get("/sim/webhooks/events").json()[0]
    delivery_response = client.get(
        f"/sim/webhooks/events/{event['event_id']}/delivery",
        params={"timestamp": 123},
    )
    assert delivery_response.status_code == 200
    delivery = delivery_response.json()
    assert delivery["headers"]["Content-Type"] == "application/json"
    raw_body = delivery["body"].encode("utf-8")
    assert b"intent-\xc3\xb1" in raw_body

    timestamp_text, signature_text = delivery["headers"]["X-Sim-Signature"].split(",")
    timestamp = timestamp_text.removeprefix("t=")
    signature = signature_text.removeprefix("v1=")
    expected = hmac.new(
        WEBHOOK_SECRET.encode("utf-8"),
        timestamp.encode("ascii") + b"." + raw_body,
        hashlib.sha256,
    ).hexdigest()
    assert hmac.compare_digest(signature, expected)

    whitespace_changed_body = raw_body.replace(b'"amount_minor":100', b'"amount_minor": 100')
    changed_signature = hmac.new(
        WEBHOOK_SECRET.encode("utf-8"),
        timestamp.encode("ascii") + b"." + whitespace_changed_body,
        hashlib.sha256,
    ).hexdigest()
    assert not hmac.compare_digest(signature, changed_signature)


def test_timestamp_override_and_emit_are_test_mode_only(monkeypatch):
    set_config(forced_scenario="approve", fixed_latency_ms=0)
    set_webhooks()
    authorization = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": "test-mode-only"},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )
    event = client.get("/sim/webhooks/events").json()[0]
    monkeypatch.setattr(simulator, "test_mode", False)

    override = client.get(
        f"/sim/webhooks/events/{event['event_id']}/delivery",
        params={"timestamp": 1},
    )
    emit = client.post(
        "/sim/webhooks/emit",
        json={
            "type": "authorization.approved",
            "idempotency_key": "crafted",
            "reference": "intent",
            "authorization_id": authorization.json()["id"],
            "amount_minor": 100,
            "currency": "INR",
        },
    )

    assert override.status_code == 403
    assert emit.status_code == 403
    assert len(client.get("/sim/webhooks/events").json()) == 1


def test_emit_creates_a_signed_hold_event_with_optional_event_id():
    set_webhooks(enabled=False)
    response = client.post(
        "/sim/webhooks/emit",
        json={
            "type": "capture.captured",
            "idempotency_key": "crafted-capture",
            "reference": "intent",
            "authorization_id": "auth-123",
            "capture_id": "capture-456",
            "amount_minor": 100,
            "currency": "INR",
            "decline_code": None,
            "event_id": "evt_test_override",
        },
    )

    assert response.status_code == 200
    delivery = response.json()
    assert delivery["headers"]["X-Sim-Signature"].startswith("t=")
    assert delivery["body"].startswith('{"event_id":"evt_test_override"')
    event = client.get("/sim/webhooks/events").json()[0]
    assert event["event_id"] == "evt_test_override"
    assert event["status"] == "held"


def test_dropped_event_is_visible_but_cannot_be_fetched_for_delivery():
    set_config(forced_scenario="approve", fixed_latency_ms=0)
    set_webhooks(drop_probability=1.0, delivery_mode="push", target_url="http://127.0.0.1:1/")
    response = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": "dropped-event"},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )
    assert response.status_code == 200
    event = client.get("/sim/webhooks/events").json()[0]

    delivery = client.get(f"/sim/webhooks/events/{event['event_id']}/delivery")

    assert event["status"] == "dropped"
    assert delivery.status_code == 409


@pytest.mark.parametrize(
    "webhook_settings",
    [
        {"enabled": True, "secret": "too-short"},
        {"enabled": True, "secret": None},
        {"enabled": True, "secret": WEBHOOK_SECRET, "delivery_mode": "push"},
        {"enabled": True, "secret": WEBHOOK_SECRET, "delivery_mode": "invalid"},
        {"enabled": True, "secret": WEBHOOK_SECRET, "duplicate_probability": 1.1},
        {"enabled": True, "secret": WEBHOOK_SECRET, "drop_probability": -0.1},
        {"enabled": True, "secret": WEBHOOK_SECRET, "pending_delay_ms": -1},
        {"enabled": True, "secret": WEBHOOK_SECRET, "max_delivery_attempts": 0},
        {"enabled": True, "secret": WEBHOOK_SECRET, "target_url": "not-a-url"},
    ],
)
def test_webhook_configuration_validation(webhook_settings):
    values = simulator.SimulatorConfig().model_dump(mode="json")
    values["webhooks"] = webhook_settings
    response = client.post("/sim/config", json=values)
    assert response.status_code == 422


def test_webhook_randomized_choices_repeat_for_same_seed_and_event_id():
    values = simulator.SimulatorConfig().model_dump(mode="json")
    values["seed"] = 812
    values["webhooks"].update(
        {
            "enabled": True,
            "secret": WEBHOOK_SECRET,
            "jitter_ms": 50,
            "duplicate_probability": 0.5,
            "drop_probability": 0.5,
        }
    )
    assert client.post("/sim/config", json=values).status_code == 200
    event = {"event_id": "evt_deterministic", "type": "authorization.pending"}
    first = (
        simulator._event_delay_ms(event),
        simulator._event_should_duplicate(event["event_id"]),
        simulator._event_should_drop(event["event_id"]),
    )

    client.post("/sim/reset")
    assert client.post("/sim/config", json=values).status_code == 200
    second = (
        simulator._event_delay_ms(event),
        simulator._event_should_duplicate(event["event_id"]),
        simulator._event_should_drop(event["event_id"]),
    )

    assert second == first


def test_reset_clears_webhook_events_stats_and_configuration():
    set_config(forced_scenario="approve", fixed_latency_ms=0)
    set_webhooks(pending_events_enabled=True)
    response = client.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": "reset-webhooks"},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )
    assert response.status_code == 200
    assert len(client.get("/sim/webhooks/events").json()) == 2
    assert client.get("/sim/stats").json()["webhook_events_created"] == 2

    assert client.post("/sim/reset").status_code == 200

    assert client.get("/sim/webhooks/events").json() == []
    stats = client.get("/sim/stats").json()
    assert stats["webhook_events_created"] == 0
    assert stats["deliveries_attempted"] == 0
    assert stats["deliveries_acked"] == 0
    assert stats["deliveries_failed"] == 0
    assert stats["deliveries_dropped"] == 0
    assert client.get("/sim/config").json()["webhooks"]["enabled"] is False


async def _start_local_receiver(response_codes):
    received = []
    request_received = asyncio.Event()

    async def handle_request(reader, writer):
        raw_headers = await reader.readuntil(b"\r\n\r\n")
        content_length = next(
            int(line.split(b":", 1)[1].strip())
            for line in raw_headers.split(b"\r\n")
            if line.lower().startswith(b"content-length:")
        )
        body = await reader.readexactly(content_length)
        received.append((raw_headers, body))
        request_received.set()

        status_code = response_codes.pop(0) if response_codes else 204
        reason = "No Content" if status_code == 204 else "Internal Server Error"
        writer.write(
            f"HTTP/1.1 {status_code} {reason}\r\n"
            "Content-Length: 0\r\n"
            "Connection: close\r\n\r\n".encode("ascii")
        )
        await writer.drain()
        writer.close()
        await writer.wait_closed()

    server = await asyncio.start_server(handle_request, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    return server, f"http://127.0.0.1:{port}/webhook", received, request_received


async def _wait_for_receiver_count(received, request_received, count):
    while len(received) < count:
        request_received.clear()
        if len(received) >= count:
            break
        await asyncio.wait_for(request_received.wait(), timeout=3)


async def _wait_for_stat(session, name, expected):
    for _ in range(300):
        stats = (await session.get("/sim/stats")).json()
        if stats[name] == expected:
            return stats
        await asyncio.sleep(0.01)
    pytest.fail(f"Timed out waiting for simulator stat {name}={expected}")


def _assert_push_signature(raw_headers, body):
    signature_header = next(
        line.split(b":", 1)[1].strip().decode("ascii")
        for line in raw_headers.split(b"\r\n")
        if line.lower().startswith(b"x-sim-signature:")
    )
    timestamp_part, signature_part = signature_header.split(",")
    timestamp = timestamp_part.removeprefix("t=")
    signature = signature_part.removeprefix("v1=")
    expected = hmac.new(
        WEBHOOK_SECRET.encode("utf-8"),
        timestamp.encode("ascii") + b"." + body,
        hashlib.sha256,
    ).hexdigest()
    assert hmac.compare_digest(signature, expected)


async def _configure_push(session, target_url, **webhook_settings):
    current = (await session.get("/sim/config")).json()
    current["forced_scenario"] = "approve"
    current["fixed_latency_ms"] = 0
    current["timeout_delay_ms"] = 0
    current["webhooks"].update(
        {
            "enabled": True,
            "secret": WEBHOOK_SECRET,
            "delivery_mode": "push",
            "target_url": target_url,
            **webhook_settings,
        }
    )
    response = await session.post("/sim/config", json=current)
    assert response.status_code == 200, response.text


async def _send_push_authorization(session, key):
    return await session.post(
        "/v1/authorizations",
        headers={"Idempotency-Key": key},
        json={"reference": "intent", "amount_minor": 100, "currency": "INR"},
    )


def test_push_delivers_to_local_receiver_and_retries_non_2xx():
    async def run():
        server, target_url, received, request_received = await _start_local_receiver([500, 204])
        try:
            transport = httpx.ASGITransport(app=simulator.app)
            async with httpx.AsyncClient(transport=transport, base_url="http://simulator") as session:
                await _configure_push(session, target_url, retry_backoff_ms=0)
                response = await _send_push_authorization(session, "push-retry")
                assert response.status_code == 200
                await _wait_for_receiver_count(received, request_received, 2)
                stats = await _wait_for_stat(session, "deliveries_acked", 1)
                assert stats["deliveries_attempted"] == 2
                assert stats["deliveries_failed"] == 0
                assert client.get("/sim/webhooks/events").json()[0]["status"] == "delivered"
                for headers, body in received:
                    assert b"X-Sim-Signature:" in headers
                    assert json.loads(body)["type"] == "authorization.approved"
                    _assert_push_signature(headers, body)
        finally:
            server.close()
            await server.wait_closed()

    asyncio.run(run())


def test_push_gives_up_after_max_delivery_attempts():
    async def run():
        server, target_url, received, request_received = await _start_local_receiver([500, 500])
        try:
            transport = httpx.ASGITransport(app=simulator.app)
            async with httpx.AsyncClient(transport=transport, base_url="http://simulator") as session:
                await _configure_push(
                    session,
                    target_url,
                    max_delivery_attempts=2,
                    retry_backoff_ms=0,
                )
                response = await _send_push_authorization(session, "push-fail")
                assert response.status_code == 200
                await _wait_for_receiver_count(received, request_received, 2)
                stats = await _wait_for_stat(session, "deliveries_failed", 1)
                assert stats["deliveries_attempted"] == 2
                assert stats["deliveries_acked"] == 0
                assert client.get("/sim/webhooks/events").json()[0]["status"] == "failed"
        finally:
            server.close()
            await server.wait_closed()

    asyncio.run(run())


def test_push_duplicate_and_drop_decisions_are_deterministic():
    async def run_duplicate():
        server, target_url, received, request_received = await _start_local_receiver([])
        try:
            transport = httpx.ASGITransport(app=simulator.app)
            async with httpx.AsyncClient(transport=transport, base_url="http://simulator") as session:
                await _configure_push(
                    session,
                    target_url,
                    duplicate_probability=1.0,
                    duplicate_delay_ms=0,
                )
                response = await _send_push_authorization(session, "push-duplicate")
                assert response.status_code == 200
                await _wait_for_receiver_count(received, request_received, 2)
                stats = await _wait_for_stat(session, "deliveries_acked", 2)
                assert stats["webhook_events_created"] == 1
                assert len(client.get("/sim/webhooks/events").json()) == 1
        finally:
            server.close()
            await server.wait_closed()

    async def run_drop():
        server, target_url, received, _ = await _start_local_receiver([])
        try:
            transport = httpx.ASGITransport(app=simulator.app)
            async with httpx.AsyncClient(transport=transport, base_url="http://simulator") as session:
                await _configure_push(session, target_url, drop_probability=1.0)
                response = await _send_push_authorization(session, "push-drop")
                assert response.status_code == 200
                stats = (await session.get("/sim/stats")).json()
                assert stats["deliveries_dropped"] == 1
                assert stats["deliveries_attempted"] == 0
                assert client.get("/sim/webhooks/events").json()[0]["status"] == "dropped"
                await asyncio.sleep(0.05)
                assert received == []
        finally:
            server.close()
            await server.wait_closed()

    asyncio.run(run_duplicate())
    client.post("/sim/reset")
    asyncio.run(run_drop())


def test_late_pending_event_is_delivered_after_result_event():
    async def run():
        server, target_url, received, request_received = await _start_local_receiver([])
        try:
            transport = httpx.ASGITransport(app=simulator.app)
            async with httpx.AsyncClient(transport=transport, base_url="http://simulator") as session:
                await _configure_push(
                    session,
                    target_url,
                    pending_events_enabled=True,
                    pending_delay_ms=80,
                    result_delay_ms=0,
                )
                response = await _send_push_authorization(session, "late-pending")
                assert response.status_code == 200
                await _wait_for_receiver_count(received, request_received, 2)
                types = [json.loads(body)["type"] for _, body in received]
                assert types == ["authorization.approved", "authorization.pending"]
                stats = await _wait_for_stat(session, "deliveries_acked", 2)
                assert stats["webhook_events_created"] == 2
        finally:
            server.close()
            await server.wait_closed()

    asyncio.run(run())
