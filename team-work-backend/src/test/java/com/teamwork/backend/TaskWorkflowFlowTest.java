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
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class TaskWorkflowFlowTest {
    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private com.teamwork.backend.task.TaskAutomationDelivery delivery;

    @Test
    void enforcesReviewAndDeduplicatesDecisionsAndReminders() throws Exception {
        var owner = register("p3workflowowner");
        var member = register("p3workflowassignee");
        postJson(owner, "/api/team", "{\"name\":\"P3 Review\"}").andExpect(status().isOk());
        String invite = id(mvc.perform(get("/api/team").session(owner)), "$.inviteCode");
        postJson(member, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        String assignee = id(mvc.perform(get("/api/auth/me").session(member)), "$.id");
        String approver = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Review project\"}"), "$.id");
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Development\"}"), "$.id");
        String config = """
                {"approverId":%s,"assignmentReminder":true,"statusReminder":true,"dueReminder":true}
                """.formatted(approver);
        mvc.perform(put(project + "/workflow").session(member).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(config))
                .andExpect(status().isForbidden());
        mvc.perform(put(project + "/workflow").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(config))
                .andExpect(status().isOk());
        String taskId = id(postJson(owner, project + "/tasks", """
                {"title":"Review task","stageId":%s,"assigneeId":%s,"dueDate":"2020-01-01"}
                """.formatted(stage, assignee)), "$.id");
        String task = "/api/tasks/" + taskId;
        postJson(member, task + "/start", "{}").andExpect(status().isOk());
        mvc.perform(put(task + "/status").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"DONE\"}")).andExpect(status().isConflict());
        postJson(member, task + "/complete", "{}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVIEW"));
        postJson(member, task + "/complete", "{}").andExpect(status().isConflict());
        var history = mvc.perform(get(task + "/approvals").session(member)).andExpect(jsonPath("$", hasSize(1)));
        String approval = id(history, "$[0].id");
        String decision = task + "/approvals/" + approval + "/decision";
        postJson(member, decision, "{\"approved\":true}").andExpect(status().isForbidden());

        delivery.enqueueDueReminders();
        delivery.enqueueDueReminders();
        delivery.deliver();
        delivery.deliver();
        org.junit.jupiter.api.Assertions.assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE task_id=? AND type='TASK_DUE_REMINDER'", Integer.class, taskId));
        org.junit.jupiter.api.Assertions.assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE task_id=? AND type='TASK_REVIEW_REQUESTED'", Integer.class, taskId));

        postJson(owner, decision, "{\"approved\":false,\"comment\":\"Try again\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DOING"));
        postJson(member, task + "/complete", "{}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVIEW"));
        String next = id(mvc.perform(get(task + "/approvals").session(owner)).andExpect(jsonPath("$", hasSize(2))), "$[0].id");
        var approve = task + "/approvals/" + next + "/decision";
        postJson(owner, approve, "{\"approved\":true}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"));
        postJson(owner, approve, "{\"approved\":true}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"));
        postJson(owner, approve, "{\"approved\":false}").andExpect(status().isConflict());
        org.junit.jupiter.api.Assertions.assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM approval_decision d JOIN approval_instance a ON a.id=d.approval_id WHERE a.task_id=?
                """, Integer.class, taskId));
    }

    @Test
    void reassigningBackToSameReviewerSendsOneFreshReminderPerTransfer() throws Exception {
        var owner = register("reviewtransferowner");
        var reviewer = register("reviewtransferreviewer");
        var member = register("reviewtransfermember");
        String invite = id(postJson(owner, "/api/team", "{\"name\":\"Transfers\"}"), "$.inviteCode");
        for (var user : java.util.List.of(reviewer, member)) {
            postJson(user, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        }
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String reviewerId = id(mvc.perform(get("/api/auth/me").session(reviewer)), "$.id");
        String memberId = id(mvc.perform(get("/api/auth/me").session(member)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Reviews\"}"), "$.id");
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Delivery\"}"), "$.id");
        configureReviewer(owner, project, ownerId);
        String task = "/api/tasks/" + id(postJson(owner, project + "/tasks", """
                {"title":"Review me","stageId":%s,"assigneeId":%s}
                """.formatted(stage, memberId)), "$.id");
        postJson(member, task + "/start", "{}").andExpect(status().isOk());
        postJson(member, task + "/complete", "{}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVIEW"));
        String transfer = task + "/approvals/" + id(mvc.perform(get(task + "/approvals").session(owner)), "$[0].id") + "/reassign";

        configureReviewer(owner, project, reviewerId);
        postJson(owner, transfer, "{}").andExpect(status().isOk());
        delivery.deliver();
        mvc.perform(get("/api/notifications").session(reviewer)).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1))).andExpect(jsonPath("$[0].read").value(false));
        postJson(reviewer, "/api/notifications/read-all", "{}").andExpect(status().isOk());

        for (var next : java.util.List.of(ownerId, reviewerId)) {
            configureReviewer(owner, project, next);
            postJson(owner, transfer, "{}").andExpect(status().isOk());
            postJson(owner, transfer, "{}").andExpect(status().isOk()); // same assignment is a no-op
            delivery.deliver();
            delivery.deliver();
        }
        mvc.perform(get(task + "/approvals").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].approverId").value(Long.valueOf(reviewerId)))
                .andExpect(jsonPath("$[0].status").value("PENDING"));
        mvc.perform(get(task + "/activity").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.action=='APPROVAL_REASSIGNED')]", hasSize(3)));
        mvc.perform(get("/api/notifications").session(reviewer)).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].type").value("TASK_REVIEW_REQUESTED"))
                .andExpect(jsonPath("$[0].read").value(false)).andExpect(jsonPath("$[1].read").value(true));
    }

    @Test
    void creatingInDoneWithApprovalEnabledIsRejectedWithoutResidualTaskOrNotification() throws Exception {
        var owner = register("initialdoneowner");
        var member = register("initialdoneassignee");
        String invite = id(postJson(owner, "/api/team", "{\"name\":\"Initial status\"}"), "$.inviteCode");
        postJson(member, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String memberId = id(mvc.perform(get("/api/auth/me").session(member)), "$.id");
        String projectId = id(postJson(owner, "/api/projects", "{\"name\":\"Initial status\"}"), "$.id");
        String project = "/api/projects/" + projectId;
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Development\"}"), "$.id");
        mvc.perform(put(project + "/workflow").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"approverId":%s,"assignmentReminder":true,"statusReminder":true,"dueReminder":false}
                        """.formatted(ownerId))).andExpect(status().isOk());
        String body = """
                {"title":"Must not exist","stageId":%s,"assigneeId":%s,"initialStatus":"DONE"}
                """.formatted(stage, memberId);
        postJson(owner, project + "/tasks", body).andExpect(status().isConflict());
        mvc.perform(get(project + "/tasks").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        org.junit.jupiter.api.Assertions.assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM task WHERE project_id=?", Integer.class, projectId));
        delivery.deliver();
        mvc.perform(get("/api/notifications").session(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        postJson(owner, project + "/tasks", """
                {"title":"Allowed doing","stageId":%s,"assigneeId":%s,"initialStatus":"DOING"}
                """.formatted(stage, memberId)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DOING"));
    }

    @Test
    void initialStatusSupportsExistingStatesAndNeverCreatesReviewWithoutApproval() throws Exception {
        var owner = register("initialstatusesowner");
        var member = register("initialstatusesassignee");
        String invite = id(postJson(owner, "/api/team", "{\"name\":\"Initial status supported\"}"), "$.inviteCode");
        postJson(member, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        String memberId = id(mvc.perform(get("/api/auth/me").session(member)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Initial status supported\"}"), "$.id");
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Development\"}"), "$.id");
        postJson(member, project + "/tasks", """
                {"title":"Forbidden","stageId":%s,"assigneeId":%s,"initialStatus":"DOING"}
                """.formatted(stage, memberId)).andExpect(status().isForbidden());
        for (String invalid : java.util.List.of("REVIEW", "UNKNOWN", "")) {
            postJson(owner, project + "/tasks", """
                    {"title":"Invalid initial state","stageId":%s,"assigneeId":%s,"initialStatus":"%s"}
                    """.formatted(stage, memberId, invalid)).andExpect(status().isBadRequest());
        }
        mvc.perform(get(project + "/tasks").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        postJson(owner, project + "/tasks", """
                {"title":"Default","stageId":%s,"assigneeId":%s}
                """.formatted(stage, memberId)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("TODO"));
        for (String status : java.util.List.of("TODO", "DOING", "DONE")) {
            String taskId = id(postJson(owner, project + "/tasks", """
                    {"title":"Initial %s","stageId":%s,"assigneeId":%s,"initialStatus":"%s"}
                    """.formatted(status, stage, memberId, status))
                    .andExpect(jsonPath("$.status").value(status)), "$.id");
            String task = "/api/tasks/" + taskId;
            mvc.perform(get(task).session(owner)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value(status));
            mvc.perform(get(task + "/activity").session(owner)).andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.action=='STATUS_CHANGED')]", hasSize(status.equals("TODO") ? 0 : 1)));
            if (!status.equals("TODO")) {
                org.junit.jupiter.api.Assertions.assertEquals(1, jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notification WHERE task_id=? AND type='TASK_STATUS_CHANGED'", Integer.class, taskId));
            }
            org.junit.jupiter.api.Assertions.assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM notification WHERE task_id=? AND type='TASK_ASSIGNED'", Integer.class, taskId));
        }
    }

    private void configureReviewer(MockHttpSession owner, String project, String approver) throws Exception {
        mvc.perform(put(project + "/workflow").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"approverId":%s,"assignmentReminder":false,"statusReminder":false,"dueReminder":false}
                        """.formatted(approver))).andExpect(status().isOk());
    }

    @Test
    void reopeningCompletedSuccessorStillRequiresCompletedPredecessors() throws Exception {
        var owner = register("dependencyowner");
        postJson(owner, "/api/team", "{\"name\":\"Schedule\"}").andExpect(status().isOk());
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Planning\"}"), "$.id");
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Development\"}"), "$.id");
        String body = """
                {"title":"%s","stageId":%s,"assigneeId":%s}
                """;
        String first = id(postJson(owner, project + "/tasks", body.formatted("First", stage, ownerId)), "$.id");
        String last = id(postJson(owner, project + "/tasks", body.formatted("Last", stage, ownerId)), "$.id");
        postJson(owner, project + "/dependencies", """
                {"predecessorTaskId":%s,"successorTaskId":%s}
                """.formatted(first, last)).andExpect(status().isOk());
        for (var task : java.util.List.of(first, last)) {
            postJson(owner, "/api/tasks/" + task + "/start", "{}").andExpect(status().isOk());
            postJson(owner, "/api/tasks/" + task + "/complete", "{}").andExpect(status().isOk());
        }
        changeStatus(owner, first, "TODO").andExpect(status().isOk());
        changeStatus(owner, last, "DOING").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("请先完成前置任务"));
        mvc.perform(get("/api/tasks/" + last).session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"));
        changeStatus(owner, last, "TODO").andExpect(status().isOk());
        changeStatus(owner, last, "DOING").andExpect(status().isConflict());
        changeStatus(owner, last, "DONE").andExpect(status().isConflict());
        changeStatus(owner, first, "DONE").andExpect(status().isOk());
        changeStatus(owner, last, "DONE").andExpect(status().isOk());
        changeStatus(owner, last, "DOING").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DOING"));
    }

    @Test
    void rejectingReviewKeepsApprovalPendingUntilPredecessorsAreComplete() throws Exception {
        var owner = register("reviewdependency");
        postJson(owner, "/api/team", "{\"name\":\"Review\"}").andExpect(status().isOk());
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Release\"}"), "$.id");
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Development\"}"), "$.id");
        String body = """
                {"title":"%s","stageId":%s,"assigneeId":%s}
                """;
        String first = id(postJson(owner, project + "/tasks", body.formatted("First", stage, ownerId)), "$.id");
        String last = id(postJson(owner, project + "/tasks", body.formatted("Last", stage, ownerId)), "$.id");
        postJson(owner, project + "/dependencies", """
                {"predecessorTaskId":%s,"successorTaskId":%s}
                """.formatted(first, last)).andExpect(status().isOk());
        changeStatus(owner, first, "DONE").andExpect(status().isOk());
        configureReviewer(owner, project, ownerId);
        String task = "/api/tasks/" + last;
        postJson(owner, task + "/start", "{}").andExpect(status().isOk());
        postJson(owner, task + "/complete", "{}").andExpect(jsonPath("$.status").value("REVIEW"));
        String approval = id(mvc.perform(get(task + "/approvals").session(owner)), "$[0].id");
        String decision = task + "/approvals/" + approval + "/decision";
        String reject = "{\"approved\":false,\"comment\":\"Rework\"}";

        changeStatus(owner, first, "TODO").andExpect(status().isOk());
        postJson(owner, decision, reject).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("请先完成前置任务"));
        mvc.perform(get(task).session(owner)).andExpect(jsonPath("$.status").value("REVIEW"));
        mvc.perform(get(task + "/approvals").session(owner)).andExpect(jsonPath("$[0].status").value("PENDING"));

        String predecessor = "/api/tasks/" + first;
        postJson(owner, predecessor + "/start", "{}").andExpect(status().isOk());
        postJson(owner, predecessor + "/complete", "{}").andExpect(status().isOk());
        String review = id(mvc.perform(get(predecessor + "/approvals").session(owner)), "$[0].id");
        postJson(owner, predecessor + "/approvals/" + review + "/decision", "{\"approved\":true}")
                .andExpect(jsonPath("$.status").value("DONE"));
        postJson(owner, decision, reject).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DOING"));
    }

    private ResultActions changeStatus(MockHttpSession owner, String taskId, String status) throws Exception {
        return mvc.perform(put("/api/tasks/" + taskId + "/status").session(owner).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"%s\"}".formatted(status)));
    }

    @Test
    void completedTaskKeepsHistoryAfterLeaveButRequiresAnActiveAssigneeToReopen() throws Exception {
        var owner = register("historyowner");
        var member = register("historymember");
        String invite = id(postJson(owner, "/api/team", "{\"name\":\"History team\"}"), "$.inviteCode");
        postJson(member, "/api/team/join", "{\"code\":\"" + invite + "\"}").andExpect(status().isOk());
        String assigneeId = id(mvc.perform(get("/api/auth/me").session(member)), "$.id");
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"History project\"}"), "$.id");
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Delivery\"}"), "$.id");
        String task = "/api/tasks/" + id(postJson(owner, project + "/tasks", """
                {"title":"Completed task","stageId":%s,"assigneeId":%s}
                """.formatted(stage, assigneeId)), "$.id");
        postJson(member, task + "/start", "{}").andExpect(status().isOk());
        postJson(member, task + "/complete", "{}").andExpect(status().isOk());
        mvc.perform(post("/api/team/leave").session(member).with(csrf())).andExpect(status().isNoContent());
        // Both versions of the task settings form send the original assignee with a title edit.
        mvc.perform(patch(task).session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                {"title":"Retitled","stageId":%s,"assigneeId":%s,"priority":"NONE","startDate":"","dueDate":""}
                """.formatted(stage, assigneeId))).andExpect(status().isOk());
        mvc.perform(get(task).session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Retitled")).andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.assigneeId").value(Long.valueOf(assigneeId)));
        mvc.perform(get(task + "/activity").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.action=='ASSIGNEE_CHANGED')]", hasSize(0)));
        mvc.perform(put(task + "/status").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"TODO\"}")).andExpect(status().isConflict());
        mvc.perform(get(task).session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE")).andExpect(jsonPath("$.assigneeId").value(Long.valueOf(assigneeId)));
        mvc.perform(patch(task).session(owner).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"assigneeId\":" + ownerId + "}"))
                .andExpect(status().isOk());
        mvc.perform(patch(task).session(owner).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"assigneeId\":" + assigneeId + "}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put(task + "/status").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"TODO\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("TODO"));
    }

    @Test
    void ownerCanRecoverPendingApprovalAfterReviewerBecomesReadOnly() throws Exception {
        var owner = register("recoveryowner");
        var reviewer = register("recoveryreviewer");
        postJson(owner, "/api/team", "{\"name\":\"Recovery\"}").andExpect(status().isOk());
        String invite = id(mvc.perform(get("/api/team").session(owner)), "$.inviteCode");
        postJson(reviewer, "/api/team/join", "{\"code\":\"%s\"}".formatted(invite)).andExpect(status().isOk());
        String reviewerId = id(mvc.perform(get("/api/auth/me").session(reviewer)), "$.id");
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        String projectId = id(postJson(owner, "/api/projects", "{\"name\":\"Recovery project\"}"), "$.id");
        String project = "/api/projects/" + projectId;
        String stage = id(postJson(owner, project + "/stages", "{\"name\":\"Development\"}"), "$.id");
        String config = """
                {"approverId":%s,"assignmentReminder":false,"statusReminder":false,"dueReminder":false}
                """;
        mvc.perform(put(project + "/workflow").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(config.formatted(reviewerId))).andExpect(status().isOk());
        String task = "/api/tasks/" + id(postJson(owner, project + "/tasks", """
                {"title":"Recoverable approval","stageId":%s,"assigneeId":%s}
                """.formatted(stage, ownerId)), "$.id");
        postJson(owner, task + "/start", "{}").andExpect(status().isOk());
        postJson(owner, task + "/complete", "{}").andExpect(status().isOk());
        String approval = task + "/approvals/" + id(mvc.perform(get(task + "/approvals").session(owner)), "$[0].id");
        jdbc.update("INSERT INTO project_member(project_id, account_id, role) VALUES (?, ?, 'VIEWER')", projectId, reviewerId);
        postJson(reviewer, approval + "/decision", "{\"approved\":true}").andExpect(status().isForbidden());
        postJson(reviewer, approval + "/reassign", "{}").andExpect(status().isForbidden());
        mvc.perform(put(project + "/workflow").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(config.formatted(ownerId))).andExpect(status().isOk());
        postJson(owner, approval + "/reassign", "{}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVIEW"));
        postJson(owner, approval + "/reassign", "{}").andExpect(status().isOk());
        mvc.perform(get(task + "/activity").session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.action=='APPROVAL_REASSIGNED')]", hasSize(1)));
        postJson(owner, approval + "/decision", "{\"approved\":true}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"));
    }

    @Test
    void singleOwnerCanCompleteDirectlyOrApproveTheirOwnTaskWhenConfigured() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        var owner = register("reviewowner" + suffix);
        String ownerId = id(mvc.perform(get("/api/auth/me").session(owner)), "$.id");
        // The application allows only one team. Reuse the test fixture's team when present.
        var teamIds = jdbc.queryForList("SELECT id FROM team", Long.class);
        if (teamIds.isEmpty()) {
            postJson(owner, "/api/team", "{\"name\":\"Single owner review\"}").andExpect(status().isOk());
        } else {
            jdbc.update("INSERT INTO team_member (team_id, account_id, role, created_at) VALUES (?, ?, 'CREATOR', NOW())",
                    teamIds.getFirst(), Long.parseLong(ownerId));
        }
        String project = "/api/projects/" + id(postJson(owner, "/api/projects", "{\"name\":\"Single owner review\"}"), "$.id");
        String stageId = id(postJson(owner, project + "/stages", "{\"name\":\"Trial\"}"), "$.id");
        String taskBody = """
                {"title":"%s","stageId":%s,"assigneeId":%s}
                """;

        String directTask = "/api/tasks/" + id(postJson(owner, project + "/tasks",
                taskBody.formatted("Direct finish", stageId, ownerId)), "$.id");
        postJson(owner, directTask + "/start", "{}").andExpect(status().isOk());
        postJson(owner, directTask + "/complete", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"));

        mvc.perform(put(project + "/workflow").session(owner).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approverId":%s,"assignmentReminder":true,"statusReminder":true,"dueReminder":true}
                                """.formatted(ownerId)))
                .andExpect(status().isOk());
        String reviewTask = "/api/tasks/" + id(postJson(owner, project + "/tasks",
                taskBody.formatted("Finish with review", stageId, ownerId)), "$.id");
        postJson(owner, reviewTask + "/start", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DOING"));
        postJson(owner, reviewTask + "/complete", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVIEW"));
        String approvalId = id(mvc.perform(get(reviewTask + "/approvals").session(owner))
                .andExpect(jsonPath("$", hasSize(1))).andExpect(jsonPath("$[0].status").value("PENDING")), "$[0].id");
        postJson(owner, reviewTask + "/approvals/" + approvalId + "/decision", "{\"approved\":true}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"));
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
                result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), path).toString();
    }
}
