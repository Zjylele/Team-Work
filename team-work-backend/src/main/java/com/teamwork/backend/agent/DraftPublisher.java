package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.CurrentAccount;
import com.teamwork.backend.planning.PlanningController;
import com.teamwork.backend.planning.PlanningWrites;
import com.teamwork.backend.project.ProjectService;
import com.teamwork.backend.project.ProjectTemplateService;
import com.teamwork.backend.task.TaskService;
import com.teamwork.backend.team.TeamMember;
import com.teamwork.backend.team.TeamService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class DraftPublisher {
    private final CurrentAccount account;
    private final TeamService teams;
    private final ProjectService projects;
    private final ProjectTemplateService templates;
    private final TaskService tasks;
    private final PlanningWrites plans;

    public DraftPublisher(CurrentAccount account, TeamService teams, ProjectService projects,
                          ProjectTemplateService templates, TaskService tasks, PlanningWrites plans) {
        this.account = account;
        this.teams = teams;
        this.projects = projects;
        this.templates = templates;
        this.tasks = tasks;
        this.plans = plans;
    }

    public DraftOptions options() {
        TeamMember actor = account.requireMember();
        return new DraftOptions(teams.listMembers(actor).stream()
                .map(member -> new DraftOptions.Member(member.id(), member.displayName())).toList(),
                templates.list().stream()
                        .map(template -> new DraftOptions.Template(template.id(), template.name(), templates.stages(template.id())))
                        .toList());
    }

    public DraftPreview preview(DraftData data, int version, String date) {
        TeamMember actor = account.requireMember();
        DraftOptions options = options();
        Map<Long, String> members = new HashMap<>();
        options.members().forEach(member -> members.put(member.id(), clean(member.name())));
        var blockers = new ArrayList<String>();
        var warnings = new ArrayList<String>();
        if (!data.extractionWarning().isBlank()) warnings.add(data.extractionWarning());
        var additions = new ArrayList<String>();
        if (!TeamMember.CREATOR.equals(actor.getRole())) blockers.add("只有团队创建者可以确认立项");
        checkText(blockers, "项目名称", data.name(), 64);
        if (!"PRIVATE".equals(data.visibility()) && !"SHARED".equals(data.visibility())) blockers.add("请选择项目可见性");
        var template = options.templates().stream().filter(item -> Objects.equals(item.id(), data.templateId()))
                .findFirst().orElse(null);
        if (data.templateId() != null && template == null) blockers.add("项目模板已不可用，请重新选择");
        Set<String> stages = new LinkedHashSet<>();
        if (template != null) stages.addAll(template.stages());
        Set<String> requestedStages = new HashSet<>();
        for (String raw : data.stages()) {
            String stage = clean(raw);
            checkText(blockers, "阶段名称", stage, 64);
            if (!requestedStages.add(stage)) blockers.add("阶段名称重复：" + stage);
            stages.add(stage);
        }

        String brief = "";
        if (!data.skipBrief()) {
            int start = blockers.size();
            checkText(blockers, "项目目标", data.goal(), 1000);
            checkText(blockers, "本期交付物", data.deliverables(), 1000);
            checkText(blockers, "验收条件", data.acceptance(), 1000);
            if (blockers.size() == start) brief = new ProjectService.Brief(data.goal(), data.deliverables(), data.acceptance()).content();
        }

        Map<String, DraftData.Task> byId = new LinkedHashMap<>();
        if (data.tasks().isEmpty()) blockers.add("请保留至少一项可开工任务");
        if (data.tasks().size() > DraftData.MAX_ITEMS || data.stages().size() > DraftData.MAX_ITEMS
                || data.plans().size() > DraftData.MAX_ITEMS)
            blockers.add("每份草案的任务、阶段和计划各最多 " + DraftData.MAX_ITEMS + " 项，请拆分后提交");
        for (DraftData.Task task : data.tasks()) {
            String label = "任务「" + clean(task.title()) + "」";
            if (clean(task.id()).isEmpty() || byId.putIfAbsent(task.id(), task) != null) blockers.add(label + "编号缺失或重复");
            checkText(blockers, label + "标题", task.title(), 128);
            if (clean(task.stage()).isEmpty() || !stages.contains(clean(task.stage()))) blockers.add(label + "请选择有效阶段");
            if (!members.containsKey(task.ownerId())) blockers.add(label + "请选择当前团队负责人");
            readDate(task.due(), label + "截止日期", blockers);
            if (description(task).length() > 2000) blockers.add(label + "说明超过 2000 字符");
        }

        Set<String> planIds = new HashSet<>();
        for (DraftData.Plan plan : data.plans()) {
            String label = "计划「" + clean(plan.name()) + "」";
            if (clean(plan.id()).isEmpty() || !planIds.add(plan.id())) blockers.add(label + "编号缺失或重复");
            checkText(blockers, label + "名称", plan.name(), 80);
            if (!List.of("CYCLE", "MODULE", "MILESTONE").contains(clean(plan.type()))) blockers.add(label + "类型无效");
            LocalDate start = readDate(plan.start(), label + "开始日期", blockers);
            LocalDate end = readDate(plan.end(), label + "结束日期", blockers);
            String dateError = PlanningWrites.dateError(plan.type(), start, end);
            if (dateError != null) blockers.add(label + dateError);
            if (plan.taskIds().size() > 1000) blockers.add(label + "最多可关联 1000 项任务");
            for (String id : new LinkedHashSet<>(plan.taskIds())) {
                var task = byId.get(id);
                if (task == null) {
                    blockers.add(label + "关联了已移除或不存在的任务 " + id);
                } else {
                    LocalDate due = readDate(task.due(), "", new ArrayList<>());
                    if (due != null && ((end != null && due.isAfter(end)) || (start != null && due.isBefore(start)))) {
                        warnings.add(label + "的日期范围与任务「" + clean(task.title()) + "」截止日期不一致");
                    }
                }
            }
        }

        additions.add("新建项目「" + clean(data.name()) + "」");
        for (Long id : addedMembers(data, actor)) {
            if (members.containsKey(id)) additions.add("新增普通成员「" + members.get(id) + "」（账号 " + id + "）");
        }
        additions.add("共 " + stages.size() + " 个阶段、" + data.tasks().size() + " 项任务、" + data.plans().size() + " 项计划");
        additions.add(data.skipBrief() ? "保存 1 页《项目执行计划书》" : "保存《立项说明》和《项目执行计划书》各 1 页");

        String planText = planText(data, version, date, stages, members, byId, warnings);
        if (planText.length() > 16000) blockers.add("项目执行计划书超过 16000 字符，请精简内容");
        return new DraftPreview(List.copyOf(blockers), List.copyOf(warnings), planText, brief, List.copyOf(additions));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public DraftReceipt publish(DraftData data, DraftPreview preview) {
        TeamMember actor = account.requireCreator();
        if (!preview.blockers().isEmpty()) throw new ApiException(400, "请解决草案阻塞项后再确认");
        long projectId = projects.create(actor, clean(data.name()), data.templateId(), data.visibility()).id();
        var documentIds = new ArrayList<Long>();
        if (!data.skipBrief()) {
            documentIds.add(projects.createPage(actor, projectId, "立项说明", preview.briefText()).getId());
        }

        int membersAdded = 0;
        for (Long id : addedMembers(data, actor)) {
            if (projects.addMemberIfAbsent(actor, projectId, id).added()) membersAdded++;
        }
        Map<String, Long> stages = new LinkedHashMap<>();
        projects.stages(projects.requireAccessible(projectId, actor)).forEach(stage -> stages.put(stage.name(), stage.id()));
        for (String raw : data.stages()) {
            String name = clean(raw);
            stages.computeIfAbsent(name, key -> projects.addStage(actor, projectId, key).id());
        }

        Map<String, Long> taskIds = new LinkedHashMap<>();
        for (DraftData.Task task : data.tasks()) {
            var created = tasks.create(actor, projectId, clean(task.title()), description(task),
                    task.ownerId(), stages.get(clean(task.stage())), null, clean(task.due()), null);
            taskIds.put(task.id(), created.id());
        }
        var planIds = new ArrayList<Long>();
        for (DraftData.Plan plan : data.plans()) {
            Set<Long> linkedTasks = new LinkedHashSet<>();
            for (String id : plan.taskIds()) linkedTasks.add(taskIds.get(id));
            planIds.add(plans.create(projectId, actor, new PlanningController.Form(plan.type(), clean(plan.name()), "",
                    date(plan.start()), date(plan.end()), linkedTasks)));
        }

        documentIds.add(projects.createPage(actor, projectId, "项目执行计划书", preview.planText()).getId());
        return new DraftReceipt(projectId, List.copyOf(taskIds.values()), List.copyOf(documentIds),
                membersAdded, planIds.size(), List.copyOf(planIds));
    }

    private static Set<Long> addedMembers(DraftData data, TeamMember actor) {
        Set<Long> ids = new LinkedHashSet<>();
        if ("PRIVATE".equals(data.visibility())) {
            for (DraftData.Task task : data.tasks()) {
                if (task.ownerId() != null && !task.ownerId().equals(actor.getAccountId())) ids.add(task.ownerId());
            }
        }
        return ids;
    }

    private static String planText(DraftData data, int version, String date, Set<String> stages,
                                   Map<Long, String> members, Map<String, DraftData.Task> tasks, List<String> warnings) {
        var text = new StringBuilder("# 项目执行计划书\n\n");
        text.append(clean(data.name())).append("\n\n生成日期 ").append(date).append(" · 确认版本 ").append(version).append("\n");
        if (!data.skipBrief()) text.append("\n项目目标、本期交付物和验收条件见《立项说明》。\n");
        else text.append("\n## 范围与验收\n\n目标：").append(clean(data.goal()))
                .append("\n交付物：").append(clean(data.deliverables())).append("\n验收条件：").append(clean(data.acceptance())).append("\n");

        for (String stage : stages) {
            text.append("\n## ").append(stage).append("\n");
            for (DraftData.Task task : tasks.values()) {
                if (!Objects.equals(stage, clean(task.stage()))) continue;
                text.append("\n- ").append(clean(task.title())).append(" · ")
                        .append(members.getOrDefault(task.ownerId(), "待指定")).append(" · 截止 ")
                        .append(clean(task.due()).isEmpty() ? "待安排" : task.due().strip()).append("\n");
                String details = description(task);
                if (!details.isEmpty()) text.append("  ").append(details.replace("\n", "\n  ")).append("\n");
            }
        }

        if (!data.plans().isEmpty()) text.append("\n## 计划与里程碑\n");
        for (DraftData.Plan plan : data.plans()) {
            String label = switch (clean(plan.type())) {
                case "CYCLE" -> "迭代";
                case "MODULE" -> "模块";
                case "MILESTONE" -> "里程碑";
                default -> "计划";
            };
            text.append("\n- ").append(label).append(" · ").append(clean(plan.name()))
                    .append(" · 开始 ").append(clean(plan.start())).append(" · 结束 ").append(clean(plan.end())).append("\n");
            for (String id : new LinkedHashSet<>(plan.taskIds())) {
                if (tasks.containsKey(id)) text.append("  - ").append(clean(tasks.get(id).title())).append("\n");
            }
        }
        if (!data.removed().isEmpty()) {
            text.append("\n## 已移除事项\n");
            data.removed().forEach(item -> text.append("\n- ").append(clean(item)));
            text.append("\n");
        }
        if (!warnings.isEmpty() || !clean(data.notes()).isEmpty()) {
            text.append("\n## 风险和补充说明\n");
            warnings.forEach(warning -> text.append("\n- ").append(warning));
            if (!clean(data.notes()).isEmpty()) text.append("\n\n").append(data.notes().strip()).append("\n");
        }
        return text.toString();
    }

    private static String description(DraftData.Task task) {
        var lines = new ArrayList<String>();
        if (!clean(task.source()).isEmpty()) lines.add("来源：" + task.source().strip());
        if (!clean(task.evidence()).isEmpty()) lines.add("依据：" + task.evidence().strip());
        if (!clean(task.dependency()).isEmpty()) lines.add("依赖：" + task.dependency().strip());
        return String.join("\n", lines);
    }

    private static void checkText(List<String> blockers, String label, String value, int max) {
        if (clean(value).isEmpty()) blockers.add("请填写" + label);
        else if (value.length() > max) blockers.add(label + "超过 " + max + " 字符");
    }

    private static LocalDate readDate(String value, String label, List<String> blockers) {
        try {
            return date(value);
        } catch (DateTimeParseException invalid) {
            blockers.add(label + "须为有效日期（YYYY-MM-DD）");
            return null;
        }
    }

    private static LocalDate date(String value) {
        String raw = clean(value);
        if (raw.isEmpty()) return null;
        if (!raw.matches("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}")) throw new DateTimeParseException("日期格式错误", raw, 0);
        return LocalDate.parse(raw);
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
