package com.opspulse.integration.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.opspulse.integration.support.Phase2ApiIntegrationTestSupport;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/** Uses its own context so throttled demo accounts cannot affect other test classes. */
@ActiveProfiles("test")
@SpringBootTest(properties = {
    "opspulse.security.login-rate-limit.window=15m",
    "opspulse.security.login-rate-limit.max-failures-per-account-and-ip=3",
    "opspulse.security.login-rate-limit.max-failures-per-account=6",
    "opspulse.security.login-rate-limit.max-failures-per-ip=8"
})
@AutoConfigureMockMvc
@DirtiesContext
class LoginRateLimitIntegrationTest extends Phase2ApiIntegrationTestSupport {

    private static final String PASSWORD = "OpsPulseDemo!2026";

    @Test
    void repeatedFailuresFromOneAddressReturn429EvenWithTheRightPassword() throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThat(attempt("admin@opspulse.demo", "Wrong!Password1", "198.51.100.1").getStatus()).isEqualTo(401);
        }

        var blocked = attempt("Admin@OpsPulse.demo", PASSWORD, "198.51.100.1");

        assertThat(blocked.getStatus()).isEqualTo(429);
        assertThat(objectMapper.readTree(blocked.getContentAsString()).get("code").asText())
                .isEqualTo("RATE_LIMITED");
        assertThat(Long.parseLong(blocked.getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1L, 900L);
    }

    @Test
    void ownerCanStillSignInFromAnotherAddress() throws Exception {
        for (int attempt = 0; attempt < 4; attempt++) {
            attempt("manager@opspulse.demo", "Wrong!Password1", "198.51.100.2");
        }

        assertThat(attempt("manager@opspulse.demo", PASSWORD, "198.51.100.3").getStatus()).isEqualTo(200);
    }

    @Test
    void responsesDoNotRevealWhetherTheAccountExists() throws Exception {
        String unknown = "nobody-" + UUID.randomUUID() + "@opspulse.demo";
        for (int attempt = 0; attempt < 5; attempt++) {
            var known = attempt("viewer@opspulse.demo", "Wrong!Password1", "198.51.100.4");
            var missing = attempt(unknown, "Wrong!Password1", "198.51.100.5");

            assertThat(known.getStatus()).isEqualTo(attempt < 3 ? 401 : 429);
            assertThat(missing.getStatus()).isEqualTo(known.getStatus());
            assertThat(comparableBody(missing)).isEqualTo(comparableBody(known));
            assertThat(missing.getHeaderNames()).isEqualTo(known.getHeaderNames());
        }
    }

    @Test
    void oneAddressCannotSprayManyAccounts() throws Exception {
        for (int attempt = 0; attempt < 8; attempt++) {
            assertThat(attempt("spray" + attempt + "@example.test", "Wrong!Password1", "198.51.100.6").getStatus())
                    .isEqualTo(401);
        }

        assertThat(attempt("spray-next@example.test", "Wrong!Password1", "198.51.100.6").getStatus()).isEqualTo(429);
    }

    @Test
    void manyAddressesCannotGuessOneAccountWithoutLimit() throws Exception {
        for (int attempt = 0; attempt < 6; attempt++) {
            assertThat(attempt("target@example.test", "Wrong!Password1", "203.0.113." + attempt).getStatus())
                    .isEqualTo(401);
        }

        assertThat(attempt("target@example.test", "Wrong!Password1", "203.0.113.99").getStatus()).isEqualTo(429);
    }

    private MockHttpServletResponse attempt(String email, String password, String ip) throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                        .with(request -> {
                            request.setRemoteAddr(ip);
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                java.util.Map.of("email", email, "password", password))))
                .andReturn()
                .getResponse();
    }

    private String comparableBody(MockHttpServletResponse response) throws Exception {
        var body = (ObjectNode) objectMapper.readTree(response.getContentAsString());
        body.remove("requestId");
        body.remove("timestamp");
        return body.toString();
    }
}
