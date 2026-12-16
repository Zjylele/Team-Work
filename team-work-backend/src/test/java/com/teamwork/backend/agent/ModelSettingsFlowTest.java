package com.teamwork.backend.agent;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "TEAM_WORK_MODEL_MASTER_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
@AutoConfigureMockMvc
@Transactional
class ModelSettingsFlowTest {
    private static final String BASE = "/api/agent/settings";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;

    @MockitoBean ModelTransport transport;

    @Test
    void teamCreatorControlsProvidersAndMembersOnlyReadTheirOwnCalls() throws Exception {
        var owner = register("modelsettingsowner");
        send(post("/api/team"), owner, Map.of("name", "模型配置测试")).andExpect(status().isOk());
        var invite = read(mvc.perform(get("/api/team").session(owner))).path("inviteCode").asText();
        var member = register("modelsettingsmember");
        send(post("/api/team/join"), member, Map.of("code", invite)).andExpect(status().isOk());

        var input = new HashMap<String, Object>(Map.of("name", "测试模型", "protocol", "OPENAI",
                "baseUrl", "http://127.0.0.1:11434/v1", "model", "test-model", "timeoutSeconds", 15,
                "enabled", true, "apiKey", "synthetic-test-key"));
        send(post(BASE + "/providers"), member, input).andExpect(status().isForbidden());
        send(post(BASE + "/providers"), owner, input).andExpect(status().isNoContent());
        var saved = read(mvc.perform(get(BASE).session(owner)).andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.providers[0].hasKey").value(true))
                .andExpect(jsonPath("$.providers[0].apiKey").doesNotExist()));
        long id = saved.path("providers").get(0).path("id").asLong();
        assertEquals(id, saved.path("bindings").path("DEFAULT").path("providerId").asLong());
        assertFalse(db.queryForObject("SELECT encrypted_key FROM agent_model_provider WHERE id=?",
                String.class, id).contains("synthetic-test-key"));

        input.put("id", id);
        input.put("apiKey", "");
        input.put("baseUrl", "http://127.0.0.1:11435/v1");
        send(post(BASE + "/providers"), owner, input).andExpect(status().isBadRequest());
        input.put("baseUrl", "http://127.0.0.1:11434/v1");
        when(transport.complete(argThat(target -> "synthetic-test-key".equals(target.apiKey())),
                anyString(), anyString(), anyInt())).thenReturn("{\"ok\":true}");
        send(post(BASE + "/test"), owner, input).andExpect(status().isOk());
        verify(transport).complete(argThat(target -> "synthetic-test-key".equals(target.apiKey())),
                anyString(), anyString(), anyInt());
        mvc.perform(get(BASE).session(owner)).andExpect(jsonPath("$.calls[0].success").value(true));
        mvc.perform(get(BASE).session(member)).andExpect(jsonPath("$.admin").value(false))
                .andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.providers").isEmpty())
                .andExpect(jsonPath("$.bindings").isEmpty()).andExpect(jsonPath("$.calls").isEmpty());
        mvc.perform(delete(BASE + "/providers/" + id).session(owner).with(csrf()))
                .andExpect(status().isConflict());
        send(put(BASE), owner, Map.of("enabled", false, "draftApproved", true, "draftExternal", false,
                "bindings", Map.of())).andExpect(status().isNoContent());
        mvc.perform(get(BASE).session(member)).andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.available").value(false));
        mvc.perform(delete(BASE + "/providers/" + id).session(owner).with(csrf()))
                .andExpect(status().isNoContent());
    }

    private MockHttpSession register(String username) throws Exception {
        return (MockHttpSession) send(post("/api/auth/register"), null,
                Map.of("username", username, "password", "test-password", "displayName", username))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    private ResultActions send(MockHttpServletRequestBuilder request, MockHttpSession session, Object body)
            throws Exception {
        if (session != null) {
            request.session(session);
        }
        return mvc.perform(request.with(csrf()).contentType("application/json").content(json.writeValueAsString(body)));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
}
