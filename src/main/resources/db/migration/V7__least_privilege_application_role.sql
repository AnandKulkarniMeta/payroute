DO $$
BEGIN
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO payroute_app', current_database());
END
$$;
GRANT USAGE ON SCHEMA public TO payroute_app;

GRANT SELECT ON merchant, routing_rule TO payroute_app;
GRANT SELECT, INSERT, UPDATE ON payment_intent, payment_attempt, idempotency_record TO payroute_app;
GRANT SELECT, INSERT ON state_transition, account, ledger_entry, posting TO payroute_app;
GRANT SELECT ON account_balance TO payroute_app;
