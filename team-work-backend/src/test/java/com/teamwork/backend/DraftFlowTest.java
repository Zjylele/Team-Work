package com.teamwork.backend;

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
import tools.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.Executor;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"TEAM_WORK_DRAFT_APPROVED=false","TEAM_WORK_DRAFT_EXTERNAL=false"})
@AutoConfigureMockMvc
@Transactional
class DraftFlowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockitoBean(name="draftExecutor") Executor worker;
    private static final String BASE="/api/agent/drafts";

    @Test void previewVersionCancellationAndReceipt() throws Exception {
        var session=(MockHttpSession) send(null,"/api/auth/register",Map.of("username","draftowner",
                "password","test-password","displayName","负责人甲")).andExpect(status().isOk())
                .andReturn().getRequest().getSession(false);
        send(session,"/api/team",Map.of("name","草案测试")).andExpect(status().isOk());
        var queue=new ArrayDeque<Runnable>();
        doAnswer(call->{queue.add(call.getArgument(0));return null;}).when(worker).execute(any());
        mvc.perform(multipart(BASE).param("text","测试材料").session(session).with(csrf())).andExpect(status().isBadRequest());
        var created=read(mvc.perform(multipart(BASE).param("text","项目名称：测试项目\n任务：检查首页")
                .param("synthetic","true").session(session).with(csrf())));
        String path=BASE+"/"+created.path("id").asText();
        var stopped=read(send(session,path+"/stop",Map.of("version",created.path("version").asInt())));
        queue.remove().run();
        var current=read(mvc.perform(get(path).session(session)));
        org.junit.jupiter.api.Assertions.assertEquals(stopped.path("status"),current.path("status"));
        send(session,path+"/retry",Map.of("version",current.path("version").asInt())).andExpect(status().isOk());
        queue.remove().run();
        current=read(mvc.perform(get(path).session(session)).andExpect(jsonPath("$.status").value("EDITING")));
        var owner=read(mvc.perform(get("/api/auth/me").session(session))).path("id").asLong();
        var task=Map.of("id","TMP-1","title","检查首页","stage","开发","ownerId",owner,"ownerName","负责人甲",
                "due","","source","用户指定","evidence","","dependency","");
        var data=new HashMap<String,Object>();
        data.putAll(Map.of("name","审批测试","visibility","PRIVATE","goal","上线","deliverables","页面",
                "acceptance","可访问","skipBrief",false,"stages",List.of("开发"),"tasks",List.of(task),
                "plans",List.of(),"notes","说明"));
        data.put("removed",List.of());
        var edit=Map.of("version",current.path("version").asInt(),"data",data);
        var saved=read(mvc.perform(put(path).session(session).with(csrf()).contentType("application/json")
                .content(json.writeValueAsString(edit))).andExpect(jsonPath("$.preview.blockers").isEmpty()));
        mvc.perform(put(path).session(session).with(csrf()).contentType("application/json")
                .content(json.writeValueAsString(edit))).andExpect(status().isConflict());
        mvc.perform(get("/api/projects").session(session)).andExpect(jsonPath("$.length()").value(0));
        var confirm=Map.of("version",saved.path("version").asInt(),"requestId",UUID.randomUUID());
        for(int i=0;i<2;i++) send(session,path+"/confirm",confirm).andExpect(status().isOk())
                .andExpect(jsonPath("$.receipt.taskIds.length()").value(1))
                .andExpect(jsonPath("$.receipt.documentIds.length()").value(2));
        mvc.perform(get("/api/projects").session(session)).andExpect(jsonPath("$.length()").value(1));
    }

    @Test void extractedDeadlinesReachPublishedTasksOnlyAfterCorrection() throws Exception {
        var session = (MockHttpSession) send(null, "/api/auth/register", Map.of("username", "datesowner",
                "password", "test-password", "displayName", "王敏")).andExpect(status().isOk())
                .andReturn().getRequest().getSession(false);
        send(session, "/api/team", Map.of("name", "日期核对")).andExpect(status().isOk());
        doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(worker).execute(any());
        String source = """
                项目名称：日期核对
                目标：测试
                交付物：页面
                验收条件：通过
                阶段：开发
                任务：导入2026-01-01的历史账单，负责人：王敏，截止日期：2026-12-18
                任务：验证，负责人：王敏，截止：2026-02-30
                任务：提交合同，截止：2026年12月19日，负责人：王敏。
                里程碑：首轮验收 2026-12-16 至 2026-12-18
                """;
        var draft = read(mvc.perform(multipart(BASE).param("text", source).param("synthetic", "true")
                .session(session).with(csrf())));
        String path = BASE + "/" + draft.path("id").asText();
        var current = read(mvc.perform(get(path).session(session))
                .andExpect(jsonPath("$.data.tasks[0].due").value("2026-12-18"))
                .andExpect(jsonPath("$.data.tasks[1].due").value("2026-02-30"))
                .andExpect(jsonPath("$.data.tasks[2].due").value("2026-12-19"))
                .andExpect(jsonPath("$.preview.blockers.length()").value(2)));
        var data = current.path("data");
        ((tools.jackson.databind.node.ObjectNode) data.path("tasks").get(1)).put("due", "2026-02-28");
        var milestone = (tools.jackson.databind.node.ObjectNode) data.path("plans").get(0);
        milestone.put("start", "").put("end", "2026-12-20");
        var saved = read(mvc.perform(put(path).session(session).with(csrf()).contentType("application/json")
                .content(json.writeValueAsString(Map.of("version", current.path("version").asInt(), "data", data))))
                .andExpect(jsonPath("$.preview.blockers").isEmpty()));
        var posted = read(send(session, path + "/confirm", Map.of("version", saved.path("version").asInt(),
                "requestId", UUID.randomUUID())));
        String project = posted.path("receipt").path("projectId").asText();
        mvc.perform(get("/api/projects/" + project + "/tasks").session(session))
                .andExpect(jsonPath("$[*].dueDate", org.hamcrest.Matchers.containsInAnyOrder(
                        "2026-12-18", "2026-02-28", "2026-12-19")));
    }

    @Test void batchPreviewIsReadOnlyAndConfirmationIsBoundToVersion() throws Exception {
        var session=(MockHttpSession)send(null,"/api/auth/register",Map.of("username","batchowner",
                "password","test-password","displayName","甲")).andReturn().getRequest().getSession(false);
        send(session,"/api/team",Map.of("name","组合测试")).andExpect(status().isOk());
        long owner=read(mvc.perform(get("/api/auth/me").session(session))).path("id").asLong();
        String path="/api/agent/batches";
        var input=Map.of("name","组合项目","visibility","PRIVATE","actions",List.of(Map.of("type","ADD_MEMBER","memberId",owner)));
        var draft=read(send(session,path,Map.of("data",input)));
        mvc.perform(get("/api/projects").session(session)).andExpect(jsonPath("$.length()").value(0));
        String url=path+"/"+draft.path("id").asText();
        send(session,url+"/confirm",Map.of("version",0)).andExpect(status().isConflict());
        for(int i=0;i<2;i++) send(session,url+"/confirm",Map.of("version",1)).andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").isNumber());
        mvc.perform(get("/api/projects").session(session)).andExpect(jsonPath("$.length()").value(1));
    }

    @Test void batchesCheckAmbiguityOnlyWhenResolvingTheRequestedStage() throws Exception {
        var owner = register("stageowner", "项目负责人");
        var member = register("stagemember", "项目成员");
        var team = read(send(owner, "/api/team", Map.of("name", "组合测试")));
        send(member, "/api/team/join", Map.of("code", team.path("inviteCode").asText())).andExpect(status().isOk());
        long first = read(mvc.perform(get("/api/auth/me").session(owner))).path("id").asLong();
        long second = read(mvc.perform(get("/api/auth/me").session(member))).path("id").asLong();
        long projectId = read(send(owner, "/api/projects", Map.of("name", "共享项目"))).path("id").asLong();
        String project = "/api/projects/" + projectId;
        long stageId = read(send(owner, project + "/stages", Map.of("name", "需求"))).path("id").asLong();
        send(owner, project + "/stages", Map.of("name", "开发")).andExpect(status().isOk());
        long taskId = read(send(owner, project + "/tasks", Map.of("title", "仅需改派", "assigneeId", first,
                "stageId", stageId))).path("id").asLong();

        String path = "/api/agent/batches";
        var create = Map.of("type", "CREATE_TASK", "memberId", first, "title", "核对", "stage", "开发");
        var ambiguous = Map.of("data", Map.of("projectId", projectId, "actions", List.of(create)));
        var before = read(send(owner, path, ambiguous));
        send(owner, project + "/stages", Map.of("name", "开发")).andExpect(status().isOk());

        var reassign = Map.of("type", "REASSIGN", "taskId", taskId, "memberId", second);
        var draft = read(send(owner, path, Map.of("data", Map.of("projectId", projectId, "actions", List.of(reassign)))));
        mvc.perform(get("/api/tasks/" + taskId).session(owner)).andExpect(jsonPath("$.assigneeId").value(first));
        send(owner, path + "/" + draft.path("id").asText() + "/confirm", Map.of("version", 1))
                .andExpect(status().isOk());
        mvc.perform(get("/api/tasks/" + taskId).session(owner)).andExpect(jsonPath("$.assigneeId").value(second));

        send(owner, path, ambiguous).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("同名阶段")));
        send(owner, path + "/" + before.path("id").asText() + "/confirm", Map.of("version", 1))
                .andExpect(status().isBadRequest());
        mvc.perform(get(project + "/tasks").session(owner)).andExpect(jsonPath("$.length()").value(1));
        var unique = Map.of("type", "CREATE_TASK", "memberId", first, "title", "核对", "stage", "需求");
        var valid = read(send(owner, path, Map.of("data", Map.of("projectId", projectId, "actions", List.of(unique)))));
        send(owner, path + "/" + valid.path("id").asText() + "/confirm", Map.of("version", 1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.taskIds.length()").value(1));
    }

    private MockHttpSession register(String username, String displayName) throws Exception {
        return (MockHttpSession) send(null, "/api/auth/register", Map.of("username", username,
                "password", "test-password", "displayName", displayName)).andExpect(status().isOk())
                .andReturn().getRequest().getSession(false);
    }

    @Test void iterationAndCycleFieldsCreatePlansRatherThanExtraTasks() throws Exception {
        var owner = draftOwner("cycleowner");
        for (String field : List.of("周期：", "迭代：", "迭代:", "## 迭代\n")) {
            String source = material(2) + field + "首版发布 2026-12-14 至 2026-12-21";
            var draft = upload(owner, source);
            String path = BASE + "/" + draft.path("id").asText();
            mvc.perform(get(path).session(owner)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.tasks.length()").value(2))
                    .andExpect(jsonPath("$.data.plans.length()").value(1))
                    .andExpect(jsonPath("$.data.plans[0].type").value("CYCLE"))
                    .andExpect(jsonPath("$.data.plans[0].start").value("2026-12-14"))
                    .andExpect(jsonPath("$.data.plans[0].end").value("2026-12-21"))
                    .andExpect(jsonPath("$.preview.blockers").isEmpty());
        }
    }

    private MockHttpSession draftOwner(String username) throws Exception {
        var owner = register(username, "王敏");
        send(owner, "/api/team", Map.of("name", "文档立项测试")).andExpect(status().isOk());
        doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(worker).execute(any());
        return owner;
    }

    private static String material(int count) {
        var source = new StringBuilder("项目名称：文档立项\n目标：项目验证\n交付物：任务清单\n验收条件：核对各项测试\n阶段：开发\n");
        for (int i = 1; i <= count; i++) source.append("任务：检查用例").append(i).append("，负责人：王敏\n");
        return source.toString();
    }

    private JsonNode upload(MockHttpSession owner, String source) throws Exception {
        var file = new org.springframework.mock.web.MockMultipartFile("file", "plan.txt", "text/plain",
                source.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return read(mvc.perform(multipart(BASE).file(file).param("synthetic", "true").session(owner).with(csrf())));
    }

    @Test void onlyOmittedTasksRaiseAPersistentSubmissionWarning() throws Exception {
        var owner = draftOwner("limitowner");
        for (int count : List.of(49, 50)) {
            var draft = upload(owner, material(count));
            mvc.perform(get(BASE + "/" + draft.path("id").asText()).session(owner))
                    .andExpect(jsonPath("$.data.tasks.length()").value(count))
                    .andExpect(jsonPath("$.preview.warnings").isEmpty())
                    .andExpect(jsonPath("$.preview.blockers").isEmpty());
        }
        var draft = upload(owner, material(51));
        String path = BASE + "/" + draft.path("id").asText();
        var current = read(mvc.perform(get(path).session(owner))
                .andExpect(jsonPath("$.data.tasks.length()").value(50))
                .andExpect(jsonPath("$.data.tasks[49].title").value("检查用例50"))
                .andExpect(jsonPath("$.preview.blockers").isEmpty())
                .andExpect(jsonPath("$.preview.warnings.length()").value(1))
                .andExpect(jsonPath("$.preview.warnings[0]").value(org.hamcrest.Matchers.containsString("任务")))
                .andExpect(jsonPath("$.preview.warnings[0]").value(org.hamcrest.Matchers.containsString("50"))));
        String warning = current.path("preview").path("warnings").get(0).asText();
        // Editing free-form notes or using an older client must not erase the extraction warning.
        var data = (tools.jackson.databind.node.ObjectNode) current.path("data");
        data.put("notes", "修订后的补充说明").remove("extractionWarning");
        var edit = Map.of("version", current.path("version").asInt(), "data", data);
        send(owner, path + "/preview", edit).andExpect(status().isOk())
                .andExpect(jsonPath("$.warnings[0]").value(warning));
        var saved = read(mvc.perform(put(path).session(owner).with(csrf()).contentType("application/json")
                .content(json.writeValueAsString(edit))).andExpect(jsonPath("$.preview.warnings[0]").value(warning))
                .andExpect(jsonPath("$.preview.planText").value(org.hamcrest.Matchers.containsString(warning))));
        mvc.perform(get("/api/projects").session(owner)).andExpect(jsonPath("$.length()").value(0));
        var submitted = read(send(owner, path + "/confirm", Map.of("version", saved.path("version").asInt(),
                "requestId", UUID.randomUUID())).andExpect(jsonPath("$.receipt.taskIds.length()").value(50)));
        mvc.perform(get("/api/projects/" + submitted.path("receipt").path("projectId").asText() + "/tasks")
                .session(owner)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(50));
    }

    @Test void extractionLimitsDistinguishDuplicateStagesAndAlternateTaskFormats() throws Exception {
        var owner = draftOwner("formatowner");
        var sections = new StringBuilder("项目名称：分类上限\n");
        for (int i = 1; i <= 50; i++) sections.append("阶段：阶段").append(i).append("\n模块：模块").append(i).append("\n");
        sections.append("阶段：阶段50\n");
        uploadWithoutPublication(owner, sections.toString()).andExpect(jsonPath("$.preview.warnings").isEmpty());
        uploadWithoutPublication(owner, sections + "阶段：阶段51\n模块：模块51")
                .andExpect(jsonPath("$.preview.warnings[0]").value(org.hamcrest.Matchers.containsString("阶段")))
                .andExpect(jsonPath("$.preview.warnings[0]").value(org.hamcrest.Matchers.containsString("计划")));
        for (String source : List.of("- 测试任务\n".repeat(51), "交付物：交付页面\n".repeat(51),
                material(49) + "王敏负责测试，李然负责复查\n负责人：李然")) {
            uploadWithoutPublication(owner, source)
                    .andExpect(jsonPath("$.data.tasks.length()").value(50))
                    .andExpect(jsonPath("$.preview.warnings[0]").value(org.hamcrest.Matchers.containsString("任务")));
        }
    }

    private ResultActions uploadWithoutPublication(MockHttpSession owner, String source) throws Exception {
        var draft = upload(owner, source);
        return mvc.perform(get(BASE + "/" + draft.path("id").asText()).session(owner)).andExpect(status().isOk());
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }
    private ResultActions send(MockHttpSession session,String path,Object body) throws Exception {
        var request=post(path).with(csrf()).contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(session==null?request:request.session(session));
    }
}
