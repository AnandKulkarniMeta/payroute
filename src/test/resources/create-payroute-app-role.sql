CREATE ROLE payroute_app LOGIN PASSWORD 'payroute_app_test_password';
GRANT CONNECT ON DATABASE payroute_test TO payroute_app;
GRANT USAGE ON SCHEMA public TO payroute_app;
