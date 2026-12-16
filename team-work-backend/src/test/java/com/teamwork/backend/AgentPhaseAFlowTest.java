package com.teamwork.backend;

import com.teamwork.backend.agent.AgentIntent;
import com.teamwork.backend.agent.AgentModel;
import com.teamwork.backend.agent.BatchProposal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AgentPhaseAFlowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockitoBean AgentModel model;

    @BeforeEach
    void enableModel() {
        when(model.isAvailable()).thenReturn(true);
    }

    @Test
    void createsProjectOnceAndKeepsReceiptScopedToActor() throws Exception {
        MockHttpSession owner = owner("agentowner");
        MockHttpSession outsider = join(owner, "agentother", "普通成员");
        when(model.interpret(eq("创建项目 灯塔"), any()))
                .thenReturn(new AgentIntent("CREATE_PROJECT", null, "灯塔", "PRIVATE", null, null, null, null, null, null));
        String id = UUID.randomUUID().toString();
        Map<String, Object> command = command(id, "创建项目 灯塔");

        send(owner, "/api/agent/runs", command).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.links[0].to").isString());
        send(owner, "/api/agent/runs", command).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/agent/runs/" + id).session(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get("/api/agent/runs/" + id).session(outsider)).andExpect(status().isNotFound());
        send(owner, "/api/agent/runs", command(id, "同键换内容")).andExpect(status().isConflict());
    }

    @Test
    void createsNamedProjectsAndAsksForVisibilityWhenNecessary() throws Exception {
        var owner = owner("agentnamedowner");
        String direct = "请创建一个名为“灯塔”的私有项目";
        when(model.interpret(eq(direct), any())).thenReturn(
                new AgentIntent("CREATE_PROJECT", null, "灯塔", "PRIVATE", null, null, null, null, null, null));
        send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), direct))
                .andExpect(jsonPath("$.status").value("DONE"));

        String withoutVisibility = "请创建一个名为“灯塔”的项目";
        when(model.interpret(eq(withoutVisibility), any())).thenReturn(
                new AgentIntent("CREATE_PROJECT", null, "灯塔", null, null, null, null, null, null, null));
        String pending = read(send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), withoutVisibility))
                .andExpect(jsonPath("$.status").value("QUESTION"))
                .andExpect(jsonPath("$.message").value(containsString("私有或团队共享"))), "requestId");
        String visibility = "团队共享";
        when(model.interpret(eq(visibility), any())).thenReturn(
                new AgentIntent("CREATE_PROJECT", null, null, "SHARED", null, null, null, null, null, null));
        var reply = new LinkedHashMap<>(command(UUID.randomUUID().toString(), visibility));
        reply.put("previousRunId", pending);
        send(owner, "/api/agent/runs", reply).andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[*].name", containsInAnyOrder("灯塔", "灯塔")))
                .andExpect(jsonPath("$[*].visibility", containsInAnyOrder("PRIVATE", "SHARED")));
    }

    @Test
    void addsMemberWhenProjectNameHasNoProjectSuffix() throws Exception {
        var owner = owner("agentaddnamedproject");
        join(owner, "agentaddnamedmember", "王敏");
        String project = read(send(owner, "/api/projects", Map.of("name", "灯塔")), "id");
        for (String message : List.of("请把王敏添加到灯塔", "把王敏加入灯塔")) {
            when(model.interpret(eq(message), any())).thenReturn(
                    new AgentIntent("ADD_MEMBER", "灯塔", null, null, "王敏", null, null, null, null, null));
            send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), message))
                    .andExpect(jsonPath("$.status").value("DONE"));
        }
        mvc.perform(get("/api/projects/" + project + "/members").session(owner))
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void addsMemberCreatesAndReassignsTaskWithBoundChoice() throws Exception {
        MockHttpSession owner = owner("agenttasks");
        MockHttpSession first = join(owner, "agentfirst", "小林");
        MockHttpSession second = join(owner, "agentsecond", "小林");
        String firstId = read(mvc.perform(get("/api/auth/me").session(first)), "id");
        String secondId = read(mvc.perform(get("/api/auth/me").session(second)), "id");
        MockHttpSession third = join(owner, "agentthird", "小李");
        String thirdId = read(mvc.perform(get("/api/auth/me").session(third)), "id");
        String project = read(send(owner, "/api/projects", Map.of("name", "任务项目")), "id");
        String projectApi = "/api/projects/" + project;
        String stage = read(send(owner, projectApi + "/stages", Map.of("name", "测试")), "id");

        when(model.interpret(eq("把小李加入项目"), any()))
                .thenReturn(new AgentIntent("ADD_MEMBER", null, null, null, "小李", null, null, null, null, null));
        send(owner, "/api/agent/runs", projectCommand(project, "把小李加入项目"))
                .andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get(projectApi + "/members").session(owner)).andExpect(jsonPath("$.length()").value(2));
        send(third, "/api/agent/runs", projectCommand(project, "把小李加入项目"))
                .andExpect(jsonPath("$.status").value("FAILED"));

        when(model.interpret(eq("给小林创建验收任务"), any()))
                .thenReturn(new AgentIntent("CREATE_TASK", null, null, null, "小林", "测试", null, "验收", "2027-01-02", "HIGH"));
        var taskRequest = projectCommand(project, "给小林创建验收任务");
        String pending = read(send(owner, "/api/agent/runs", taskRequest)
                .andExpect(jsonPath("$.status").value("QUESTION"))
                .andExpect(jsonPath("$.choices.length()").value(2)), "requestId");
        var choice = projectCommand(project, "");
        choice.put("previousRunId", pending);
        choice.put("choiceId", "#999999");
        send(owner, "/api/agent/runs", choice).andExpect(status().isBadRequest());
        choice.put("choiceId", "#" + firstId);
        send(owner, "/api/agent/runs", choice).andExpect(jsonPath("$.status").value("DONE"));
        send(owner, "/api/agent/runs", choice).andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get(projectApi + "/tasks").session(owner))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].assigneeId").value(Long.parseLong(firstId)));

        when(model.interpret(eq("将验收改派给小李"), any()))
                .thenReturn(new AgentIntent("REASSIGN", null, null, null, "小李", null, "验收", null, null, null));
        send(owner, "/api/agent/runs", projectCommand(project, "将验收改派给小李"))
                .andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get(projectApi + "/tasks").session(owner))
                .andExpect(jsonPath("$[0].assigneeId").value(Long.parseLong(thirdId)))
                .andExpect(jsonPath("$[0].stageId").value(Long.parseLong(stage)))
                .andExpect(jsonPath("$[0].dueDate").value("2027-01-02"))
                .andExpect(jsonPath("$[0].priority").value("HIGH"));
    }

    @Test
    void rejectsStaleFollowupAfterNewInstruction() throws Exception {
        MockHttpSession owner = owner("agentfollow");
        when(model.interpret(eq("创建项目"), any()))
                .thenReturn(new AgentIntent("CREATE_PROJECT", null, null, null, null, null, null, null, null, null));
        when(model.interpret(eq("帮我起草个名字"), any()))
                .thenReturn(new AgentIntent("NO_ACTION", null, null, null, null, null, null, null, null, null));
        String pending = UUID.randomUUID().toString();
        send(owner, "/api/agent/runs", command(pending, "创建项目"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("QUESTION"));
        send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), "帮我起草个名字"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("NO_ACTION"));
        var followup = new LinkedHashMap<>(command(UUID.randomUUID().toString(), "叫灯塔"));
        followup.put("previousRunId", pending);
        send(owner, "/api/agent/runs", followup).andExpect(status().isConflict());
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void retriesProviderFailureAndResolvesLatestProjectReference() throws Exception {
        MockHttpSession owner = owner("agentretry");
        when(model.interpret(eq("新建私有项目 港口"), any()))
                .thenThrow(new AgentModel.ProviderException())
                .thenReturn(new AgentIntent("CREATE_PROJECT", null, "港口", "PRIVATE", null, null, null, null, null, null));
        var original = command(UUID.randomUUID().toString(), "新建私有项目 港口");
        send(owner, "/api/agent/runs", original).andExpect(jsonPath("$.status").value("RETRY"));
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(0));
        String completed = read(send(owner, "/api/agent/runs", original)
                .andExpect(jsonPath("$.status").value("DONE")), "requestId");
        join(owner, "agentreference", "同事");
        when(model.interpret(eq("把同事加到刚才那个项目"), any()))
                .thenReturn(new AgentIntent("ADD_MEMBER", "刚才那个项目", null, null, "同事", null, null, null, null, null));
        var next = new LinkedHashMap<>(command(UUID.randomUUID().toString(), "把同事加到刚才那个项目"));
        next.put("previousRunId", completed);
        send(owner, "/api/agent/runs", next).andExpect(jsonPath("$.status").value("DONE"));
    }

    @Test
    void queriesUseVisibleProjectsOnlyAndNeverWrite() throws Exception {
        var owner=owner("queryowner");
        var member=join(owner,"querymember","查询成员");
        String shared=read(send(owner,"/api/projects",Map.of("name","共享验收","visibility","SHARED")),"id");
        send(owner,"/api/projects",Map.of("name","私密验收","visibility","PRIVATE")).andExpect(status().isOk());
        String q="请只查询当前团队一共有几个项目，不要执行任何修改。";
        when(model.interpret(eq(q),any())).thenReturn(new AgentIntent("QUERY_COUNT",null,null,null,null,null,null,null,null,null));
        send(member,"/api/agent/runs",command(UUID.randomUUID().toString(),q))
                .andExpect(jsonPath("$.status").value("ANSWER"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("1 个")));
        send(owner,"/api/agent/runs",command(UUID.randomUUID().toString(),q))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("2 个")));
        when(model.interpret(eq("进度"),any())).thenReturn(
                new AgentIntent("CREATE_PROJECT", null, "模型误判项目", "SHARED", null, null, null, null, null, null));
        send(member,"/api/agent/runs",projectCommand(shared,"进度"))
                .andExpect(jsonPath("$.status").value("ANSWER"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("共享验收")));
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void queryReceiptRefreshesWhenProjectVisibilityChanges() throws Exception {
        var owner = owner("queryhistoryowner");
        var member = join(owner, "queryhistoryuser", "历史查询成员");
        String project = read(send(owner, "/api/projects", Map.of("name", "权限变化验收")), "id");
        String run = UUID.randomUUID().toString();
        String message = "列出当前可以查看的项目";
        when(model.interpret(eq(message), any())).thenReturn(
                new AgentIntent("QUERY_PROJECTS", null, null, null, null, null, null, null, null, null));
        var request = command(run, message);
        send(member, "/api/agent/runs", request)
                .andExpect(jsonPath("$.links[0].to").value("/projects/" + project));
        mvc.perform(patch("/api/projects/" + project + "/visibility").session(owner).with(csrf())
                        .contentType("application/json").content(json.writeValueAsString(Map.of("visibility", "PRIVATE"))))
                .andExpect(status().isOk());
        mvc.perform(get("/api/agent/runs/" + run).session(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ANSWER"))
                .andExpect(jsonPath("$.links.length()").value(0))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("权限变化验收"))));
        send(member, "/api/agent/runs", request).andExpect(jsonPath("$.links.length()").value(0));
    }

    @Test
    void readOnlyInstructionCannotWriteEvenWhenModelMisclassifiesIt() throws Exception {
        var owner = owner("queryguardowner");
        when(model.interpret(eq("创建共享项目"), any())).thenReturn(
                new AgentIntent("CREATE_PROJECT", null, null, "SHARED", null, null, null, null, null, null));
        String pending = read(send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), "创建共享项目"))
                .andExpect(jsonPath("$.status").value("QUESTION")), "requestId");
        String message = "请只查询当前团队一共有几个项目，不要执行任何修改。";
        when(model.interpret(eq(message), any())).thenReturn(
                new AgentIntent("CREATE_PROJECT", null, "模型误判项目", "SHARED", null, null, null, null, null, null));
        var followup = new LinkedHashMap<>(command(UUID.randomUUID().toString(), message));
        followup.put("previousRunId", pending);
        send(owner, "/api/agent/runs", followup)
                .andExpect(jsonPath("$.status").value("ANSWER"))
                .andExpect(jsonPath("$.message").value(containsString("0 个")));
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void projectQuestionsStayReadOnlyWhenModelProposesWrite() throws Exception {
        var owner = owner("misclassifiedqueryowner");
        String project = read(send(owner, "/api/projects", Map.of("name", "进展核对")), "id");
        for (String message : List.of("当前项目进展怎么样？", "项目进度怎么样？", "这个项目有哪些待办？")) {
            when(model.interpret(eq(message), any())).thenReturn(
                    new AgentIntent("CREATE_PROJECT", null, "误判项目", "PRIVATE", null, null, null, null, null, null));
            send(owner, "/api/agent/runs", projectCommand(project, message))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ANSWER"))
                    .andExpect(jsonPath("$.message").value(containsString("进展核对")));
        }
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void demandsWriteInstructionMatchingModelAction() throws Exception {
        var owner = owner("unclearwriteowner");
        for (String message : List.of("听说这个项目已经开始了", "创建项目后如何邀请成员？", "项目还没建好",
                "创建项目可以在哪个页面操作", "创建项目有没有权限限制", "创建项目会收费吗？",
                "新建项目要审核吗？", "创建任务验收")) {
            when(model.interpret(eq(message), any())).thenReturn(
                    new AgentIntent("CREATE_PROJECT", null, "误判项目", "PRIVATE", null, null, null, null, null, null));
            send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), message))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("QUESTION"));
        }
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(0));
        join(owner, "unclearwritemember", "小李");
        String project = read(send(owner, "/api/projects", Map.of("name", "灯塔")), "id");
        String taskCommand = "在灯塔项目新增验收任务";
        when(model.interpret(eq(taskCommand), any())).thenReturn(new AgentIntent(
                "ADD_MEMBER", null, null, null, "小李", null, null, null, null, null));
        send(owner, "/api/agent/runs", projectCommand(project, taskCommand))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("QUESTION"));
        mvc.perform(get("/api/projects/" + project + "/members").session(owner)).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void pendingWriteRequiresAResponseToItsQuestion() throws Exception {
        var owner = owner("writeanswerowner");
        String command = "创建私有项目";
        when(model.interpret(eq(command), any())).thenReturn(
                new AgentIntent("CREATE_PROJECT", null, null, "PRIVATE", null, null, null, null, null, null));
        String pending = read(send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), command))
                .andExpect(jsonPath("$.status").value("QUESTION")), "requestId");
        String name = "灯塔";
        var named = new AgentIntent("CREATE_PROJECT", null, name, "SHARED", null, null, null, null, null, null);
        for (String unrelated : List.of("我们先聊聊其他事情", "负责人是灯塔")) {
            when(model.interpret(eq(unrelated), any())).thenReturn(named);
            var reply = new LinkedHashMap<>(command(UUID.randomUUID().toString(), unrelated));
            reply.put("previousRunId", pending);
            pending = read(send(owner, "/api/agent/runs", reply)
                    .andExpect(jsonPath("$.status").value("QUESTION")), "requestId");
        }
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(0));
        when(model.interpret(eq("叫灯塔"), any())).thenReturn(named);
        var validReply = new LinkedHashMap<>(command(UUID.randomUUID().toString(), "叫灯塔"));
        validReply.put("previousRunId", pending);
        send(owner, "/api/agent/runs", validReply).andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get("/api/projects").session(owner))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].name").value(name))
                .andExpect(jsonPath("$[0].visibility").value("PRIVATE"));
    }

    @Test
    void queryFollowupRechecksWhichProjectsAreVisible() throws Exception {
        var owner = owner("querychoiceowner");
        var member = join(owner, "querychoiceuser", "查询候选成员");
        var projectData = Map.of("name", "同名验收项目");
        String hidden = read(send(owner, "/api/projects", projectData), "id");
        String visible = read(send(owner, "/api/projects", projectData), "id");
        String message = "查看同名验收项目的进度";
        when(model.interpret(eq(message), any())).thenReturn(
                new AgentIntent("QUERY_PROGRESS", "同名验收项目", null, null, null, null, null, null, null, null));
        String run = read(send(member, "/api/agent/runs", command(UUID.randomUUID().toString(), message))
                .andExpect(jsonPath("$.status").value("QUESTION"))
                .andExpect(jsonPath("$.choices.length()").value(2)), "requestId");
        mvc.perform(patch("/api/projects/" + hidden + "/visibility").session(owner).with(csrf())
                        .contentType("application/json").content(json.writeValueAsString(Map.of("visibility", "PRIVATE"))))
                .andExpect(status().isOk());
        mvc.perform(get("/api/agent/runs/" + run).session(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.choices.length()").value(1))
                .andExpect(jsonPath("$.choices[0].id").value("#" + visible));
        var blocked = new LinkedHashMap<>(command(UUID.randomUUID().toString(), ""));
        blocked.put("previousRunId", run);
        blocked.put("choiceId", "#" + hidden);
        send(member, "/api/agent/runs", blocked).andExpect(status().isBadRequest());
        var followup = new LinkedHashMap<>(command(UUID.randomUUID().toString(), "第1项"));
        followup.put("previousRunId", run);
        send(member, "/api/agent/runs", followup).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ANSWER"))
                .andExpect(jsonPath("$.links[0].to").value("/projects/" + visible));
    }

    @Test
    void taskQueriesReportAssigneesDatesAndSearchResultsAndOptionsIncludeStageNames() throws Exception {
        var owner = owner("taskqueryowner");
        var member = join(owner, "taskqueryuser", "协同同事");
        String ownerId = read(mvc.perform(get("/api/auth/me").session(owner)), "id");
        String memberId = read(mvc.perform(get("/api/auth/me").session(member)), "id");
        String project = read(send(owner, "/api/projects", Map.of("name", "查询任务项目")), "id");
        String projectApi = "/api/projects/" + project;
        String testStage = read(send(owner, projectApi + "/stages", Map.of("name", "测试阶段")), "id");
        String releaseStage = read(send(owner, projectApi + "/stages", Map.of("name", "交付阶段")), "id");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        String overdue = read(send(owner, projectApi + "/tasks", Map.of("title", "联调", "stageId", testStage,
                "assigneeId", ownerId, "dueDate", today.minusDays(2).toString())), "id");
        String upcoming = read(send(owner, projectApi + "/tasks", Map.of("title", "联调", "stageId", releaseStage,
                "assigneeId", memberId, "dueDate", today.plusDays(2).toString())), "id");
        send(owner, projectApi + "/tasks", Map.of("title", "整理资料", "stageId", testStage,
                "assigneeId", ownerId)).andExpect(status().isOk());

        taskQuery(member, project, "我的待办", "QUERY_MINE", null).andExpect(jsonPath("$.links.length()").value(1))
                .andExpect(jsonPath("$.links[0].to").value("/tasks/" + upcoming));
        taskQuery(owner, project, "查看逾期", "QUERY_OVERDUE", null).andExpect(jsonPath("$.links.length()").value(1))
                .andExpect(jsonPath("$.links[0].to").value("/tasks/" + overdue));
        taskQuery(owner, project, "查看即将到期", "QUERY_UPCOMING", null)
                .andExpect(jsonPath("$.links.length()").value(1))
                .andExpect(jsonPath("$.links[0].to").value("/tasks/" + upcoming));
        taskQuery(owner, project, "查看工作量", "QUERY_WORKLOAD", null)
                .andExpect(jsonPath("$.message").value(containsString("协同同事：未完成 1 项，已完成 0 项")));
        taskQuery(owner, project, "给些推进建议", "QUERY_ADVICE", null)
                .andExpect(jsonPath("$.message").value(containsString("先与逾期任务负责人确认")))
                .andExpect(jsonPath("$.links[0].to").value("/tasks/" + overdue));
        taskQuery(owner, project, "查找联调任务", "QUERY_TASKS", "联调")
                .andExpect(jsonPath("$.links[*].to", containsInAnyOrder("/tasks/" + overdue, "/tasks/" + upcoming)));

        mvc.perform(get("/api/agent/batches/options").queryParam("projectId", project).session(owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tasks[?(@.title == '联调')].stage", containsInAnyOrder("测试阶段", "交付阶段")));
        mvc.perform(get(projectApi + "/tasks").session(owner)).andExpect(jsonPath("$.length()").value(3));
    }

    @Test
    void twoMemberAdditionPreservesBothRowsWithoutWriting() throws Exception {
        var owner = owner("batchtwoowner");
        String missing = "把测试成员甲和测试成员乙都加入‘QA-不存在-1211’项目";
        send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), missing))
                .andExpect(jsonPath("$.status").value("NO_ACTION"))
                .andExpect(jsonPath("$.batch.project").value("QA-不存在-1211"))
                .andExpect(jsonPath("$.batch.actions[*].member", containsInAnyOrder("测试成员甲", "测试成员乙")));
        send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), "把王和平、李然都加入‘演示’项目"))
                .andExpect(jsonPath("$.status").value("NO_ACTION"))
                .andExpect(jsonPath("$.batch.actions[*].member", containsInAnyOrder("王和平", "李然")));
        send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), "把王和平和李然都加入‘演示’项目"))
                .andExpect(jsonPath("$.status").value("QUESTION"))
                .andExpect(jsonPath("$.message").value(containsString("顿号")))
                .andExpect(jsonPath("$.batch").doesNotExist());

        join(owner, "batchtwofirst", "测试成员甲");
        join(owner, "batchtwosecond", "测试成员乙");
        String visible = "把测试成员甲和测试成员乙都加入‘可见组合项目’项目";
        String project = read(send(owner, "/api/projects", Map.of("name", "可见组合项目")), "id");
        when(model.interpret(eq(visible), any())).thenReturn(
                new AgentIntent("ADD_MEMBER", "可见组合项目", null, null, "测试成员甲", null, null, null, null, null));
        send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), visible))
                .andExpect(jsonPath("$.status").value("NO_ACTION"))
                .andExpect(jsonPath("$.batch.project").value("可见组合项目"))
                .andExpect(jsonPath("$.batch.actions[*].member", containsInAnyOrder("测试成员甲", "测试成员乙")));
        mvc.perform(get("/api/projects/" + project + "/members").session(owner))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void memberAdditionPreservesNamesContainingConjunctions() throws Exception {
        var owner = owner("conjunctionowner");
        join(owner, "conjunctionfirst", "王和平");
        join(owner, "conjunctionsecond", "李然");
        String project = read(send(owner, "/api/projects", Map.of("name", "演示")), "id");
        for (String message : List.of("把王和平和李然都加入‘演示’项目", "把王和平、李然都加入‘演示’项目",
                "把王和平和李然加入演示项目", "把王和平和李然都加入演示")) {
            send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), message))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("NO_ACTION"))
                    .andExpect(jsonPath("$.batch.project").value("演示"))
                    .andExpect(jsonPath("$.batch.actions.length()").value(2))
                    .andExpect(jsonPath("$.batch.actions[0].member").value("王和平"))
                    .andExpect(jsonPath("$.batch.actions[1].member").value("李然"));
        }
        mvc.perform(get("/api/projects/" + project + "/members").session(owner))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void ambiguousMemberAdditionAsksForNamesWithoutWriting() throws Exception {
        var owner = owner("ambiguousmembersowner");
        join(owner, "ambiguousfullname", "王和平");
        join(owner, "ambiguoussecond", "李然");
        join(owner, "ambiguousshortname", "王");
        join(owner, "ambiguousthird", "平");
        String project = read(send(owner, "/api/projects", Map.of("name", "演示")), "id");
        String message = "把王和平和李然都加入‘演示’项目";
        when(model.interpret(eq(message), any())).thenReturn(
                new AgentIntent("ADD_MEMBER", "演示", null, null, "王", null, null, null, null, null));
        String clarification = read(send(owner, "/api/agent/runs", command(UUID.randomUUID().toString(), message))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("QUESTION"))
                .andExpect(jsonPath("$.message").value(containsString("顿号")))
                .andExpect(jsonPath("$.batch").doesNotExist()), "requestId");
        var clarified = new LinkedHashMap<>(command(UUID.randomUUID().toString(), "把王和平、李然加入‘演示’项目"));
        clarified.put("previousRunId", clarification);
        send(owner, "/api/agent/runs", clarified)
                .andExpect(jsonPath("$.status").value("NO_ACTION"))
                .andExpect(jsonPath("$.batch.actions.length()").value(2))
                .andExpect(jsonPath("$.batch.actions[0].member").value("王和平"))
                .andExpect(jsonPath("$.batch.actions[1].member").value("李然"));
        mvc.perform(get("/api/projects/" + project + "/members").session(owner))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void combinationPrefillsEveryRowAndDoesNotExecute() throws Exception {
        var owner = owner("batchproposalowner");
        String message = "把测试成员甲和测试成员乙都加入‘QA-不存在-1211’项目，并创建明天到期的联调任务";
        var proposal = new BatchProposal("QA-不存在-1211", null, null, List.of(
                new BatchProposal.Action("ADD_MEMBER", "测试成员甲", null, null, null, null),
                new BatchProposal.Action("ADD_MEMBER", "测试成员乙", null, null, null, null),
                new BatchProposal.Action("CREATE_TASK", "测试成员乙", "测试阶段", "联调", "明天", null),
                new BatchProposal.Action("CREATE_TASK", null, null, "验收", "最近", null)));
        when(model.interpret(eq(message), any())).thenReturn(new AgentIntent("COMBINATION", "QA-不存在-1211",
                null, null, null, null, null, null, null, null, proposal));
        String run = UUID.randomUUID().toString();
        var submitted = send(owner, "/api/agent/runs", command(run, message))
                .andExpect(jsonPath("$.status").value("NO_ACTION"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("组合操作")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("请核对截止日期")))
                .andExpect(jsonPath("$.batch.project").value("QA-不存在-1211"))
                .andExpect(jsonPath("$.batch.actions.length()").value(4))
                .andExpect(jsonPath("$.batch.actions[0].member").value("测试成员甲"))
                .andExpect(jsonPath("$.batch.actions[1].member").value("测试成员乙"));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> java.time.LocalDate.parse(
                json.readTree(submitted.andReturn().getResponse().getContentAsByteArray())
                        .path("batch").path("actions").get(2).path("due").asText()));
        mvc.perform(get("/api/agent/runs/" + run).session(owner))
                .andExpect(jsonPath("$.batch.actions.length()").value(4));
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(0));
    }

    private Map<String, Object> command(String id, String message) {
        return Map.of("requestId", id, "message", message, "timeZone", "Asia/Shanghai");
    }

    private ResultActions taskQuery(MockHttpSession session, String project, String message, String action, String task)
            throws Exception {
        when(model.interpret(eq(message), any())).thenReturn(
                new AgentIntent(action, null, null, null, null, null, task, null, null, null));
        return send(session, "/api/agent/runs", projectCommand(project, message))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ANSWER"));
    }

    private MockHttpSession owner(String username) throws Exception {
        var session = register(username, username);
        send(session, "/api/team", Map.of("name", username)).andExpect(status().isOk());
        return session;
    }

    private MockHttpSession join(MockHttpSession owner, String username, String name) throws Exception {
        String invite = read(mvc.perform(get("/api/team").session(owner)), "inviteCode");
        MockHttpSession session = register(username, name);
        send(session, "/api/team/join", Map.of("code", invite)).andExpect(status().isOk());
        return session;
    }

    private MockHttpSession register(String username, String name) throws Exception {
        var registered = send(null, "/api/auth/register",
                Map.of("username", username, "password", "test-password", "displayName", name))
                .andExpect(status().isOk()).andReturn();
        return (MockHttpSession) registered.getRequest().getSession(false);
    }

    private Map<String, Object> projectCommand(String project, String message) {
        var request = new LinkedHashMap<>(command(UUID.randomUUID().toString(), message));
        request.put("projectId", project);
        return request;
    }

    private String read(ResultActions result, String field) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .path(field).asText();
    }

    private ResultActions send(MockHttpSession session, String path, Map<String, ?> body) throws Exception {
        var request = post(path).with(csrf()).contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(session == null ? request : request.session(session));
    }
}
