package com.teamwork.backend.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

class AgentModelTest {
    private final AgentModel model = new AgentModel(JsonMapper.builder().build(), org.mockito.Mockito.mock(ModelSettings.class), null);

    @Test
    void acceptsReadIntentsAndBoundedBatchActionsButNeverModelSuppliedIds() {
        assertEquals("QUERY_COUNT",model.parseIntent("{\"action\":\"QUERY_COUNT\"}").action());
        assertEquals("COMBINATION",model.parseIntent("""
                {"action":"COMBINATION","project":"演示","actions":[
                  {"type":"ADD_MEMBER","member":"甲"},{"type":"ADD_MEMBER","member":"乙"}]}
                """).action());
        for (var content : new String[]{
                """
                {"action":"COMBINATION","actions":[{"type":"DELETE","member":"甲"}]}
                """,
                """
                {"action":"COMBINATION","actions":[{"type":"ADD_MEMBER","memberId":7}]}
                """,
                """
                {"action":"CREATE_PROJECT","actions":[{"type":"ADD_MEMBER","member":"甲"}]}
                """}) assertThrows(AgentModel.ProviderException.class,()->model.parseIntent(content));
    }

    @Test
    void permitsPartialIntentsAndClarification() {
        var partial = model.parseIntent("""
                {"action":"CREATE_TASK","project":"示例项目","stage":null}
                """);
        assertEquals("CREATE_TASK", partial.action());
        assertEquals("示例项目", partial.project());
        assertNull(partial.stage());
        assertEquals("CLARIFY", model.parseIntent("{\"action\":\"CLARIFY\"}").action());
    }

    @Test
    void rejectsUnknownActionsFieldsAndTypes() {
        for (String content : new String[] {
                "{\"action\":\"DELETE_PROJECT\"}",
                "{\"action\":\"CREATE_TASK\",\"projectId\":10}",
                "{\"action\":\"REASSIGN\",\"member\":10}",
                "{\"action\":\"CREATE_PROJECT\",\"task\":\"unrelated\"}",
                "{\"action\":\"NO_ACTION\",\"action\":\"CREATE_PROJECT\"}",
                "{\"action\":\"NO_ACTION\"} {\"action\":\"CREATE_PROJECT\"}"}) {
            assertThrows(AgentModel.ProviderException.class, () -> model.parseIntent(content));
        }
    }

    @Test
    void requiresConfiguredTransportAndModel() {
        assertFalse(model.isAvailable());
        assertThrows(AgentModel.ProviderException.class, () -> model.interpret("示例", null));
    }

    @Test
    void readsChatCompletionsResponseFromConfiguredEndpoint() throws IOException {
        var received = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (exchange) {
                received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = """
                        {"choices":[{"finish_reason":"stop","message":{"content":"{\\"action\\":\\"CREATE_PROJECT\\",\\"name\\":\\"演示\\",\\"visibility\\":\\"PRIVATE\\"}"}}]}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var mapper = JsonMapper.builder().build();
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            var settings = org.mockito.Mockito.mock(ModelSettings.class);
            org.mockito.Mockito.when(settings.enabled()).thenReturn(true);
            org.mockito.Mockito.when(settings.forCall("COMMAND")).thenReturn(
                    new ModelTarget("OPENAI", origin + "/chat/completions", "fixture-model", "test-only", 20));
            var adapter = new AgentModel(mapper, settings, new ModelTransport(mapper, origin));
            var intent = adapter.interpret("创建私有项目演示", null);
            assertEquals("演示", intent.name());
            org.mockito.Mockito.verify(settings).recordCall(org.mockito.Mockito.eq("COMMAND"), org.mockito.Mockito.eq("fixture-model"), org.mockito.Mockito.eq(true), org.mockito.Mockito.anyLong());
            assertEquals("PRIVATE", intent.visibility());
            assertEquals("fixture-model", JsonMapper.builder().build().readTree(received.get()).path("model").asText());
        } finally {
            server.stop(0);
        }
    }
}
