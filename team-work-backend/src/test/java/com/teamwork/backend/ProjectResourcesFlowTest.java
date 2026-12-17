package com.teamwork.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.api.function.Executable;
import com.teamwork.backend.notice.WebhookChannel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ProjectResourcesFlowTest {
    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void createsProjectWithItsBriefAndContinuesThroughFirstTask() throws Exception {
        MockHttpSession owner = register("onboardingowner");
        MockHttpSession teammate = register("onboardingteammate");
        postJson(owner, "/api/team", "{\"name\":\"Graduation team\"}").andExpect(status().isOk());
        String invite = id(mvc.perform(get("/api/team").session(owner)), "$.inviteCode");
        postJson(teammate, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        String teammateId = id(mvc.perform(get("/api/auth/me").session(teammate)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", """
                {"name":"Graduation project","visibility":"PRIVATE",
                 "brief":{"goal":"See project progress","deliverable":"Task board","acceptance":"A member can finish a task"}}
                """), "$.id");

        mvc.perform(get(project + "/pages").session(teammate)).andExpect(status().isNotFound());
        mvc.perform(put(project + "/members/" + teammateId).session(owner).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"MEMBER\"}")).andExpect(status().isOk());
        mvc.perform(get(project + "/pages").session(teammate)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("立项说明"))
                .andExpect(jsonPath("$[0].content").value("""
                        项目目标
                        See project progress

                        本期交付物
                        Task board

                        验收条件
                        A member can finish a task
                        """.stripTrailing()));
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"需求确认\"}"), "$.id");
        String task = createTask(owner, project, stage, teammateId, "Walk through the project flow");
        postJson(teammate, "/api/tasks/" + task + "/start", "{}").andExpect(status().isOk());
        postJson(teammate, "/api/tasks/" + task + "/complete", "{}").andExpect(status().isOk());
        mvc.perform(get(project + "/tasks").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("DONE"));
    }

    @Test
    void rejectsAnIncompleteBriefAndStillAcceptsTheLegacyRequest() throws Exception {
        MockHttpSession owner = register("onboardingvalidation");
        postJson(owner, "/api/team", "{\"name\":\"Brief validation\"}").andExpect(status().isOk());
        postJson(owner, "/api/projects", """
                {"name":"Incomplete project","brief":{"goal":"   ","deliverable":"Board","acceptance":"Demo"}}
                """).andExpect(status().isBadRequest());
        mvc.perform(get("/api/projects").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Legacy project\"}"), "$.id");
        mvc.perform(get(project + "/pages").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void tracksOnlyOwnTimeAndPreservesScheduleSnapshot() throws Exception {
        MockHttpSession owner = register("resourceowner");
        MockHttpSession peer = register("resourcepeer");
        postJson(owner, "/api/team", "{\"name\":\"Resources\"}").andExpect(status().isOk());
        String invite = id(mvc.perform(get("/api/team").session(owner)), "$.inviteCode");
        postJson(peer, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Resources\"}"), "$.id");
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Dev\"}"), "$.id");
        String task = "/api/tasks/" + createTask(owner, project, stage, ownerId, "First");
        String entries = task + "/time-entries";
        postJson(owner, entries, "{\"workDate\":\"2025-01-06\",\"minutes\":0}").andExpect(status().isBadRequest());
        String entry = id(postJson(owner, entries, "{\"workDate\":\"2025-01-06\",\"minutes\":45,\"note\":\"Build\"}")
                .andExpect(status().isCreated()), "$.id");
        mvc.perform(delete(entries + "/" + entry).session(peer).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(get(project + "/capacity").param("from","2025-01-06").param("to","2025-01-06").session(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].loggedMinutes").value(45))
                .andExpect(jsonPath("$[0].capacityMinutes").value(480));
        mvc.perform(patch(task).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"startDate\":\"2025-01-06\",\"dueDate\":\"2025-01-07\"}")).andExpect(status().isOk());
        String plan = task + "/planned-minutes";
        mvc.perform(put(plan).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedMinutes\":-1}")).andExpect(status().isBadRequest());
        mvc.perform(put(plan).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedMinutes\":90}")).andExpect(status().isOk());
        mvc.perform(get(plan).session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.plannedMinutes").value(90));
        mvc.perform(get(project + "/capacity").param("from","2025-01-06").param("to","2025-01-06").session(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].plannedMinutes").value(90))
                .andExpect(jsonPath("$[0].loggedMinutes").value(45));
        mvc.perform(put(plan).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"plannedMinutes\":null}")).andExpect(status().isOk());
        mvc.perform(get(project + "/capacity").param("from","2025-01-06").param("to","2025-01-06").session(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].plannedMinutes").value(0));
        String baselines = project + "/baselines";
        postJson(peer, baselines, "{\"name\":\"Initial\"}").andExpect(status().isForbidden());
        String baseline = id(postJson(owner, baselines, "{\"name\":\"Initial\"}").andExpect(status().isCreated()), "$.id");
        mvc.perform(patch(task).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"dueDate\":\"2025-01-08\"}")).andExpect(status().isOk());
        mvc.perform(get(baselines + "/" + baseline).session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].dueDate").value("2025-01-07"));
        mvc.perform(get("/api/notifications/channels").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookEnabled").value(false));
    }

    @Test
    @ResourceLock(Resources.TIME_ZONE)
    void taskActivityCommentsAndNotificationsUseTeamTimeOnUtcServer() throws Exception {
        MockHttpSession lead = register("clocklead");
        MockHttpSession member = register("clockmember");
        String invite = id(postJson(lead, "/api/team", "{\"name\":\"Clock team\"}"), "$.inviteCode");
        postJson(member, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        String memberId = id(mvc.perform(get("/api/auth/me").session(member)), "$.id");
        String project = "/api/projects/" + id(postJson(lead, "/api/projects", "{\"name\":\"Clock\"}"), "$.id");
        String stage = id(postJson(lead, project + "/stages", "{\"name\":\"Dev\"}"), "$.id");
        ZoneId teamZone = ZoneId.of(id(mvc.perform(get("/api/team/calendar-context").session(lead)), "$.zoneId"));

        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            // Activity uses DATETIME (whole seconds), comments/notifications DATETIME(3).
            LocalDateTime earliest = LocalDateTime.now(teamZone).minusSeconds(1);
            String task = "/api/tasks/" + createTask(lead, project, stage, memberId, "Clock test");
            postJson(member, task + "/start", "{}").andExpect(status().isOk());
            postJson(member, task + "/comments", "{\"content\":\"Started\"}").andExpect(status().isOk());

            String created = id(mvc.perform(get(task).session(lead)), "$.createdAt");
            String activity = id(mvc.perform(get(task + "/activity").session(lead)), "$[0].createdAt");
            String comment = id(mvc.perform(get(task + "/comments").session(lead)), "$[0].createdAt");
            ResultActions notices = mvc.perform(get("/api/notifications").session(lead))
                    .andExpect(jsonPath("$[0].type").value("TASK_COMMENTED"))
                    .andExpect(jsonPath("$[1].type").value("TASK_STARTED"));
            String commented = id(notices, "$[0].createdAt");
            String started = id(notices, "$[1].createdAt");
            LocalDateTime latest = LocalDateTime.now(teamZone).plusSeconds(1);
            assertAll(Map.of("task", created, "activity", activity, "comment", comment,
                    "comment notice", commented, "start notice", started).entrySet().stream().<Executable>map(event -> () -> {
                LocalDateTime timestamp = LocalDateTime.parse(event.getValue());
                assertTrue(!timestamp.isBefore(earliest) && !timestamp.isAfter(latest),
                        () -> event + " outside team time " + earliest + " – " + latest);
            }));
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test
    void capacityKeepsHistoricalWorkWithoutGivingFormerMembersCapacityOrCountingRejoinsTwice() throws Exception {
        MockHttpSession lead = register("capacitylead");
        MockHttpSession member = register("capacitymember");
        String invite = id(postJson(lead, "/api/team", "{\"name\":\"Capacity team\"}"), "$.inviteCode");
        String join = "{\"code\":\"%s\"}".formatted(invite);
        postJson(member, "/api/team/join", join).andExpect(status().isOk());
        String leadId = id(mvc.perform(get("/api/auth/me").session(lead)), "$.id");
        String memberId = id(mvc.perform(get("/api/auth/me").session(member)), "$.id");
        String project = "/api/projects/" + id(postJson(lead, "/api/projects", "{\"name\":\"Work\"}"), "$.id");
        String stage = id(postJson(lead, project + "/stages", "{\"name\":\"Dev\"}"), "$.id");
        String entries = "/api/tasks/" + createTask(lead, project, stage, leadId, "Build") + "/time-entries";
        postJson(lead, entries, "{\"workDate\":\"2025-01-06\",\"minutes\":45}").andExpect(status().isCreated());
        postJson(member, entries, "{\"workDate\":\"2025-01-06\",\"minutes\":75}").andExpect(status().isCreated());
        postJson(member, entries, "{\"workDate\":\"2025-01-07\",\"minutes\":30}").andExpect(status().isCreated());
        String other = "/api/projects/" + id(postJson(lead, "/api/projects", "{\"name\":\"Other\"}"), "$.id");
        String otherStage = id(postJson(lead, other + "/stages", "{\"name\":\"Dev\"}"), "$.id");
        String otherEntries = "/api/tasks/" + createTask(lead, other, otherStage, leadId, "Other") + "/time-entries";
        postJson(member, otherEntries, "{\"workDate\":\"2025-01-06\",\"minutes\":90}").andExpect(status().isCreated());

        String query = project + "/capacity?from=2025-01-06&to=2025-01-06";
        mvc.perform(get(query).session(lead)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].loggedMinutes").value(75))
                .andExpect(jsonPath("$[1].capacityMinutes").value(480));

        mvc.perform(post("/api/team/leave").session(member).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(get(query).session(lead)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].loggedMinutes").value(45))
                .andExpect(jsonPath("$[0].capacityMinutes").value(480))
                .andExpect(jsonPath("$[1].accountId").value(Integer.parseInt(memberId)))
                .andExpect(jsonPath("$[1].loggedMinutes").value(75))
                .andExpect(jsonPath("$[1].capacityMinutes").value(0))
                .andExpect(jsonPath("$[1].activeContributor").value(false));
        mvc.perform(get(project + "/capacity?from=2025-01-08&to=2025-01-08").session(lead))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));

        postJson(member, "/api/team/join", join).andExpect(status().isOk());
        mvc.perform(get(query).session(lead)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].loggedMinutes").value(75))
                .andExpect(jsonPath("$[1].capacityMinutes").value(480))
                .andExpect(jsonPath("$[1].activeContributor").value(true));
    }

    @Test
    void retriesFailedWebhookWithSameEventIdAndStopsAfterSuccess() throws Exception {
        MockHttpSession session = register("resourcewebhook");
        postJson(session, "/api/team", "{\"name\":\"Webhook team\"}").andExpect(status().isOk());
        long accountId = Long.parseLong(id(mvc.perform(get("/api/auth/me").session(session)), "$.id"));
        jdbc.update("INSERT INTO notification_webhook_preference (account_id) VALUES (?)", accountId);
        jdbc.update("""
                INSERT INTO notification_webhook_delivery (id,account_id,membership_id)
                SELECT ?,account_id,id FROM team_member WHERE account_id=?
                """, "8e22b50b-18c1-47ba-be88-843febad320a", accountId);
        var seen = new java.util.ArrayList<String>();
        var channel = new WebhookChannel(jdbc, null, "https://example.invalid/hooks", "x".repeat(32)) {
            @Override protected boolean send(String id) {
                seen.add(id);
                return seen.size() >= 2;
            }
        };
        channel.drain();
        channel.drain();
        assertEquals(1, seen.size());
        jdbc.update("UPDATE notification_webhook_delivery SET next_attempt=CURRENT_TIMESTAMP WHERE account_id=?", accountId);
        channel.drain();
        assertEquals(2, seen.size());
        assertEquals(seen.get(0), seen.get(1));
        assertEquals("DELIVERED", jdbc.queryForObject(
                "SELECT status FROM notification_webhook_delivery WHERE account_id=?", String.class, accountId));
    }

    @Test
    void leavingTeamCancelsPendingWebhookAndNewTeamStartsWithNoOptIn() throws Exception {
        MockHttpSession lead = register("webhooklead");
        MockHttpSession member = register("webhookmember");
        String invite = id(postJson(lead, "/api/team", "{\"name\":\"Old team\"}"), "$.inviteCode");
        postJson(member, "/api/team/join", "{\"code\":\"" + invite + "\"}").andExpect(status().isOk());
        long accountId = Long.parseLong(id(mvc.perform(get("/api/auth/me").session(member)), "$.id"));
        jdbc.update("INSERT INTO notification_webhook_preference(account_id) VALUES(?)", accountId);
        jdbc.update("""
                INSERT INTO notification_webhook_delivery(id,account_id,membership_id)
                SELECT '4d88d4a0-54ab-4e17-aac1-af6b22bbcc87',account_id,id FROM team_member WHERE account_id=?
                """, accountId);

        mvc.perform(post("/api/team/leave").session(member).with(csrf())).andExpect(status().isNoContent());
        postJson(member, "/api/team", "{\"name\":\"New team\"}").andExpect(status().isOk());
        mvc.perform(get("/api/notifications/channels").session(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookEnabled").value(false));
        assertEquals("CANCELLED", jdbc.queryForObject("""
                SELECT status FROM notification_webhook_delivery WHERE account_id=?
                """, String.class, accountId));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM notification_webhook_preference WHERE account_id=?
                """, Integer.class, accountId));
    }

    private String createTask(MockHttpSession session, String url, String stage, String assignee, String title) throws Exception {
        return id(postJson(session, url + "/tasks", """
                {"title":"%s","stageId":%s,"assigneeId":%s}
                """.formatted(title, stage, assignee)), "$.id");
    }

    private MockHttpSession register(String username) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/register").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"%s","password":"password1","displayName":"测试用户"}
                                """.formatted(username)))
                .andExpect(status().isOk()).andReturn().getRequest().getSession();
    }

    private ResultActions postJson(MockHttpSession session, String path, String json) throws Exception {
        return mvc.perform(post(path).session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private String id(ResultActions result, String path) throws Exception {
        return com.jayway.jsonpath.JsonPath.read(
                result.andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString(), path).toString();
    }
}
