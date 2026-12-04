-- =============================================================================
-- DEVELOPMENT / LOCAL SEED DATA ONLY (NEVER LOADED IN test OR prod PROFILES)
-- =============================================================================
-- WARNING: The API key below is INSECURE and strictly for local development and
-- manual smoke testing. Do NOT reuse this key or hash in any real environment.
--
-- Dev Merchant ID : 11111111-1111-1111-1111-111111111111
-- Dev Raw API Key : pr_dev_insecure_merchant_key_do_not_use_in_prod
-- SHA-256 Hash    : 053dd3108664f482bf06d8e635e1c3b2871b430641593b831fc922f8551fbe43
-- =============================================================================

INSERT INTO merchant (id, name, api_key_hash, status)
VALUES (
    '11111111-1111-1111-1111-111111111111',
    'Dev Demo Merchant (INSECURE)',
    '053dd3108664f482bf06d8e635e1c3b2871b430641593b831fc922f8551fbe43',
    'ACTIVE'
)
ON CONFLICT (id) DO NOTHING;

INSERT INTO routing_rule (id, priority, match, psp_order, active)
VALUES (
    '22222222-2222-2222-2222-222222222222',
    100,
    '{}'::jsonb,
    ARRAY['simpsp'],
    TRUE
)
ON CONFLICT (id) DO NOTHING;
