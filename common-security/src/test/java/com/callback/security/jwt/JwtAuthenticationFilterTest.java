package com.callback.security.jwt;

import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The servlet filter every servlet service relies on: it only ever adds an authentication for a
 * token that verifies, never rejects a request itself (each service's SecurityConfig does that),
 * and always passes the request on. Signed with a throwaway key pair, as in JwtValidatorTest.
 */
class JwtAuthenticationFilterTest {

    private static final String EMAIL = "candidate@example.com";

    private final KeyPair trusted = rsaKeyPair();
    private final JwtAuthenticationFilter filter = new JwtAuthenticationFilter(new JwtValidator(trusted.getPublic()));

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void aValidBearerTokenAuthenticatesTheRequestAsTheTokensEmail() throws Exception {
        Authentication seen = run(request("Bearer " + token(trusted, EMAIL, 60)));

        assertThat(seen).isNotNull();
        assertThat(seen.getName()).isEqualTo(EMAIL);
        assertThat(seen.isAuthenticated()).isTrue();
        assertThat(seen.getAuthorities()).isEmpty();
    }

    @Test
    void anExpiredTokenLeavesTheRequestUnauthenticated() throws Exception {
        assertThat(run(request("Bearer " + token(trusted, EMAIL, -60)))).isNull();
    }

    @Test
    void aTokenSignedByAnotherKeyLeavesTheRequestUnauthenticated() throws Exception {
        assertThat(run(request("Bearer " + token(rsaKeyPair(), EMAIL, 60)))).isNull();
    }

    @Test
    void garbageAfterBearerLeavesTheRequestUnauthenticated() throws Exception {
        assertThat(run(request("Bearer not-a-jwt"))).isNull();
    }

    @Test
    void aNonBearerSchemeIsIgnoredEvenWithAValidToken() throws Exception {
        assertThat(run(request("Basic " + token(trusted, EMAIL, 60)))).isNull();
    }

    @Test
    void noAuthorizationHeaderLeavesTheRequestUnauthenticated() throws Exception {
        assertThat(run(request(null))).isNull();
    }

    @Test
    void anExistingAuthenticationIsNotReplaced() throws Exception {
        var existing = new UsernamePasswordAuthenticationToken("already@example.com", null, List.of());
        SecurityContextHolder.getContext().setAuthentication(existing);

        assertThat(run(request("Bearer " + token(trusted, EMAIL, 60)))).isSameAs(existing);
    }

    @Test
    void theRequestAlwaysContinuesDownTheChain() throws Exception {
        for (String header : new String[] {null, "Bearer not-a-jwt", "Bearer " + token(trusted, EMAIL, 60)}) {
            SecurityContextHolder.clearContext();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(request(header), new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as("chain called for header %s", header).isNotNull();
        }
    }

    /** Runs the filter and returns the authentication the next filter in the chain would see. */
    private Authentication run(MockHttpServletRequest request) throws Exception {
        AtomicReference<Authentication> seen = new AtomicReference<>();
        filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> seen.set(SecurityContextHolder.getContext().getAuthentication()));
        return seen.get();
    }

    private static MockHttpServletRequest request(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/jd");
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return request;
    }

    static String token(KeyPair signer, String email, long expiresInSeconds) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(email)
                .issuedAt(Date.from(now.minus(2, ChronoUnit.MINUTES)))
                .expiration(Date.from(now.plusSeconds(expiresInSeconds)))
                .signWith(signer.getPrivate(), Jwts.SIG.RS256)
                .compact();
    }

    static KeyPair rsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
