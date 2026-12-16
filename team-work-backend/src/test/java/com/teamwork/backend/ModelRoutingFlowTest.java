package com.teamwork.backend;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.Executor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ModelRoutingFlowTest {
    private static final String SETTINGS="/api/agent/settings";
    private static final ObjectMapper JSON=new ObjectMapper();
    private static HttpServer server;
    private static String origin;
    @Autowired MockMvc mvc;
    @MockitoBean(name="draftExecutor") Executor worker;
    MockHttpSession session;

    @DynamicPropertySource static void fixture(DynamicPropertyRegistry properties) throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        origin="http://127.0.0.1:"+server.getAddress().getPort();
        properties.add("TEAM_WORK_MODEL_ALLOWED_ORIGINS",()->origin);
        properties.add("TEAM_WORK_MODEL_MASTER_KEY",()->Base64.getEncoder().encodeToString(new byte[32]));
        server.createContext("/v1/chat/completions",exchange->{
            try(exchange) {
                var request=JSON.readTree(exchange.getRequestBody());
                String model=request.path("model").asText();
                if(!"Bearer synthetic-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401,-1);
                    return;
                }
                Object answer=switch(model) {
                    case "command-model" -> Map.of("action","CREATE_PROJECT","name","指令验收","visibility","PRIVATE");
                    case "document-model" -> Map.of("name","材料验收","stages",List.of("开发"),"plans",List.of(),
                            "tasks",List.of(Map.of("title","验证首页","stage","开发","evidence","验证首页")));
                    default -> Map.of();
                };
                byte[] body=JSON.writeValueAsBytes(Map.of("choices",List.of(Map.of("finish_reason","stop",
                        "message",Map.of("role","assistant","content",JSON.writeValueAsString(answer))))));
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
    }
    @AfterAll static void stop() { if(server!=null) server.stop(0); }

    @Test void switchesScenesWithoutRestartAndPausesWritesButKeepsReceipts() throws Exception {
        doAnswer(call->{call.<Runnable>getArgument(0).run();return null;}).when(worker).execute(any());
        session=(MockHttpSession)send("/api/auth/register",Map.of("username","routingtest","displayName","验收",
                "password","synthetic-only")).andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        send("/api/team",Map.of("name","合成验收")).andExpect(status().isOk());
        send(SETTINGS+"/providers",Map.of("name","合成服务","protocol","OPENAI","baseUrl",origin+"/v1",
                "model","command-model","apiKey","synthetic-only","clearKey",false,"enabled",true,"timeoutSeconds",20))
                .andExpect(status().is2xxSuccessful());
        JsonNode state=read(mvc.perform(get(SETTINGS).session(session)));
        assertFalse(state.toString().contains("synthetic-only"));
        long provider=state.path("providers").path(0).path("id").asLong();
        var bindings=Map.of("DEFAULT",Map.of("providerId",provider,"model","command-model"),
                "DOCUMENT",Map.of("providerId",provider,"model","document-model"));
        configure(true,bindings);
        UUID run=UUID.randomUUID();
        var receipt=read(send("/api/agent/runs",command(run)));
        assertEquals("DONE",receipt.path("status").asText());
        var draft=read(mvc.perform(multipart("/api/agent/drafts").session(session).with(csrf())
                .param("text","验证首页").param("synthetic","true")));
        assertEquals("材料验收",draft.path("data").path("name").asText());
        var calls=read(mvc.perform(get(SETTINGS).session(session))).path("calls");
        assertTrue(calls.toString().contains("command-model"));
        assertTrue(calls.toString().contains("document-model"));
        configure(false,bindings);
        send("/api/agent/runs",command(UUID.randomUUID())).andExpect(status().isForbidden());
        mvc.perform(multipart("/api/agent/drafts").session(session).with(csrf()).param("text","验证首页"))
                .andExpect(status().isForbidden());
        assertEquals("DONE",read(mvc.perform(get("/api/agent/runs/"+run).session(session))).path("status").asText());
    }

    private Map<String,Object> command(UUID id) {
        return Map.of("requestId",id,"message","创建私有项目指令验收","timeZone","Asia/Shanghai");
    }
    private void configure(boolean enabled,Object bindings) throws Exception {
        mvc.perform(put(SETTINGS).session(session).with(csrf()).contentType("application/json")
                .content(JSON.writeValueAsBytes(Map.of("enabled",enabled,"bindings",bindings,
                        "draftApproved",true,"draftExternal",true)))).andExpect(status().is2xxSuccessful());
    }
    private ResultActions send(String path,Object data) throws Exception {
        var request=post(path).with(csrf()).contentType("application/json").content(JSON.writeValueAsBytes(data));
        return mvc.perform(session==null?request:request.session(session));
    }
    private JsonNode read(ResultActions result) throws Exception {
        return JSON.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }
}
