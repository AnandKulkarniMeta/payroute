package com.payroute;

import com.payroute.api.security.JwtService;
import com.payroute.api.security.Role;
import com.payroute.common.RequestHasher;
import com.payroute.intent.MerchantStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class AbstractPostgresIntegrationTest {

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payroute_test")
            .withUsername("payroute")
            .withPassword("payroute");

    static {
        POSTGRES.start();
    }

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected JwtService jwtService;

    protected UUID seedMerchant(String name, String rawApiKey, MerchantStatus status) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchant (id, name, api_key_hash, status) VALUES (?, ?, ?, ?)",
                merchantId,
                name,
                RequestHasher.sha256Hex(rawApiKey),
                status.name()
        );
        return merchantId;
    }

    protected String jwtFor(String subject, Role role, UUID merchantId) {
        return jwtService.issueToken(subject, role, merchantId, Instant.now().plus(1, ChronoUnit.HOURS));
    }
}
