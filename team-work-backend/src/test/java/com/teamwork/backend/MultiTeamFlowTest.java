package com.teamwork.backend;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Exercise real commits in a separate test context, including competing sign-ups. */
@SpringBootTest(properties = "spring.application.name=multi-team-test")
@AutoConfigureMockMvc
class MultiTeamFlowTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    @Test
    void accountsCanChooseIndependentTeamsButNeverKeepTwoMemberships() throws Exception {
        var owner = register();
        var otherOwner = register();
        var person = register();
        read(person, "/api/team").andExpect(status().isNotFound());
        var first = create(owner);
        var second = create(otherOwner);
        assertNotEquals(first.id(), second.id());
        assertNotEquals(first.code(), second.code());
        join(person, first);
        send(person, "/api/team", Map.of("name", "重复创建")).andExpect(status().isConflict());
        send(person, "/api/team/join", Map.of("code", second.code())).andExpect(status().isConflict());
        read(otherOwner, "/api/team/members").andExpect(jsonPath("$", hasSize(1)));
        long project = project(owner, "PRIVATE");
        addToProject(owner, project, person);
        read(person, "/api/projects").andExpect(jsonPath("$", hasSize(1)));
        leave(person).andExpect(status().isNoContent());
        read(person, "/api/team").andExpect(status().isNotFound());
        read(person, "/api/team/members").andExpect(status().isForbidden());
        join(person, second);
        read(person, "/api/projects").andExpect(jsonPath("$", hasSize(0)));
        read(person, "/api/projects/" + project + "/tasks").andExpect(status().isNotFound());
        leave(person).andExpect(status().isNoContent());
        join(person, first);
        read(person, "/api/projects").andExpect(jsonPath("$", hasSize(0)));
        leave(person).andExpect(status().isNoContent());
        assertNotEquals(first.id(), create(person).id());
        read(owner, "/api/projects").andExpect(jsonPath("$", hasSize(1)));
    }

    @Test
    void transferRequiresExplicitAccessAndPreservesHistoryBeforeFormerOwnerLeaves() throws Exception {
        var owner = register();
        var next = register();
        var outsider = register();
        var team = create(owner);
        leave(owner).andExpect(status().isConflict());
        join(next, team);
        mvc.perform(post("/api/team/leave").session(next.session())).andExpect(status().isForbidden());
        mvc.perform(post("/api/team/transfer").session(owner.session())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"accountId\":" + next.id() + "}"))
                .andExpect(status().isForbidden());
        transfer(next, owner).andExpect(status().isForbidden());
        transfer(owner, owner).andExpect(status().isBadRequest());
        transfer(owner, outsider).andExpect(status().isBadRequest());
        var otherOwner = register();
        create(otherOwner);
        transfer(owner, otherOwner).andExpect(status().isBadRequest());
        long privateId = project(owner, "PRIVATE");
        long sharedId = project(owner, "SHARED");
        transfer(owner, next).andExpect(status().isConflict());
        read(owner, "/api/team").andExpect(jsonPath("$.role").value("CREATOR"));
        read(next, "/api/projects").andExpect(jsonPath("$", hasSize(1)));
        addToProject(owner, privateId, next);
        transfer(owner, next).andExpect(status().isOk()).andExpect(jsonPath("$.role").value("MEMBER"))
                .andExpect(jsonPath("$.inviteCode").value(nullValue()));
        var newTeam = asJson(read(next, "/api/team").andExpect(jsonPath("$.role").value("CREATOR")));
        assertNotEquals(team.code(), newTeam.path("inviteCode").asText());
        send(outsider, "/api/team/join", Map.of("code", team.code())).andExpect(status().isBadRequest());
        send(owner, "/api/team/invite", Map.of()).andExpect(status().isForbidden());
        assertEquals(owner.id(), scalar("SELECT created_by FROM team WHERE id=?", team.id()));
        assertEquals(next.id(), scalar("SELECT owner_id FROM team WHERE id=?", team.id()));
        for (long projectId : List.of(privateId, sharedId)) {
            assertEquals(next.id(), scalar("SELECT owner_id FROM project WHERE id=?", projectId));
        }
        leave(next).andExpect(status().isConflict());
        leave(owner).andExpect(status().isNoContent());
        read(next, "/api/team/members").andExpect(jsonPath("$", hasSize(1)));
        read(next, "/api/projects").andExpect(jsonPath("$", hasSize(2)));
        join(owner, new Team(team.id(), newTeam.path("inviteCode").asText()));
        read(owner, "/api/projects").andExpect(jsonPath("$", hasSize(1)));
    }

    @Test
    void staleTeamHeadersCannotActOnTheNewTeam() throws Exception {
        var firstOwner = register();
        var member = register();
        var successor = register();
        var first = create(firstOwner);
        join(member, first);
        mvc.perform(post("/api/team/leave").header("X-Team-Id", first.id())
                        .session(member.session()).with(csrf())).andExpect(status().isNoContent());
        var current = create(member);
        join(successor, current);
        for (String path : List.of("/api/team/invite", "/api/team/transfer", "/api/team/leave")) {
            mvc.perform(post(path).session(member.session()).with(csrf()).header("X-Team-Id", first.id())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"accountId\":" + successor.id() + "}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString("当前团队已变化")));
        }
        read(member, "/api/team").andExpect(jsonPath("$.inviteCode").value(current.code()));
        transfer(member, successor).andExpect(status().isOk());
        mvc.perform(post("/api/team/leave").header("X-Team-Id", first.id())
                        .session(member.session()).with(csrf())).andExpect(status().isConflict());
        read(member, "/api/team").andExpect(jsonPath("$.id").value(current.id()));
    }

    @Test
    void activeResponsibilitiesMustBeHandedOverBeforeLeaving() throws Exception {
        var owner = register();
        var member = register();
        var team = create(owner);
        join(member, team);
        long projectId = project(owner, "SHARED");
        String path = "/api/projects/" + projectId;
        long stageId = asJson(send(owner, path + "/stages", Map.of("name", "测试"))).path("id").asLong();
        long taskId = asJson(send(owner, path + "/tasks",
                Map.of("title", "工作项", "assigneeId", member.id(), "stageId", stageId))).path("id").asLong();
        leave(member).andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString("未完成的任务")));
        send(member, "/api/tasks/" + taskId + "/start", Map.of()).andExpect(status().isOk());
        send(member, "/api/tasks/" + taskId + "/complete", Map.of()).andExpect(status().isOk());
        configureApprover(owner, path, member);
        leave(member).andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString("项目审批人")));
        long reviewTask = asJson(send(owner, path + "/tasks",
                Map.of("title", "验收", "assigneeId", owner.id(), "stageId", stageId))).path("id").asLong();
        String taskPath = "/api/tasks/" + reviewTask;
        send(owner, taskPath + "/start", Map.of()).andExpect(status().isOk());
        send(owner, taskPath + "/complete", Map.of()).andExpect(status().isOk());
        configureApprover(owner, path, owner);
        leave(member).andExpect(status().isConflict()).andExpect(jsonPath("$.message", containsString("待处理的审批")));
        long approvalId = asJson(read(member, taskPath + "/approvals")).get(0).path("id").asLong();
        send(member, taskPath + "/approvals/" + approvalId + "/decision", Map.of("approved", true))
                .andExpect(status().isOk());
        leave(member).andExpect(status().isNoContent());
        assertEquals(member.id(), scalar("SELECT assignee_id FROM task WHERE id=?", taskId));
        assertEquals(member.id(), scalar("SELECT approver_id FROM approval_instance WHERE task_id=?", reviewTask));
    }

    @Test
    void concurrentCreateAndJoinHaveOneWinnerAndNeverOrphanATeam() throws Exception {
        var owner = register();
        var member = register();
        var existing = create(owner);
        var results = race(
                () -> send(member, "/api/team", Map.of("name", "并发创建")),
                () -> send(member, "/api/team/join", Map.of("code", existing.code())));
        assertEquals(List.of(200, 409), results);
        assertEquals(1, scalar("SELECT COUNT(*) FROM team_member WHERE account_id=?", member.id()));
        assertEquals(0, scalar("""
                SELECT COUNT(*) FROM team t LEFT JOIN team_member m
                  ON m.team_id=t.id AND m.account_id=t.created_by AND m.role='CREATOR'
                WHERE t.created_by=? AND m.id IS NULL
                """, member.id()));
    }

    @Test
    void transferAndSuccessorLeavingCannotOrphanATeam() throws Exception {
        var owner = register();
        var successor = register();
        var team = create(owner);
        join(successor, team);
        var results = race(() -> transfer(owner, successor), () -> leave(successor));
        assertTrue(results.equals(List.of(200, 409)) || results.equals(List.of(204, 400)), results.toString());
        assertEquals(1, scalar("SELECT COUNT(*) FROM team_member WHERE team_id=? AND role='CREATOR'", team.id()));
        assertEquals(results.contains(200) ? successor.id() : owner.id(), scalar("""
                SELECT t.owner_id FROM team t JOIN team_member m
                  ON t.id=m.team_id AND t.owner_id=m.account_id AND m.role='CREATOR'
                WHERE t.id=?
                """, team.id()));
    }

    private List<Integer> race(Callable<ResultActions> first, Callable<ResultActions> second) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return first.call().andReturn().getResponse().getStatus();
            });
            var b = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return second.call().andReturn().getResponse().getStatus();
            });
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)).stream().sorted().toList();
        }
    }

    private User register() throws Exception {
        String username = "multi" + UUID.randomUUID().toString().substring(0, 8);
        var result = mvc.perform(post("/api/auth/register").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "displayName", username, "password", "password1"))))
                .andExpect(status().isOk()).andReturn();
        return new User(json.readTree(result.getResponse().getContentAsByteArray()).path("id").asLong(),
                (MockHttpSession) result.getRequest().getSession());
    }

    private Team create(User owner) throws Exception {
        var team = asJson(send(owner, "/api/team", Map.of("name", "并行团队")));
        return new Team(team.path("id").asLong(), team.path("inviteCode").asText());
    }

    private long project(User user, String visibility) throws Exception {
        return asJson(send(user, "/api/projects", Map.of("name", visibility, "visibility", visibility)))
                .path("id").asLong();
    }

    private void addToProject(User owner, long projectId, User member) throws Exception {
        mvc.perform(put("/api/projects/" + projectId + "/members/" + member.id()).session(owner.session())
                .with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"MEMBER\"}"))
                .andExpect(status().isOk());
    }

    private void configureApprover(User owner, String projectPath, User member) throws Exception {
        mvc.perform(put(projectPath + "/workflow").session(owner.session()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                                "approverId", member.id(), "assignmentReminder", true,
                                "statusReminder", true, "dueReminder", false))))
                .andExpect(status().isOk());
    }

    private void join(User user, Team team) throws Exception {
        send(user, "/api/team/join", Map.of("code", team.code())).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(team.id())).andExpect(jsonPath("$.role").value("MEMBER"));
    }

    private ResultActions leave(User user) throws Exception {
        return mvc.perform(post("/api/team/leave").session(user.session()).with(csrf()));
    }

    private ResultActions transfer(User from, User to) throws Exception {
        return send(from, "/api/team/transfer", Map.of("accountId", to.id()));
    }

    private ResultActions send(User user, String path, Map<String, ?> body) throws Exception {
        return mvc.perform(post(path).session(user.session()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
    }

    private ResultActions read(User user, String path) throws Exception {
        return mvc.perform(get(path).session(user.session()));
    }

    private JsonNode asJson(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private long scalar(String sql, Long argument) {
        return db.queryForObject(sql, Long.class, argument);
    }

    private record User(long id, MockHttpSession session) {}
    private record Team(long id, String code) {}
}
