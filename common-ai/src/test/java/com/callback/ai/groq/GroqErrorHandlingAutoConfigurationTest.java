package com.callback.ai.groq;

import org.junit.jupiter.api.Test;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryProperties;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.ResponseErrorHandler;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Proves the one reason this handler exists over Spring AI's default: a 429's Retry-After header
 * survives into GroqRateLimitException instead of being discarded, while every other status code
 * still gets the same classification the default would have given it.
 */
class GroqErrorHandlingAutoConfigurationTest {

    private final ResponseErrorHandler handler = new GroqErrorHandlingAutoConfiguration().responseErrorHandler(new SpringAiRetryProperties());

    private ClientHttpResponse mockResponse(HttpStatus status, String retryAfterHeader, String body) throws Exception {
        ClientHttpResponse response = mock(ClientHttpResponse.class);
        when(response.getStatusCode()).thenReturn(status);
        HttpHeaders headers = new HttpHeaders();
        if (retryAfterHeader != null) {
            headers.add(HttpHeaders.RETRY_AFTER, retryAfterHeader);
        }
        when(response.getHeaders()).thenReturn(headers);
        InputStream bodyStream = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        when(response.getBody()).thenReturn(bodyStream);
        return response;
    }

    @Test
    void a429WithARetryAfterHeaderCarriesThatDurationOnGroqRateLimitException() throws Exception {
        ClientHttpResponse response = mockResponse(HttpStatus.TOO_MANY_REQUESTS, "4", "{\"error\":\"rate limited\"}");

        assertThatThrownBy(() -> handler.handleError(response))
                .isInstanceOf(GroqRateLimitException.class)
                .satisfies(e -> assertThat(((GroqRateLimitException) e).retryAfter()).isEqualTo(Duration.ofSeconds(4)));
    }

    @Test
    void a429WithNoRetryAfterHeaderCarriesANullDuration() throws Exception {
        ClientHttpResponse response = mockResponse(HttpStatus.TOO_MANY_REQUESTS, null, "{\"error\":\"rate limited\"}");

        assertThatThrownBy(() -> handler.handleError(response))
                .isInstanceOf(GroqRateLimitException.class)
                .satisfies(e -> assertThat(((GroqRateLimitException) e).retryAfter()).isNull());
    }

    @Test
    void anUnparseableRetryAfterHeaderFallsBackToANullDurationRatherThanFailing() throws Exception {
        ClientHttpResponse response = mockResponse(HttpStatus.TOO_MANY_REQUESTS, "not-a-number", "{\"error\":\"rate limited\"}");

        assertThatThrownBy(() -> handler.handleError(response))
                .isInstanceOf(GroqRateLimitException.class)
                .satisfies(e -> assertThat(((GroqRateLimitException) e).retryAfter()).isNull());
    }

    @Test
    void otherFourXxStatusesStillThrowNonTransientAiExceptionLikeTheDefaultHandlerWould() throws Exception {
        ClientHttpResponse response = mockResponse(HttpStatus.UNAUTHORIZED, null, "{\"error\":\"bad key\"}");

        assertThatThrownBy(() -> handler.handleError(response)).isInstanceOf(NonTransientAiException.class);
    }

    @Test
    void fiveXxStatusesStillThrowTransientAiExceptionLikeTheDefaultHandlerWould() throws Exception {
        ClientHttpResponse response = mockResponse(HttpStatus.SERVICE_UNAVAILABLE, null, "{\"error\":\"down\"}");

        assertThatThrownBy(() -> handler.handleError(response)).isInstanceOf(TransientAiException.class);
    }

    @Test
    void a429IsStillANonTransientAiExceptionWithTheDefaultMessageForm() throws Exception {
        ClientHttpResponse response = mockResponse(HttpStatus.TOO_MANY_REQUESTS, "4", "{\"error\":\"rate limited\"}");

        assertThatThrownBy(() -> handler.handleError(response))
                .isInstanceOf(NonTransientAiException.class)
                .hasMessage("HTTP 429 - {\"error\":\"rate limited\"}");
    }

    @Test
    void replacesSpringAisDefaultHandlerWhenBothAutoConfigurationsLoad() throws Exception {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        SpringAiRetryAutoConfiguration.class, GroqErrorHandlingAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasSingleBean(ResponseErrorHandler.class);
                    ResponseErrorHandler fromContext = context.getBean(ResponseErrorHandler.class);
                    ClientHttpResponse response = mockResponse(HttpStatus.TOO_MANY_REQUESTS, "7", "{}");
                    assertThatThrownBy(() -> fromContext.handleError(response))
                            .isInstanceOf(GroqRateLimitException.class)
                            .satisfies(e -> assertThat(((GroqRateLimitException) e).retryAfter())
                                    .isEqualTo(Duration.ofSeconds(7)));
                });
    }

    @Test
    void suggestedDelayPrefersRetryAfterThenFallsBackTo2s4s8s() {
        assertThat(new GroqRateLimitException("HTTP 429", Duration.ofSeconds(3)).suggestedDelay(5))
                .isEqualTo(Duration.ofSeconds(3));
        GroqRateLimitException noHeader = new GroqRateLimitException("HTTP 429", null);
        assertThat(noHeader.suggestedDelay(0)).isEqualTo(Duration.ofSeconds(2));
        assertThat(noHeader.suggestedDelay(1)).isEqualTo(Duration.ofSeconds(4));
        assertThat(noHeader.suggestedDelay(2)).isEqualTo(Duration.ofSeconds(8));
        assertThat(noHeader.suggestedDelay(9)).isEqualTo(Duration.ofSeconds(8));
    }

    @Test
    void findInLooksThroughTheCauseChain() {
        GroqRateLimitException rateLimit = new GroqRateLimitException("HTTP 429", null);
        RuntimeException wrapped = new IllegalStateException("outer", new RuntimeException("mid", rateLimit));

        assertThat(GroqRateLimitException.findIn(wrapped)).isSameAs(rateLimit);
        assertThat(GroqRateLimitException.findIn(new IllegalStateException("no 429"))).isNull();
    }
}
