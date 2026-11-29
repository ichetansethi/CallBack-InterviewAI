package com.callback.ai.groq;

import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryProperties;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.ResponseErrorHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Replaces Spring AI's default ResponseErrorHandler (SpringAiRetryAutoConfiguration's bean is
 * {@code @ConditionalOnMissingBean}, so this one runs first and takes over) for one reason: the
 * default reads the error body into a message string and discards the headers, so a 429's
 * Retry-After is gone before any exception reaches service code. A 429 becomes
 * GroqRateLimitException with that header; every other status is classified exactly as the
 * default does, from the same spring.ai.retry.* properties (a port of Spring AI 1.0.9's handler).
 *
 * <p>Groq sends Retry-After as a plain integer number of seconds (confirmed live), not an HTTP
 * date, so only that form is parsed.
 */
@AutoConfiguration(before = SpringAiRetryAutoConfiguration.class)
@ConditionalOnClass(SpringAiRetryProperties.class)
@EnableConfigurationProperties(SpringAiRetryProperties.class)
public class GroqErrorHandlingAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public ResponseErrorHandler responseErrorHandler(SpringAiRetryProperties properties) {
        return new ResponseErrorHandler() {

            @Override
            public boolean hasError(ClientHttpResponse response) throws IOException {
                return response.getStatusCode().isError();
            }

            @Override
            public void handleError(ClientHttpResponse response) throws IOException {
                if (!response.getStatusCode().isError()) {
                    return;
                }
                String body = StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
                if (body == null || body.isEmpty()) {
                    body = "No response body available";
                }
                int status = response.getStatusCode().value();
                String message = String.format("HTTP %s - %s", status, body);

                // The default would make a 429 transient only if it is listed in on-http-codes;
                // honor that, otherwise keep the header the default would drop.
                if (properties.getOnHttpCodes().contains(status)) {
                    throw new TransientAiException(message);
                }
                if (status == HttpStatus.TOO_MANY_REQUESTS.value()) {
                    throw new GroqRateLimitException(message, parseRetryAfter(response.getHeaders()));
                }
                if (!properties.isOnClientErrors() && response.getStatusCode().is4xxClientError()) {
                    throw new NonTransientAiException(message);
                }
                if (!CollectionUtils.isEmpty(properties.getExcludeOnHttpCodes())
                        && properties.getExcludeOnHttpCodes().contains(status)) {
                    throw new NonTransientAiException(message);
                }
                throw new TransientAiException(message);
            }
        };
    }

    /** Null if absent or unparseable, so the caller's fallback schedule takes over. */
    static Duration parseRetryAfter(HttpHeaders headers) {
        String value = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null) {
            return null;
        }
        try {
            return Duration.ofSeconds(Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
