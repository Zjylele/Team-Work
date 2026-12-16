package com.teamwork.backend.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.teamwork.backend.common.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ModelTransportTest {
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;
    private String origin;
    private ModelTransport transport;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        transport = new ModelTransport(json, origin);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void openAiSupportsLegacyUrlAndNoKeyLocalEndpoint() {
        AtomicReference<JsonNode> payload = new AtomicReference<>();
        AtomicReference<String> key = new AtomicReference<>();
        server.createContext("/v1/models", exchange -> reply(exchange, 200,
                """
                {"data":[{"id":"local-model"},{"id":"local-model"}]}
                """));
        server.createContext("/v1/chat/completions", exchange -> {
            key.set(exchange.getRequestHeaders().getFirst("Authorization"));
            payload.set(json.readTree(exchange.getRequestBody().readAllBytes()));
            reply(exchange, 200, """
                    {"choices":[{"finish_reason":"stop","message":{"content":"{\\\"ok\\\":true}"}}]}
                    """);
        });
        var target = new ModelTarget("OPENAI", origin + "/v1/chat/completions/", "local-model", "", 3);
        transport.validate(target);
        assertEquals(List.of("local-model"), transport.models(target));
        assertEquals("{\"ok\":true}", transport.complete(target, "system", "user", 100));
        assertNull(key.get());
        assertEquals("local-model", payload.get().path("model").asText());
        assertEquals("system", payload.get().path("messages").path(0).path("content").asText());
    }

    @Test
    void anthropicReadsPagesAndJoinsTextBlocks() {
        AtomicReference<String> headers = new AtomicReference<>();
        server.createContext("/v1/models", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            reply(exchange, 200, query == null
                    ? """
                      {"data":[{"id":"claude"}],"has_more":true,"last_id":"next & one"}
                      """
                    : query.equals("after_id=next+%26+one")
                    ? """
                      {"data":[{"id":"claude-next"}],"has_more":false}
                      """
                    : "{}");
        });
        server.createContext("/v1/messages", exchange -> {
            headers.set(exchange.getRequestHeaders().getFirst("x-api-key") + " "
                    + exchange.getRequestHeaders().getFirst("anthropic-version"));
            exchange.getRequestBody().readAllBytes();
            reply(exchange, 200, """
                    {"stop_reason":"end_turn","content":[{"type":"text","text":"{\\\"ok\\\":"},
                    {"type":"text","text":"true}"}]}
                    """);
        });
        var target = new ModelTarget("ANTHROPIC", origin + "/v1", "claude", "test-token", 3);
        assertEquals(List.of("claude", "claude-next"), transport.models(target));
        assertEquals("{\"ok\":true}", transport.complete(target, "system", "user", 100));
        assertEquals("test-token 2023-06-01", headers.get());
    }

    @Test
    void geminiUsesHeaderAuthenticationAndFiltersUnsupportedModels() {
        AtomicReference<String> key = new AtomicReference<>();
        AtomicReference<JsonNode> payload = new AtomicReference<>();
        server.createContext("/v1beta/models", exchange -> reply(exchange, 200, """
                {"models":[{"name":"models/gemini","supportedGenerationMethods":["generateContent"]},
                {"name":"models/embedding","supportedGenerationMethods":["embedContent"]}]}
                """));
        server.createContext("/v1beta/models/gemini:generateContent", exchange -> {
            key.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            payload.set(json.readTree(exchange.getRequestBody().readAllBytes()));
            reply(exchange, 200, """
                    {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"{\\\"ok\\\":true}"}]}}]}
                    """);
        });
        var target = new ModelTarget("GEMINI", origin + "/v1beta", "models/gemini", "test-token", 3);
        assertEquals(List.of("models/gemini"), transport.models(target));
        assertEquals("{\"ok\":true}", transport.complete(target, "system", "user", 100));
        assertEquals("test-token", key.get());
        assertEquals("application/json", payload.get().path("generationConfig").path("responseMimeType").asText());
    }

    @Test
    void rejectsUnapprovedOriginsAndMetadataEvenWhenAllowlisted() {
        var restricted = new ModelTransport(json, "");
        for (String rejected : List.of(origin, "https://127.0.0.1", "https://10.0.0.1",
                "https://2130706433", "https://192.168.0.1", "https://[::ffff:127.0.0.1]",
                "https://user:password@example.com", "https://example.com?q=k", "https://example.com/v1/../v2")) {
            assertEquals(400, assertThrows(ApiException.class, () -> restricted.validate(
                    new ModelTarget("OPENAI", rejected, "model", "", 3))).getStatus());
        }
        for (String metadata : List.of("http://169.254.169.254", "https://[fd00:ec2::254]",
                "http://metadata.google.internal", "http://168.63.129.16")) {
            assertThrows(ApiException.class, () -> new ModelTransport(json, metadata)
                    .validate(new ModelTarget("OPENAI", metadata, "model", "", 3)));
        }
        assertThrows(ApiException.class, () -> transport.validate(new ModelTarget("OPENAI",
                "http://localhost:" + server.getAddress().getPort(), "model", "", 3)));
    }

    @Test
    void rejectsRedirectsTruncationAndOversizedResponses() {
        server.createContext("/redirect/models", exchange -> {
            exchange.getResponseHeaders().set("Location", origin + "/success/models");
            reply(exchange, 302, "");
        });
        server.createContext("/success/models", exchange -> reply(exchange, 200, "{\"data\":[]}"));
        server.createContext("/length/chat/completions", exchange -> reply(exchange, 200, """
                {"choices":[{"finish_reason":"length","message":{"content":"{}"}}]}
                """));
        server.createContext("/large/chat/completions", exchange -> reply(exchange, 200, " ".repeat(65_537)));
        assertEquals(502, assertThrows(ApiException.class, () ->
                transport.models(new ModelTarget("OPENAI", origin + "/redirect", "model", "", 3))).getStatus());
        for (String prefix : List.of("/length", "/large")) {
            assertEquals(502, assertThrows(ApiException.class, () -> transport.complete(
                    new ModelTarget("OPENAI", origin + prefix, "model", "", 3), "system", "user", 100)).getStatus());
        }
    }

    @Test
    void timesOutDuringResponseBody() {
        server.createContext("/slow/models", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                Thread.sleep(1_500);
                exchange.getResponseBody().write("\"data\":[]}".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals(502, assertThrows(ApiException.class, () ->
                transport.models(new ModelTarget("OPENAI", origin + "/slow", "model", "", 1))).getStatus());
    }

    private static void reply(HttpExchange exchange, int status, String response) throws IOException {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
