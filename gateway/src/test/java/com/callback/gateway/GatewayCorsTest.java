package com.callback.gateway;

import com.callback.security.jwt.JwtValidator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The gateway's globalcors config, end to end against a stub backend (see GatewayRateLimitTest for
 * the setup, including the Redis the rate limiter needs on localhost:6379). Origins come from
 * CORS_ALLOWED_ORIGINS here, which also proves a comma-separated value binds to the list.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "CORS_ALLOWED_ORIGINS=http://app.test,http://other-app.test"})
class GatewayCorsTest {

    private static final String ALLOWED = "http://app.test";
    private static final GatewayRateLimitTest.StubBackend BACKEND = GatewayRateLimitTest.StubBackend.start();

    @MockitoBean
    private JwtValidator jwtValidator;

    @LocalServerPort
    private int port;

    private WebClient client;

    @DynamicPropertySource
    static void routeEveryServiceToTheStub(DynamicPropertyRegistry registry) {
        for (String service : List.of("AUTH_SERVICE_URL", "JD_RESUME_SERVICE_URL", "COMPATIBILITY_SERVICE_URL",
                "QUESTION_SERVICE_URL", "SESSION_HISTORY_SERVICE_URL")) {
            registry.add(service, BACKEND::url);
        }
    }

    @BeforeEach
    void setUp() {
        BACKEND.reset();
        when(jwtValidator.isValid(anyString())).thenReturn(false);
        client = WebClient.create("http://127.0.0.1:" + port);
    }

    @AfterAll
    static void stopBackend() {
        BACKEND.stop();
    }

    @Test
    void aPreflightFromAnAllowedOriginIsAnsweredByTheGatewayItself() {
        ClientResponse response = preflight(ALLOWED, "POST");
        HttpHeaders headers = response.headers().asHttpHeaders();

        assertThat(response.statusCode().value()).isEqualTo(200);
        assertThat(headers.getAccessControlAllowOrigin()).isEqualTo(ALLOWED);
        assertThat(headers.getAccessControlAllowMethods()).contains(HttpMethod.POST);
        assertThat(headers.getAccessControlAllowHeaders())
                .map(String::toLowerCase).contains("authorization", "content-type");
        assertThat(headers.getAccessControlAllowCredentials()).isFalse();
        assertThat(headers.getAccessControlMaxAge()).isEqualTo(3600);
        assertThat(BACKEND.requests()).isEmpty();
    }

    @Test
    void everyConfiguredOriginIsAllowed() {
        ClientResponse response = preflight("http://other-app.test", "GET");

        assertThat(response.statusCode().value()).isEqualTo(200);
        assertThat(response.headers().asHttpHeaders().getAccessControlAllowOrigin()).isEqualTo("http://other-app.test");
    }

    @Test
    void aPreflightFromAnyOtherOriginIs403AndNeverReachesTheService() {
        ClientResponse response = preflight("http://evil.test", "POST");

        assertThat(response.statusCode().value()).isEqualTo(403);
        assertThat(response.headers().asHttpHeaders().getAccessControlAllowOrigin()).isNull();
        assertThat(BACKEND.requests()).isEmpty();
    }

    @Test
    void aMethodTheApiDoesNotUseIsNotAllowed() {
        assertThat(preflight(ALLOWED, "DELETE").statusCode().value()).isEqualTo(403);
    }

    @Test
    void anActualRequestFromAnAllowedOriginCarriesTheCorsAndExposedHeaders() {
        HttpHeaders headers = send(HttpMethod.GET, h -> h.setOrigin(ALLOWED)).headers().asHttpHeaders();

        assertThat(headers.getAccessControlAllowOrigin()).isEqualTo(ALLOWED);
        assertThat(headers.getAccessControlExposeHeaders()).contains("Location", "X-RateLimit-Remaining");
        assertThat(BACKEND.requests()).hasSize(1);
    }

    /** Same path a browser WebSocket upgrade takes: a plain GET carrying a disallowed Origin. */
    @Test
    void anActualRequestFromAnyOtherOriginIs403AndNeverReachesTheService() {
        ClientResponse response = send(HttpMethod.GET, h -> h.setOrigin("http://evil.test"));

        assertThat(response.statusCode().value()).isEqualTo(403);
        assertThat(BACKEND.requests()).isEmpty();
    }

    @Test
    void aRequestWithoutAnOriginIsUnaffected() {
        ClientResponse response = send(HttpMethod.GET, h -> { });

        assertThat(response.statusCode().value()).isEqualTo(200);
        assertThat(response.headers().asHttpHeaders().getAccessControlAllowOrigin()).isNull();
    }

    private ClientResponse preflight(String origin, String method) {
        return send(HttpMethod.OPTIONS, h -> {
            h.setOrigin(origin);
            h.set(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, method);
            h.set(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,content-type");
        });
    }

    private ClientResponse send(HttpMethod method, Consumer<HttpHeaders> headers) {
        return client.method(method).uri("/jd").headers(headers)
                .exchangeToMono(r -> r.releaseBody().thenReturn(r))
                .block(Duration.ofSeconds(10));
    }
}
