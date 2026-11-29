package com.callback.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;

import java.net.InetSocketAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The key decides whose bucket a request spends. An authenticated request must use the user's
 * bucket (so one user's burst never eats another's quota); anything else falls back to the
 * caller's IP. An empty key would make the limiter deny every request.
 */
class UserKeyResolverTest {

    private final KeyResolver resolver = new RateLimitConfig().userKeyResolver();

    @Test
    void anAuthenticatedRequestIsKeyedByTheUsersEmail() {
        // The 3-arg constructor marks the token authenticated, as ReactiveJwtAuthenticationFilter's does.
        var auth = new UsernamePasswordAuthenticationToken("candidate@example.com", null, List.of());

        String key = resolver.resolve(exchangeFrom("203.0.113.7"))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block();

        assertThat(key).isEqualTo("user:candidate@example.com");
    }

    @Test
    void anUnauthenticatedRequestIsKeyedByTheCallersIp() {
        assertThat(resolver.resolve(exchangeFrom("203.0.113.7")).block()).isEqualTo("ip:203.0.113.7");
    }

    @Test
    void anAuthenticationNotMarkedAuthenticatedFallsBackToTheIp() {
        // The 2-arg constructor leaves isAuthenticated() false.
        var unauthenticated = new UsernamePasswordAuthenticationToken("candidate@example.com", null);

        String key = resolver.resolve(exchangeFrom("203.0.113.7"))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(unauthenticated))
                .block();

        assertThat(key).isEqualTo("ip:203.0.113.7");
    }

    @Test
    void aRequestWithNoRemoteAddressStillGetsANonEmptyKey() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/jd").build());

        assertThat(resolver.resolve(exchange).block()).isEqualTo("ip:unknown");
    }

    private static MockServerWebExchange exchangeFrom(String ip) {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/jd")
                .remoteAddress(new InetSocketAddress(ip, 54321)).build());
    }
}
