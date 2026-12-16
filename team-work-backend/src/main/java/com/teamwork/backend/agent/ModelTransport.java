package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Component
public class ModelTransport {
    private static final int COMPLETION_LIMIT = 65_536;
    private static final int MODEL_LIST_LIMIT = 1_048_576;
    private static final int MAX_PAGES = 10;

    private final ObjectMapper json;
    private final Set<String> allowedOrigins;

    public ModelTransport(ObjectMapper json) {
        this(json, System.getenv("TEAM_WORK_MODEL_ALLOWED_ORIGINS"));
    }

    @Autowired
    ModelTransport(ObjectMapper json, @Value("${TEAM_WORK_MODEL_ALLOWED_ORIGINS:}") String allowedOrigins) {
        this.json = json;
        this.allowedOrigins = allowedOrigins == null ? Set.of() : Arrays.stream(allowedOrigins.split(","))
                .filter(value -> !value.isBlank())
                .map(ModelOrigin::parse)
                .peek(origin -> {
                    if (!origin.path().isEmpty()) {
                        throw ModelOrigin.invalid();
                    }
                })
                .map(ModelOrigin::origin)
                .collect(Collectors.toUnmodifiableSet());
    }

    void validate(ModelTarget target) {
        Protocol protocol = protocol(target);
        ModelOrigin origin = config(target, protocol);
        withinTimeout(target, request -> origin.resolve(allowedOrigins));
    }

    List<String> models(ModelTarget target) {
        Protocol protocol = protocol(target);
        ModelOrigin origin = config(target, protocol);
        return withinTimeout(target, request -> {
            var addresses = origin.resolve(allowedOrigins);
            String base = base(origin, protocol);
            var models = new LinkedHashSet<String>();
            String cursor = "";
            for (int page = 0; page < MAX_PAGES; page++) {
                String query = cursor.isEmpty() ? "" : "?" + protocol.cursorParameter
                        + "=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
                JsonNode response = exchange(request, target, protocol, origin, addresses,
                        base + "/models" + query, null, MODEL_LIST_LIMIT);
                JsonNode values = response.path(protocol == Protocol.GEMINI ? "models" : "data");
                if (!values.isArray()) {
                    throw upstream();
                }
                for (JsonNode value : values) {
                    addModel(models, value, protocol);
                }
                cursor = switch (protocol) {
                    case OPENAI -> "";
                    case ANTHROPIC -> response.path("has_more").asBoolean()
                            ? requiredText(response.path("last_id")) : "";
                    case GEMINI -> response.path("nextPageToken").asText("");
                };
                if (cursor.isEmpty()) {
                    return List.copyOf(models);
                }
                if (cursor.length() > 2048) {
                    throw upstream();
                }
            }
            throw upstream();
        });
    }

    String complete(ModelTarget target, String instructions, String input, int maxTokens) {
        Protocol protocol = protocol(target);
        ModelOrigin origin = config(target, protocol);
        if (target.model() == null || target.model().isBlank() || maxTokens < 1) {
            throw ModelOrigin.invalid();
        }
        String model = target.model();
        String path = switch (protocol) {
            case OPENAI -> "/chat/completions";
            case ANTHROPIC -> "/messages";
            case GEMINI -> "/models/" + geminiModel(model) + ":generateContent";
        };
        Map<String, ?> payload = switch (protocol) {
            case OPENAI -> Map.of("model", model, "max_tokens", maxTokens,
                    "response_format", Map.of("type", "json_object"),
                    "messages", List.of(Map.of("role", "system", "content", instructions),
                            Map.of("role", "user", "content", input)));
            case ANTHROPIC -> Map.of("model", model, "max_tokens", maxTokens,
                    "system", instructions, "messages", List.of(Map.of("role", "user", "content", input)));
            case GEMINI -> Map.of("systemInstruction", geminiContent(instructions),
                    "contents", List.of(geminiContent(input)),
                    "generationConfig", Map.of("maxOutputTokens", maxTokens,
                            "responseMimeType", "application/json"));
        };
        return withinTimeout(target, request -> {
            var addresses = origin.resolve(allowedOrigins);
            JsonNode response = exchange(request, target, protocol, origin, addresses, base(origin, protocol)
                    + path, json.writeValueAsString(payload), COMPLETION_LIMIT);
            return content(response, protocol);
        });
    }

    private static Map<String, ?> geminiContent(String text) {
        return Map.of("parts", List.of(Map.of("text", text)));
    }

    static String geminiModel(String name) {
        String id = name.startsWith("models/") ? name.substring("models/".length()) : name;
        if (!id.matches("[A-Za-z0-9_-][A-Za-z0-9._-]*")) {
            throw ModelOrigin.invalid();
        }
        return id;
    }

    private static void addModel(Set<String> models, JsonNode value, Protocol protocol) {
        if (protocol == Protocol.GEMINI) {
            JsonNode methods = value.path("supportedGenerationMethods");
            if (methods.isArray() && !methods.valueStream().anyMatch(method ->
                    "generateContent".equals(method.asText()))) {
                return;
            }
        }
        JsonNode name = value.path(protocol == Protocol.GEMINI ? "name" : "id");
        String id = name.asText("");
        if (name.isTextual() && !id.isBlank() && id.length() <= 255) {
            models.add(id);
        }
    }

    private static String content(JsonNode response, Protocol protocol) {
        return switch (protocol) {
            case OPENAI -> {
                JsonNode choice = response.path("choices").path(0);
                requireFinish(choice.path("finish_reason"), "stop");
                yield requiredText(choice.path("message").path("content"));
            }
            case ANTHROPIC -> {
                requireFinish(response.path("stop_reason"), "end_turn");
                yield textBlocks(response.path("content"), true);
            }
            case GEMINI -> {
                JsonNode candidate = response.path("candidates").path(0);
                requireFinish(candidate.path("finishReason"), "STOP");
                yield textBlocks(candidate.path("content").path("parts"), false);
            }
        };
    }

    private static String textBlocks(JsonNode blocks, boolean anthropic) {
        if (!blocks.isArray()) {
            throw upstream();
        }
        var text = new StringBuilder();
        for (JsonNode block : blocks) {
            if (anthropic && !Set.of("text", "thinking", "redacted_thinking")
                    .contains(block.path("type").asText()) || block.has("functionCall")) {
                throw upstream();
            }
            if (anthropic && !"text".equals(block.path("type").asText())
                    || block.path("thought").asBoolean()) {
                continue;
            }
            JsonNode content = block.path("text");
            if (!content.isTextual()) {
                throw upstream();
            }
            text.append(content.asText());
        }
        if (text.toString().isBlank()) {
            throw upstream();
        }
        return text.toString();
    }

    private static void requireFinish(JsonNode reason, String expected) {
        if (!expected.equals(reason.asText())) {
            throw upstream();
        }
    }

    private static String requiredText(JsonNode text) {
        if (!text.isTextual() || text.asText().isBlank()) {
            throw upstream();
        }
        return text.asText();
    }

    private JsonNode exchange(AtomicReference<HttpUriRequestBase> active, ModelTarget target,
            Protocol protocol, ModelOrigin origin,
            InetAddress[] addresses, String endpoint, String body, int limit) throws Exception {
        Timeout timeout = Timeout.ofSeconds(target.timeoutSeconds());
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new PinnedDns(origin.uri().getHost(), addresses))
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(timeout).setSocketTimeout(timeout).build())
                .build();
        try (var client = HttpClients.custom().setConnectionManager(manager)
                .disableRedirectHandling().disableAutomaticRetries()
                .disableCookieManagement().disableAuthCaching().disableContentCompression().build()) {
            var request = new HttpUriRequestBase(body == null ? "GET" : "POST", URI.create(endpoint));
            request.setHeader("Accept", "application/json");
            if (body != null) {
                request.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
            }
            if (protocol == Protocol.ANTHROPIC) {
                request.setHeader("anthropic-version", "2023-06-01");
            }
            if (target.apiKey() != null && !target.apiKey().isBlank()) {
                String key = protocol == Protocol.OPENAI ? "Bearer " + target.apiKey() : target.apiKey();
                request.setHeader(protocol.keyHeader, key);
            }
            active.set(request);
            if (Thread.currentThread().isInterrupted()) {
                throw upstream();
            }
            return client.execute(request, response -> {
                if (response.getCode() != 200 || response.getEntity() == null) {
                    request.cancel();
                    throw upstream();
                }
                try (var stream = response.getEntity().getContent()) {
                    byte[] bytes = stream.readNBytes(limit + 1);
                    if (bytes.length > limit) {
                        request.cancel();
                        throw upstream();
                    }
                    return json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(bytes);
                } catch (Exception failure) {
                    request.cancel();
                    throw failure;
                }
            });
        }
    }

    private static <T> T withinTimeout(ModelTarget target, ModelCall<T> action) {
        var active = new AtomicReference<HttpUriRequestBase>();
        var task = new FutureTask<>(() -> action.run(active));
        Thread.startVirtualThread(task);
        try {
            return task.get(target.timeoutSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw upstream();
        } catch (TimeoutException failure) {
            throw upstream();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof ApiException apiFailure) {
                throw apiFailure;
            }
            throw upstream();
        } finally {
            if (task.cancel(true)) {
                HttpUriRequestBase request = active.get();
                if (request != null) {
                    request.cancel();
                }
            }
        }
    }

    @FunctionalInterface
    private interface ModelCall<T> {
        T run(AtomicReference<HttpUriRequestBase> request) throws Exception;
    }

    private static ModelOrigin config(ModelTarget target, Protocol protocol) {
        if (target.timeoutSeconds() < 1 || target.timeoutSeconds() > 120
                || target.apiKey() != null && target.apiKey().chars().anyMatch(value -> value < 32 || value > 126)) {
            throw ModelOrigin.invalid();
        }
        ModelOrigin origin = ModelOrigin.parse(target.baseUrl());
        if (protocol == Protocol.GEMINI && target.model() != null && !target.model().isBlank()) {
            geminiModel(target.model());
        }
        return origin;
    }

    private static String base(ModelOrigin origin, Protocol protocol) {
        String path = origin.path();
        String suffix = "/chat/completions";
        if (protocol == Protocol.OPENAI && path.endsWith(suffix)) {
            path = path.substring(0, path.length() - suffix.length());
        }
        return origin.origin() + path;
    }

    private static Protocol protocol(ModelTarget target) {
        try {
            return Protocol.valueOf(target.protocol().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw ModelOrigin.invalid();
        }
    }

    private static ApiException upstream() {
        return new ApiException(502, "模型服务不可用或返回了无效响应");
    }

    private enum Protocol {
        OPENAI("Authorization", ""), ANTHROPIC("x-api-key", "after_id"),
        GEMINI("x-goog-api-key", "pageToken");

        private final String keyHeader;
        private final String cursorParameter;

        Protocol(String keyHeader, String cursorParameter) {
            this.keyHeader = keyHeader;
            this.cursorParameter = cursorParameter;
        }
    }

    private record PinnedDns(String expectedHost, InetAddress[] addresses) implements DnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            if (!unbracketed(expectedHost).equalsIgnoreCase(unbracketed(host))) {
                throw new UnknownHostException();
            }
            return addresses.clone();
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }

        private static String unbracketed(String host) {
            return host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        }
    }
}
