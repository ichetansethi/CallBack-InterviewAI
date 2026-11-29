package com.callback.security.jwt;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;

import java.security.KeyPair;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.callback.security.jwt.JwtAuthenticationFilterTest.rsaKeyPair;
import static com.callback.security.jwt.JwtAuthenticationFilterTest.token;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reactive filter used by the gateway and voice-orchestrator. Like the servlet one it never
 * rejects; it only puts an authentication into the Reactor context for a token that verifies.
 * WebSocket upgrades can't carry a header from a browser, so a {@code token} query parameter is
 * checked first and wins over the Authorization header.
 */
class ReactiveJwtAuthenticationFilterTest {

    private static final String EMAIL = "candidate@example.com";

    private final KeyPair trusted = rsaKeyPair();
    private final ReactiveJwtAuthenticationFilter filter =
            new ReactiveJwtAuthenticationFilter(new JwtValidator(trusted.getPublic()));

    @Test
    void aValidBearerHeaderAuthenticatesAsTheTokensEmail() {
        Optional<Authentication> seen = run(MockServerHttpRequest.get("/jd")
                .header("Authorization", "Bearer " + token(trusted, EMAIL, 60)));

        assertThat(seen).hasValueSatisfying(auth -> {
            assertThat(auth.getName()).isEqualTo(EMAIL);
            assertThat(auth.isAuthenticated()).isTrue();
        });
    }

    @Test
    void aValidTokenQueryParameterAuthenticatesAWebSocketUpgrade() {
        Optional<Authentication> seen = run(MockServerHttpRequest.get("/voice/session")
                .queryParam("token", token(trusted, EMAIL, 60)));

        assertThat(seen).map(Authentication::getName).hasValue(EMAIL);
    }

    @Test
    void theQueryParameterWinsOverTheHeader() {
        Optional<Authentication> seen = run(MockServerHttpRequest.get("/voice/session")
                .queryParam("token", token(trusted, "from-query@example.com", 60))
                .header("Authorization", "Bearer " + token(trusted, "from-header@example.com", 60)));

        assertThat(seen).map(Authentication::getName).hasValue("from-query@example.com");
    }

    @Test
    void aBlankQueryParameterFallsBackToTheHeader() {
        Optional<Authentication> seen = run(MockServerHttpRequest.get("/voice/session")
                .queryParam("token", " ")
                .header("Authorization", "Bearer " + token(trusted, EMAIL, 60)));

        assertThat(seen).map(Authentication::getName).hasValue(EMAIL);
    }

    @Test
    void anInvalidQueryParameterIsNotRescuedByAValidHeader() {
        // The query token is chosen first; if it fails, the request is unauthenticated.
        Optional<Authentication> seen = run(MockServerHttpRequest.get("/voice/session")
                .queryParam("token", "not-a-jwt")
                .header("Authorization", "Bearer " + token(trusted, EMAIL, 60)));

        assertThat(seen).isEmpty();
    }

    @Test
    void expiredForeignOrMissingTokensLeaveTheRequestUnauthenticated() {
        assertThat(run(MockServerHttpRequest.get("/jd").header("Authorization", "Bearer " + token(trusted, EMAIL, -60)))).isEmpty();
        assertThat(run(MockServerHttpRequest.get("/jd").header("Authorization", "Bearer " + token(rsaKeyPair(), EMAIL, 60)))).isEmpty();
        assertThat(run(MockServerHttpRequest.get("/jd").header("Authorization", "Basic " + token(trusted, EMAIL, 60)))).isEmpty();
        assertThat(run(MockServerHttpRequest.get("/jd"))).isEmpty();
    }

    @Test
    void theRequestAlwaysContinuesDownTheChain() {
        AtomicBoolean called = new AtomicBoolean();
        filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/jd").header("Authorization", "Bearer junk")),
                exchange -> Mono.fromRunnable(() -> called.set(true))).block();

        assertThat(called).isTrue();
    }

    /** Runs the filter and returns the authentication the rest of the chain would see. */
    private Optional<Authentication> run(MockServerHttpRequest.BaseBuilder<?> request) {
        Authentication[] seen = new Authentication[1];
        filter.filter(MockServerWebExchange.from(request), exchange -> ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .doOnNext(auth -> seen[0] = auth)
                        .then())
                .block();
        return Optional.ofNullable(seen[0]);
    }
}
