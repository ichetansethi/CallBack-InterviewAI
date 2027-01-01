package com.callback.voice.client;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WhisperClientTest {

    @Test
    void sendsTheGlossaryAsThePromptFieldOnlyWhenThereIsOne() {
        assertThat(requestBody("Kafka, idempotent")).contains("name=\"prompt\"").contains("Kafka, idempotent");
        assertThat(requestBody("")).contains("name=\"file\"").doesNotContain("name=\"prompt\"");
    }

    private static String requestBody(String prompt) {
        AtomicReference<String> body = new AtomicReference<>();
        WebClient webClient = WebClient.builder().exchangeFunction(request -> {
            ClientHttpRequest sent = new MockClientHttpRequest(request.method(), request.url());
            return request.writeTo(sent, ExchangeStrategies.withDefaults())
                    .then(Mono.defer(() -> ((MockClientHttpRequest) sent).getBodyAsString()))
                    .doOnNext(body::set)
                    .thenReturn(ClientResponse.create(HttpStatus.OK)
                            .header("Content-Type", "application/json").body("{\"text\":\"ok\"}").build());
        }).build();
        new WhisperClient(webClient, prompt).transcribe(new byte[]{1, 2}).block();
        return body.get();
    }
}
