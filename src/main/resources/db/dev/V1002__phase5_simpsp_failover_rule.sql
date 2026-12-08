UPDATE routing_rule
SET active = FALSE
WHERE id = '33333333-3333-3333-3333-333333333333';

INSERT INTO routing_rule (id, priority, match, psp_order, active)
VALUES (
    '44444444-4444-4444-4444-444444444444',
    100,
    '{"currency":"INR","min_amount_minor":0,"max_amount_minor":null,"merchant_id":null,"payment_method":null,"bank_code":null}'::jsonb,
    ARRAY['simpsp', 'simpsp2'],
    TRUE
)
ON CONFLICT (id) DO NOTHING;
