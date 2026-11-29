package com.callback.voice.turn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A local stand-in for Groq's OpenAI-compatible /v1/chat/completions, replaying a scripted queue of
 * responses — for behaviour a real model can't be made to produce on demand (a 429, a decision that
 * breaks the rules). A decision is served as the JSON message content the response_format schema asks
 * for; the stub doesn't enforce the schema, so it can play a model that ignores it. The action enum
 * of each request's schema is recorded, so tests can check what the model was allowed to choose.
 */
final class StubGroqServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;
    private final Queue<Response> script = new ConcurrentLinkedQueue<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final List<String> schemaActions = new CopyOnWriteArrayList<>();

    /** action/responseText are set only for a decision; its JSON content is built when served. */
    record Response(int status, String retryAfter, String body, String action, String responseText) {
        Response(int status, String retryAfter, String body) {
            this(status, retryAfter, body, null, null);
        }

        static Response rateLimited(String retryAfter) {
            return new Response(429, retryAfter, """
                    {"error":{"message":"Rate limit reached for model on tokens per minute (TPM)","type":"tokens","code":"rate_limit_exceeded"}}""");
        }

        static Response decision(String action, String responseText) {
            return new Response(200, null, """
                    {"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"openai/gpt-oss-120b",
                     "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":CONTENT}}],
                     "usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}""", action, responseText);
        }
    }

    StubGroqServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            JsonNode request = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            Response next = script.poll();
            if (next == null) {
                next = new Response(500, null, "{\"error\":{\"message\":\"stub script exhausted\"}}");
            }
            List<String> actions = new ArrayList<>();
            request.at("/response_format/json_schema/schema/properties/action/enum")
                    .forEach(a -> actions.add(a.asText()));
            schemaActions.clear();
            schemaActions.addAll(actions);
            String body = next.body();
            if (next.action() != null) {
                // The decision is a JSON document carried as the message's string content: serialize twice.
                String content = MAPPER.writeValueAsString(java.util.Map.of(
                        "action", next.action(), "responseText", next.responseText()));
                body = body.replace("CONTENT", MAPPER.writeValueAsString(content));
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (next.retryAfter() != null) {
                exchange.getResponseHeaders().add("Retry-After", next.retryAfter());
            }
            exchange.sendResponseHeaders(next.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** Queues one decision; a JSON-schema response is a single request, unlike a tool call's two. */
    void thenDecision(String action, String responseText) {
        script.add(Response.decision(action, responseText));
    }

    void then(Response response) {
        script.add(response);
    }

    void reset() {
        script.clear();
        requests.set(0);
        schemaActions.clear();
    }

    int requests() {
        return requests.get();
    }

    /** The action enum the last request's response_format schema allowed. */
    List<String> schemaActions() {
        return schemaActions;
    }

    void stop() {
        server.stop(0);
    }
}
