package com.teamwork.backend.agent;

import com.teamwork.backend.project.ProjectService;
import com.teamwork.backend.project.ProjectService.ProjectView;
import com.teamwork.backend.task.TaskItem;
import com.teamwork.backend.task.TaskService;
import com.teamwork.backend.task.TaskService.TaskView;
import com.teamwork.backend.team.TeamMember;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
class AgentQueries {
    private static final int MAX_ITEMS = 20;
    private static final int UPCOMING_DAYS = 7;
    private static final List<String> CURRENT = List.of("当前项目", "本项目", "这个项目");
    private static final List<String> ALL = List.of("全部项目", "所有项目", "跨项目");
    private static final Comparator<TaskView> BY_DUE_DATE = Comparator.comparing(TaskView::dueDate,
            Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(TaskView::id);

    private final ProjectService projects;
    private final TaskService tasks;

    AgentQueries(ProjectService projects, TaskService tasks) {
        this.projects = projects;
        this.tasks = tasks;
    }

    AgentResult answer(TeamMember actor, Long page, AgentIntent intent, LocalDate today) {
        List<ProjectView> visible = projects.list(actor);
        if ("QUERY_COUNT".equals(intent.action())) {
            return answer("当前团队中你可以查看 %d 个项目。".formatted(visible.size()), List.of(), null, intent);
        }
        if ("QUERY_PROJECTS".equals(intent.action())) {
            String message = "当前团队中你可以查看 %d 个项目。".formatted(visible.size());
            return answer(withLines(message, visible.stream().limit(MAX_ITEMS).map(ProjectView::name).toList(), visible.size()),
                    visible.stream().limit(MAX_ITEMS).map(AgentQueries::projectLink).toList(), null, intent);
        }

        String project = intent.project();
        Long scopeId = null;
        List<ProjectView> scope = visible;
        if (project == null && page != null || project != null && !ALL.contains(project)) {
            boolean current = project == null || CURRENT.contains(project);
            scope = visible.stream().filter(row -> current ? row.id().equals(page)
                    : project.startsWith("#") ? ("#" + row.id()).equals(project) : row.name().equals(project)).toList();
            if (scope.size() != 1) {
                String message = scope.isEmpty() ? "请提供一个可查看的项目名称。" : "找到多个同名项目，请选择一项。";
                var choices = scope.stream().map(row -> new AgentResult.Choice("#" + row.id(),
                        "%s（#%d）".formatted(row.name(), row.id()))).toList();
                return new AgentResult("QUESTION", message, choices, List.of(), null, "project", intent);
            }
            scopeId = scope.getFirst().id();
        }
        var filter = new AgentIntent(intent.action(), scopeId == null ? "全部项目" : "#" + scopeId,
                null, null, intent.member(), null, intent.task(), null, null, null);
        Map<Long, List<TaskView>> byProject = new LinkedHashMap<>();
        Map<Long, String> names = new LinkedHashMap<>();
        for (ProjectView row : scope) {
            names.put(row.id(), row.name());
            byProject.put(row.id(), tasks.list(actor, row.id()).stream()
                    .filter(task -> contains(task.title(), intent.task()))
                    .filter(task -> "QUERY_MINE".equals(intent.action()) || contains(task.assigneeName(), intent.member()))
                    .toList());
        }
        List<TaskView> selected = byProject.values().stream().flatMap(List::stream).sorted(BY_DUE_DATE).toList();
        List<TaskView> open = selected.stream().filter(AgentQueries::open).toList();
        String scopeLabel = scopeId == null ? "可见项目" : "项目「" + names.get(scopeId) + "」";

        return switch (intent.action()) {
            case "QUERY_PROGRESS" -> progress(scope, byProject, scopeId, filter);
            case "QUERY_OPEN" -> taskAnswer(scopeLabel + "中的待办", open, names, scopeId, filter);
            case "QUERY_MINE" -> taskAnswer(scopeLabel + "中我的待办", open.stream()
                    .filter(task -> Objects.equals(actor.getAccountId(), task.assigneeId())).toList(), names, scopeId, filter);
            case "QUERY_OVERDUE" -> taskAnswer(scopeLabel + "中截至 " + today + " 的逾期未完成任务",
                    open.stream().filter(task -> overdue(task, today)).toList(), names, scopeId, filter);
            case "QUERY_UPCOMING" -> taskAnswer(scopeLabel + "中 " + today + " 至 " + today.plusDays(UPCOMING_DAYS)
                            + " 到期的未完成任务", open.stream().filter(task -> upcoming(task, today)).toList(), names, scopeId, filter);
            case "QUERY_WORKLOAD" -> workload(scopeLabel, selected, scopeId, filter);
            case "QUERY_ADVICE" -> advice(scopeLabel, open, today, names, scopeId, filter);
            case "QUERY_TASKS" -> taskAnswer(scopeLabel + "中匹配的任务", selected, names, scopeId, filter);
            default -> new AgentResult("NO_ACTION", "请选择要查询的项目或任务信息。", List.of(), List.of());
        };
    }

    private static AgentResult progress(List<ProjectView> scope, Map<Long, List<TaskView>> tasks,
                                        Long scopeId, AgentIntent filter) {
        var rows = scope.stream().limit(MAX_ITEMS).map(project -> {
            List<TaskView> projectTasks = tasks.get(project.id());
            long done = projectTasks.stream().filter(task -> !open(task)).count();
            long doing = projectTasks.stream().filter(task -> TaskItem.DOING.equals(task.status())).count();
            long review = projectTasks.stream().filter(task -> "REVIEW".equals(task.status())).count();
            long todo = projectTasks.size() - done - doing - review;
            return "%s：已完成 %d/%d，待办 %d，进行中 %d，待审核 %d。"
                    .formatted(project.name(), done, projectTasks.size(), todo, doing, review);
        }).toList();
        return answer(withLines("共有 %d 个可查看项目符合查询条件。".formatted(scope.size()), rows, scope.size()),
                scope.stream().limit(MAX_ITEMS).map(AgentQueries::projectLink).toList(), scopeId, filter);
    }

    private static AgentResult workload(String scope, List<TaskView> selected, Long scopeId, AgentIntent filter) {
        var assigned = selected.stream().collect(Collectors.groupingBy(TaskView::assigneeId, LinkedHashMap::new,
                Collectors.toList()));
        var rows = assigned.values().stream().limit(MAX_ITEMS).map(items -> {
            long openCount = items.stream().filter(AgentQueries::open).count();
            String name = items.getFirst().assigneeName();
            if (name == null || name.isBlank()) name = "成员 #" + items.getFirst().assigneeId();
            return "%s：未完成 %d 项，已完成 %d 项。".formatted(name, openCount, items.size() - openCount);
        }).toList();
        return answer(withLines("%s中有 %d 位成员关联 %d 项任务。".formatted(scope, assigned.size(), selected.size()),
                rows, assigned.size()), List.of(), scopeId, filter);
    }

    private static AgentResult advice(String scope, List<TaskView> open, LocalDate today, Map<Long, String> names,
                                      Long scopeId, AgentIntent filter) {
        long overdueCount = open.stream().filter(task -> overdue(task, today)).count();
        long upcomingCount = open.stream().filter(task -> upcoming(task, today)).count();
        String summary = "%s共有 %d 项未完成，其中 %d 项逾期、%d 项在未来 7 天内到期（含今天）。"
                .formatted(scope, open.size(), overdueCount, upcomingCount);
        if (open.isEmpty()) return answer(summary, List.of(), scopeId, filter);
        String next = overdueCount > 0 ? "先与逾期任务负责人确认阻塞和新的交付日期。"
                : upcomingCount > 0 ? "先确认即将到期任务的交付和验收安排。"
                : "优先核对高优先级任务的下一步和截止日期。";
        List<TaskView> queue = open.stream().sorted(Comparator.comparingInt((TaskView task) -> {
            if (overdue(task, today)) return 0;
            if (upcoming(task, today)) return 1;
            return "URGENT".equals(task.priority()) || "HIGH".equals(task.priority()) ? 2 : 3;
        }).thenComparing(BY_DUE_DATE)).limit(5).toList();
        return answer(withLines(summary + "\n" + next, queue.stream().map(task -> taskLine(task, names)).toList(),
                open.size()), queue.stream().map(AgentQueries::taskLink).toList(), scopeId, filter);
    }

    private static AgentResult taskAnswer(String label, List<TaskView> items, Map<Long, String> names,
                                          Long scopeId, AgentIntent filter) {
        var sample = items.stream().limit(MAX_ITEMS).toList();
        return answer(withLines("%s共有 %d 项。".formatted(label, items.size()),
                sample.stream().map(task -> taskLine(task, names)).toList(), items.size()),
                sample.stream().map(AgentQueries::taskLink).toList(), scopeId, filter);
    }

    private static String taskLine(TaskView task, Map<Long, String> names) {
        String status = switch (task.status()) {
            case TaskItem.DONE -> "已完成";
            case TaskItem.DOING -> "进行中";
            case "REVIEW" -> "待审核";
            default -> "待办";
        };
        String due = task.dueDate() == null ? "" : " · 截止 " + task.dueDate();
        String assignee = task.assigneeName() == null || task.assigneeName().isBlank() ? "" : " · " + task.assigneeName();
        return "%s · %s · %s%s%s".formatted(names.get(task.projectId()), task.title(), status, assignee, due);
    }

    private static String withLines(String summary, List<String> rows, int total) {
        return summary + (rows.isEmpty() ? "" : "\n- " + String.join("\n- ", rows))
                + (rows.size() < total ? "\n显示前 %d 项。".formatted(rows.size()) : "");
    }

    private static AgentResult answer(String text, List<AgentResult.Link> links, Long project, AgentIntent filter) {
        return new AgentResult("ANSWER", text, List.of(), links, project, null, filter);
    }

    private static AgentResult.Link projectLink(ProjectView project) {
        return new AgentResult.Link(project.name(), "/projects/" + project.id());
    }

    private static AgentResult.Link taskLink(TaskView task) {
        return new AgentResult.Link(task.title(), "/tasks/" + task.id());
    }

    private static boolean contains(String value, String filter) {
        return filter == null || value != null && value.toLowerCase(Locale.ROOT).contains(filter.toLowerCase(Locale.ROOT));
    }

    private static boolean open(TaskView task) { return !TaskItem.DONE.equals(task.status()); }

    private static boolean overdue(TaskView task, LocalDate today) {
        return task.dueDate() != null && task.dueDate().isBefore(today);
    }

    private static boolean upcoming(TaskView task, LocalDate today) {
        return task.dueDate() != null && !task.dueDate().isBefore(today) && !task.dueDate().isAfter(today.plusDays(UPCOMING_DAYS));
    }
}
