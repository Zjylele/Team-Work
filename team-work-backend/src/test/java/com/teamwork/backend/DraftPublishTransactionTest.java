package com.teamwork.backend;

import com.teamwork.backend.notice.WebhookChannel;
import com.teamwork.backend.project.ProjectService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "TEAM_WORK_DRAFT_APPROVED=false", "TEAM_WORK_DRAFT_EXTERNAL=false",
        "TEAMWORK_NOTIFICATION_WEBHOOK_URL=https://127.0.0.1/",
        "TEAMWORK_NOTIFICATION_WEBHOOK_SECRET=synthetic-test-signature-configuration"
})
@AutoConfigureMockMvc
@EnabledIfSystemProperty(named = "draft.publish.transaction.verify", matches = "true")
class DraftPublishTransactionTest {
    private static final String BASE = "/api/agent/drafts";
    private static final List<String> BUSINESS_TABLES = List.of(
            "project", "project_member", "stage", "task", "project_plan", "project_plan_task",
            "project_page", "notification", "notification_webhook_delivery");

    @DynamicPropertySource
    static void isolatedDatabase(DynamicPropertyRegistry registry) {
        String schema = "teamwork_agent_b_concurrency_" + UUID.randomUUID().toString().substring(0, 8);
        registry.add("spring.datasource.url", () -> "jdbc:mysql://localhost:3306/" + schema
                + "?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=utf8");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean(name = "draftExecutor") Executor worker;
    @MockitoSpyBean ProjectService projects;
    @MockitoSpyBean WebhookChannel webhook;

    @Test
    void rollsBackAfterFinalPageThenCommitsOnceAcrossConcurrentConfirmations() throws Exception {
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(worker).execute(any());
        doNothing().when(webhook).drain();

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        MockHttpSession owner = register("own" + suffix, "项目创建者");
        MockHttpSession assignee = register("mem" + suffix, "验证负责人");
        String invite = read(send(owner, "/api/team", Map.of("name", "事务测试-" + suffix))).path("inviteCode").asText();
        read(send(assignee, "/api/team/join", Map.of("code", invite)));
        long assigneeId = read(mvc.perform(get("/api/auth/me").session(assignee))).path("id").asLong();
        jdbc.update("INSERT INTO notification_webhook_preference(account_id) VALUES (?)", assigneeId);

        var created = read(mvc.perform(multipart(BASE).param("text", "项目名称：事务测试\n任务：验证任务")
                .param("synthetic", "true").session(owner).with(csrf())));
        String path = BASE + "/" + created.path("id").asText();
        int version = read(mvc.perform(get(path).session(owner))).path("version").asInt();
        var task = Map.of("id", "T-1", "title", "验证发布", "stage", "开发", "ownerId", assigneeId, "due", "2026-12-20");
        var plan = Map.of("id", "P-1", "type", "MILESTONE", "name", "检查验收",
                "end", "2026-12-20", "taskIds", List.of("T-1"));
        var data = Map.ofEntries(Map.entry("name", "发布事务-" + suffix), Map.entry("visibility", "PRIVATE"),
                Map.entry("templateId", 2), Map.entry("stages", List.of("开发", "复盘")), Map.entry("goal", "上线"),
                Map.entry("deliverables", "页面"), Map.entry("acceptance", "通过验收"), Map.entry("tasks", List.of(task)),
                Map.entry("plans", List.of(plan)), Map.entry("removed", List.of()), Map.entry("skipBrief", false));
        var saved = read(mvc.perform(put(path).session(owner).with(csrf()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("version", version, "data", data))))
                .andExpect(jsonPath("$.preview.blockers").isEmpty()));
        int confirmVersion = saved.path("version").asInt();

        var before = counts();
        var inject = new AtomicBoolean(true);
        doAnswer(call -> {
            Object page = call.callRealMethod();
            if (inject.getAndSet(false)) {
                for (int index = 0; index < BUSINESS_TABLES.size(); index++) {
                    assertTrue(count(BUSINESS_TABLES.get(index)) > before.get(index), BUSINESS_TABLES.get(index));
                }
                throw new IllegalStateException("synthetic rollback after all business writes");
            }
            return page;
        }).when(projects).createPage(any(), anyLong(), eq("项目执行计划书"), anyString());

        UUID key = UUID.randomUUID();
        send(owner, path + "/confirm", confirm(confirmVersion, key)).andExpect(status().isConflict());
        assertFalse(inject.get());
        assertEquals(before, counts());
        var failed = read(mvc.perform(get(path).session(owner)));
        assertEquals(confirmVersion, failed.path("version").asInt());
        assertEquals("EDITING", failed.path("status").asText());
        assertTrue(failed.path("receipt").isMissingNode() || failed.path("receipt").isNull());
        assertFalse(failed.path("message").asText().isBlank());

        var gate = new CountDownLatch(1);
        var ready = new CountDownLatch(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var contenders = List.of(key, key, UUID.randomUUID()).stream().map(requestId -> pool.submit(() -> {
                ready.countDown();
                assertTrue(gate.await(10, TimeUnit.SECONDS));
                return read(send(owner, path + "/confirm", confirm(confirmVersion, requestId))).path("receipt");
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            gate.countDown();
            JsonNode receipt = contenders.getFirst().get(30, TimeUnit.SECONDS);
            for (var contender : contenders) assertEquals(receipt, contender.get(30, TimeUnit.SECONDS));
            assertEquals(1, receipt.path("membersAdded").asInt());
            assertEquals(1, receipt.path("plansAdded").asInt());
            assertEquals(1, receipt.path("taskIds").size());
            assertEquals(2, receipt.path("documentIds").size());
            long projectId = receipt.path("projectId").asLong();
            long taskId = receipt.path("taskIds").get(0).asLong();
            long planId = receipt.path("planIds").get(0).asLong();
            mvc.perform(get("/api/workbench").session(assignee))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.openTasks.length()").value(1))
                    .andExpect(jsonPath("$.openTasks[0].id").value(taskId))
                    .andExpect(jsonPath("$.recentNotifications.length()").value(1))
                    .andExpect(jsonPath("$.recentNotifications[0].taskId").value(taskId));
            mvc.perform(get("/api/projects/" + projectId + "/planning").session(assignee))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].plan.id").value(planId))
                    .andExpect(jsonPath("$[0].taskIds[0]").value(taskId));
            mvc.perform(get("/api/projects/" + projectId + "/pages").session(assignee))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[1].content").value(saved.path("preview").path("planText").asText()));
        }

        assertEquals(List.of(1L, 1L, 5L, 1L, 1L, 1L, 2L, 1L, 1L),
                java.util.stream.IntStream.range(0, BUSINESS_TABLES.size())
                        .mapToObj(index -> count(BUSINESS_TABLES.get(index)) - before.get(index)).toList());
    }

    private List<Long> counts() {
        return BUSINESS_TABLES.stream().map(this::count).toList();
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private static Map<String, Object> confirm(int version, UUID key) {
        return Map.of("version", version, "requestId", key);
    }

    private MockHttpSession register(String username, String displayName) throws Exception {
        return (MockHttpSession) send(null, "/api/auth/register",
                Map.of("username", username, "password", "synthetic-password", "displayName", displayName))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private ResultActions send(MockHttpSession session, String path, Object body) throws Exception {
        var request = post(path).with(csrf()).contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(session == null ? request : request.session(session));
    }
}
