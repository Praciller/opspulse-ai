package com.opspulse.integration.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Runs the prod profile on a real Tomcat and sends the headers that reach a Render service: the
 * client's own X-Forwarded-For is kept and extended, while Cloudflare sets CF-Connecting-IP.
 */
@ActiveProfiles("prod")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "opspulse.security.bcrypt-strength=4",
            "opspulse.security.login-rate-limit.max-failures-per-account-and-ip=3",
            "opspulse.security.login-rate-limit.max-failures-per-account=20",
            "opspulse.security.login-rate-limit.max-failures-per-ip=6"
        })
class ForwardedClientIpIntegrationTest {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("opspulse_prod_ip_test")
            .withUsername("opspulse")
            .withPassword("opspulse");

    static {
        POSTGRES.start();
    }

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void prodProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("opspulse.security.jwt.secret", () -> "production-like-secret-with-at-least-32-characters");
    }

    @Test
    void forgedForwardedForDoesNotBypassTheAccountAndIpLimit() {
        List<Integer> statuses = new ArrayList<>();
        for (int attempt = 0; attempt < 5; attempt++) {
            statuses.add(login("one-account@example.test", "203.0.113." + attempt, "198.51.100.1", null));
        }

        assertThat(statuses).containsExactly(401, 401, 401, 429, 429);
    }

    @Test
    void forgedForwardedForDoesNotBypassThePerIpLimit() {
        List<Integer> statuses = new ArrayList<>();
        for (int attempt = 0; attempt < 8; attempt++) {
            statuses.add(login("spray" + attempt + "@example.test", "203.0.113." + attempt, "198.51.100.2", null));
        }

        assertThat(statuses).containsExactly(401, 401, 401, 401, 401, 401, 429, 429);
    }

    @Test
    void differentClientsBehindTheSameProxyHaveSeparateLimits() {
        for (int attempt = 0; attempt < 4; attempt++) {
            login("shared@example.test", "203.0.113.50", "198.51.100.3", null);
        }

        assertThat(login("shared@example.test", "203.0.113.50", "198.51.100.4", null)).isEqualTo(401);
    }

    @Test
    void withoutTheTrustedHeaderAForgedForwardedForIsIgnored() {
        List<Integer> statuses = new ArrayList<>();
        for (int attempt = 0; attempt < 4; attempt++) {
            statuses.add(login("no-edge@example.test", "203.0.113." + attempt, null, null));
        }

        assertThat(statuses).containsExactly(401, 401, 401, 429);
    }

    @Test
    void auditLogRecordsTheRealClientAddress() {
        String requestId = "forwarded-" + UUID.randomUUID();
        login("audited@example.test", "203.0.113.77", "198.51.100.5", requestId);

        assertThat(jdbcTemplate.queryForObject(
                        "select ip_address from audit_logs where request_id = ?", String.class, requestId))
                .isEqualTo("198.51.100.5");
    }

    private int login(String email, String forged, String client, String requestId) {
        var headers = new HttpHeaders();
        headers.set("X-Forwarded-For", client == null ? forged : forged + ", " + client + ", 172.71.0.1, 10.0.0.1");
        headers.set("X-Forwarded-Proto", "https");
        if (client != null) {
            headers.set("CF-Connecting-IP", client);
        }
        if (requestId != null) {
            headers.set("X-Request-Id", requestId);
        }
        var body = Map.of("email", email, "password", "Wrong!Password1");
        return http.postForEntity("/api/auth/login", new HttpEntity<>(body, headers), String.class)
                .getStatusCode()
                .value();
    }
}
