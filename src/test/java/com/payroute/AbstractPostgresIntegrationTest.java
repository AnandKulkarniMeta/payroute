package com.payroute;

import com.payroute.api.security.JwtService;
import com.payroute.api.security.Role;
import com.payroute.common.RequestHasher;
import com.payroute.intent.MerchantStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class AbstractPostgresIntegrationTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payroute_test")
            .withUsername("payroute")
            .withPassword("payroute")
            .withInitScript("create-payroute-app-role.sql");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void registerDatabaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    }

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    protected final JdbcTemplate ownerJdbcTemplate = new JdbcTemplate(
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
    );

    @Autowired
    protected JwtService jwtService;

    protected UUID seedMerchant(String name, String rawApiKey, MerchantStatus status) {
        UUID merchantId = UUID.randomUUID();
        ownerJdbcTemplate.update(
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
