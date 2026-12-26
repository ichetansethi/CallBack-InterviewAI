package com.callback.gateway;

import org.junit.jupiter.api.Tag;
import com.callback.security.jwt.JwtValidator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The gateway's RequestRateLimiter end to end, previously only checked by hand: the real gateway,
 * the real Redis token bucket (localhost:6379, e.g. {@code docker compose up -d redis}) and a stub
 * backend standing in for every service, so a 429 can be told apart from a request that reached a
 * service. JWT checking is mocked here (common-security's own tests cover it): a token
 * {@code token-for:<email>} is valid for that email, anything else is invalid.
 *
 * <p>Configured limits: burst 10, refill 5/s. A burst is sent concurrently so little refills during
 * it; the assertions still allow one refilled token. Every test uses fresh emails, so buckets left
 * in Redis by earlier runs don't matter.
 *
 * <p>Spring Cloud Gateway's RedisRateLimiter fails open: with Redis unreachable it lets everything
 * through, and these tests fail on "no 429".
 */
// server.address: the random port is then free on 127.0.0.1 specifically, which the client calls.
// Bound to all interfaces instead, a process already on 127.0.0.1:<port> could take the requests
// (one run saw every request 404 without reaching the gateway's routes).
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@Tag("integration")
class GatewayRateLimitTest {

    private static final int BURST = 10;
    private static final StubBackend BACKEND = StubBackend.start();

    @MockitoBean
    private JwtValidator jwtValidator;

    @Autowired
    private ReactiveStringRedisTemplate redis;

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
        when(jwtValidator.isValid(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).startsWith("token-for:"));
        when(jwtValidator.extractEmail(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).substring("token-for:".length()));
        // 127.0.0.1, not localhost, so the IP bucket key is predictable.
        client = WebClient.create("http://127.0.0.1:" + port);
    }

    @AfterAll
    static void stopBackend() {
        BACKEND.stop();
    }

    @Test
    void aBurstPastTheBucketIsRejectedWith429AndNeverReachesTheService() {
        Map<Integer, Long> statuses = burst("/jd", "token-for:" + freshEmail(), 20);

        long ok = statuses.getOrDefault(200, 0L);
        assertThat(ok).isBetween((long) BURST, BURST + 1L);
        assertThat(statuses.getOrDefault(429, 0L)).isEqualTo(20 - ok);
        assertThat(BACKEND.requests()).hasSize((int) ok);
    }

    @Test
    void oneUsersBurstDoesNotSpendAnotherUsersBucket() {
        burst("/jd", "token-for:" + freshEmail(), 20);

        assertThat(burst("/jd", "token-for:" + freshEmail(), BURST)).containsOnlyKeys(200);
    }

    @Test
    void bucketsArePerRouteSoExhaustingOneRouteLeavesAnotherOpen() {
        String token = "token-for:" + freshEmail();
        burst("/jd", token, 20);

        assertThat(burst("/compatibility/analyses", token, BURST)).containsOnlyKeys(200);
    }

    @Test
    void theResponseReportsTheRemainingBudget() {
        HttpHeaders headers = send(HttpMethod.GET, "/jd", "token-for:" + freshEmail(), r -> Mono.just(r.headers().asHttpHeaders()));

        assertThat(headers.getFirst("X-RateLimit-Burst-Capacity")).isEqualTo(String.valueOf(BURST));
        assertThat(headers.getFirst("X-RateLimit-Remaining")).isEqualTo(String.valueOf(BURST - 1));
    }

    @Test
    void aValidTokenSpendsTheUsersBucketAndAnInvalidOneSpendsTheIpBucket() {
        String email = freshEmail();
        redis.delete(redis.keys("*{jd-resume.ip:127.0.0.1}*")).block();

        send(HttpMethod.GET, "/jd", "token-for:" + email, r -> Mono.just(r.statusCode()));
        assertThat(bucketKeys("*{jd-resume.user:" + email + "}*")).isNotEmpty();
        assertThat(bucketKeys("*{jd-resume.ip:127.0.0.1}*")).isEmpty();

        send(HttpMethod.GET, "/jd", "forged", r -> Mono.just(r.statusCode()));
        assertThat(bucketKeys("*{jd-resume.ip:127.0.0.1}*")).isNotEmpty();
    }

    @Test
    void routesForwardMethodPathQueryAndTokenUnchanged() {
        String token = "token-for:" + freshEmail();

        send(HttpMethod.GET, "/questions/sets/42?page=2", token, r -> Mono.just(r.statusCode()));
        send(HttpMethod.POST, "/auth/login", null, r -> Mono.just(r.statusCode()));

        assertThat(BACKEND.requests())
                .extracting(StubBackend.Request::method, StubBackend.Request::pathAndQuery, StubBackend.Request::authorization)
                .containsExactly(
                        tuple("GET", "/questions/sets/42?page=2", "Bearer " + token),
                        tuple("POST", "/auth/login", null));
    }

    @Test
    void aPathNoRouteMatchesIs404FromTheGatewayItself() {
        HttpStatusCode status = send(HttpMethod.GET, "/admin/secrets", null, r -> Mono.just(r.statusCode()));

        assertThat(status.value()).isEqualTo(404);
        assertThat(BACKEND.requests()).isEmpty();
    }

    private <T> T send(HttpMethod method, String path, String token,
                       Function<org.springframework.web.reactive.function.client.ClientResponse, Mono<T>> handler) {
        return client.method(method).uri(path)
                .headers(h -> { if (token != null) h.setBearerAuth(token); })
                .exchangeToMono(r -> r.releaseBody().then(handler.apply(r)))
                .block(Duration.ofSeconds(10));
    }

    /** Fires n requests at once and counts the status codes. */
    private Map<Integer, Long> burst(String path, String token, int n) {
        return Flux.range(0, n)
                .flatMap(i -> client.get().uri(path).headers(h -> h.setBearerAuth(token))
                        .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value())), n)
                .collect(Collectors.groupingBy(s -> s, Collectors.counting()))
                .block(Duration.ofSeconds(30));
    }

    private List<String> bucketKeys(String pattern) {
        return redis.keys(pattern).collectList().block(Duration.ofSeconds(5));
    }

    private static String freshEmail() {
        return "rl-" + UUID.randomUUID() + "@example.com";
    }

    /** Answers 200 to anything and records what arrived. */
    static final class StubBackend {
        record Request(String method, String pathAndQuery, String authorization) {}

        private final HttpServer server;
        private final Queue<Request> requests = new ConcurrentLinkedQueue<>();

        private StubBackend(HttpServer server) {
            this.server = server;
        }

        static StubBackend start() {
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                StubBackend stub = new StubBackend(server);
                server.createContext("/", exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    stub.requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                            exchange.getRequestHeaders().getFirst("Authorization")));
                    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
                server.setExecutor(Executors.newFixedThreadPool(8));
                server.start();
                return stub;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        List<Request> requests() {
            return List.copyOf(requests);
        }

        void reset() {
            requests.clear();
        }

        void stop() {
            server.stop(0);
        }
    }
}
