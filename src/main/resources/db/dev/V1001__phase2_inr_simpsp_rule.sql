-- Replace the Phase 1 catch-all development route with the Phase 2 INR route.
UPDATE routing_rule
SET active = FALSE
WHERE id = '22222222-2222-2222-2222-222222222222';

INSERT INTO routing_rule (id, priority, match, psp_order, active)
VALUES (
    '33333333-3333-3333-3333-333333333333',
    100,
    '{"currency":"INR","min_amount_minor":0,"max_amount_minor":null,"merchant_id":null,"payment_method":null,"bank_code":null}'::jsonb,
    ARRAY['simpsp'],
    TRUE
)
ON CONFLICT (id) DO NOTHING;
