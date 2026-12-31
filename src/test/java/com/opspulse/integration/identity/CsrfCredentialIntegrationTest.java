package com.opspulse.integration.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspulse.integration.support.PostgresIntegrationTestSupport;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * CSRF protection is disabled in SecurityConfig because no credential is attached by the browser.
 * These tests fail if cookies, sessions or form fields ever start to authenticate a request. If one
 * does, enable CSRF protection instead of relaxing the test.
 */
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
class CsrfCredentialIntegrationTest extends PostgresIntegrationTestSupport {

    private static final Set<String> TOKEN_IN_BODY_ENDPOINTS =
            Set.of("POST /api/auth/login", "POST /api/auth/refresh", "POST /api/auth/logout");

    private static final Set<String> STATE_CHANGING_METHODS =
            Set.of("POST", "PUT", "PATCH", "DELETE");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    void loginCreatesNoCookieOrServerSession() throws Exception {
        MvcResult result = login();

        assertThat(result.getResponse().getCookies()).isEmpty();
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        assertThat(result.getRequest().getSession(false)).isNull();
    }

    @Test
    void everyStateChangingEndpointIgnoresValidTokensSentAsCookies() throws Exception {
        JsonNode tokens = tokens(login());
        Cookie[] cookies = tokenCookies(tokens);
        List<String> endpoints = stateChangingEndpoints();
        assertThat(endpoints).hasSizeGreaterThan(20).containsAll(TOKEN_IN_BODY_ENDPOINTS);

        List<String> notRejected = new ArrayList<>();
        for (String endpoint : endpoints) {
            if (TOKEN_IN_BODY_ENDPOINTS.contains(endpoint)) {
                continue;
            }
            String[] parts = endpoint.split(" ", 2);
            int status = mockMvc.perform(request(HttpMethod.valueOf(parts[0]), parts[1])
                            .cookie(cookies)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andReturn()
                    .getResponse()
                    .getStatus();
            if (status != 401) {
                notRejected.add(endpoint + " -> " + status);
            }
        }
        assertThat(notRejected).isEmpty();
    }

    @Test
    void sessionUsedForAnAuthenticatedRequestDoesNotAuthenticateTheNextOne() throws Exception {
        String accessToken = tokens(login()).get("accessToken").asText();
        var session = new MockHttpSession();
        String missing = "/api/risks/" + UUID.randomUUID() + "/acknowledge";

        int withBearer = mockMvc.perform(post(missing)
                        .session(session)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andReturn()
                .getResponse()
                .getStatus();
        assertThat(withBearer).isNotEqualTo(401);

        mockMvc.perform(post(missing)
                        .session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void accessTokenInFormFieldOrQueryDoesNotAuthenticate() throws Exception {
        String accessToken = tokens(login()).get("accessToken").asText();

        mockMvc.perform(post("/api/risks/scan")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("access_token", accessToken))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/risks/scan?access_token=" + accessToken))
                .andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/refresh", "/api/auth/logout"})
    void refreshTokenCookieIsIgnored(String path) throws Exception {
        JsonNode tokens = tokens(login());

        mockMvc.perform(post(path)
                        .cookie(tokenCookies(tokens))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        assertRefreshTokenStillWorks(tokens);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "application/x-www-form-urlencoded", "multipart/form-data"})
    void contentTypesAFormCanSendDoNotReachTokenEndpoints(String contentType) throws Exception {
        JsonNode tokens = tokens(login());
        String body = objectMapper.writeValueAsString(
                Map.of("refreshToken", tokens.get("refreshToken").asText()));

        for (String path : List.of("/api/auth/refresh", "/api/auth/logout")) {
            int status = mockMvc.perform(post(path).contentType(contentType).content(body))
                    .andReturn()
                    .getResponse()
                    .getStatus();
            assertThat(status).as(path + " with " + contentType).isGreaterThanOrEqualTo(400);
        }

        assertRefreshTokenStillWorks(tokens);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://untrusted.example", "null"})
    void untrustedOriginGetsNoCorsPermission(String origin) throws Exception {
        for (String path : List.of("/api/orders", "/api/auth/refresh")) {
            mockMvc.perform(options(path)
                            .header(HttpHeaders.ORIGIN, origin)
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                            .header(
                                    HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS,
                                    "authorization,content-type"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
                    .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS));
        }
    }

    private List<String> stateChangingEndpoints() {
        return handlerMapping.getHandlerMethods().entrySet().stream()
                .filter(entry -> entry.getValue().getBeanType().getName().startsWith("com.opspulse."))
                .flatMap(entry -> entry.getKey().getMethodsCondition().getMethods().stream()
                        .map(Enum::name)
                        .filter(STATE_CHANGING_METHODS::contains)
                        .flatMap(method -> entry.getKey().getPatternValues().stream()
                                .map(path -> method + " " + withSampleIds(path))))
                .sorted()
                .toList();
    }

    private static String withSampleIds(String path) {
        return path.replaceAll("\\{[^}]+}", "10000000-0000-0000-0000-000000000001");
    }

    private static Cookie[] tokenCookies(JsonNode tokens) {
        String access = tokens.get("accessToken").asText();
        String refresh = tokens.get("refreshToken").asText();
        return Stream.concat(
                        Stream.of("Authorization", "accessToken", "access_token", "token", "jwt", "JSESSIONID")
                                .map(name -> new Cookie(name, access)),
                        Stream.of("refreshToken", "refresh_token", "opspulse.refreshToken")
                                .map(name -> new Cookie(name, refresh)))
                .toArray(Cookie[]::new);
    }

    private void assertRefreshTokenStillWorks(JsonNode tokens) throws Exception {
        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("refreshToken", tokens.get("refreshToken").asText()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    private MvcResult login() throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"admin@opspulse.demo","password":"OpsPulseDemo!2026"}
                                """))
                .andExpect(status().isOk())
                .andReturn();
    }

    private JsonNode tokens(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}
