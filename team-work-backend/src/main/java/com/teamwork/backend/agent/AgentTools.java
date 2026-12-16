package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.project.Project;
import com.teamwork.backend.project.ProjectService;
import com.teamwork.backend.task.TaskService;
import com.teamwork.backend.team.TeamMember;
import com.teamwork.backend.team.TeamService;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class AgentTools {
    private static final Pattern WEEKDAY = Pattern.compile("(本|这|下)(?:周|星期)([一二三四五六日天])");
    private final ProjectService projects;
    private final TaskService tasks;
    private final TeamService teams;
    private final AgentQueries queries;

    public AgentTools(ProjectService projects, TaskService tasks, TeamService teams, AgentQueries queries) {
        this.projects = projects;
        this.tasks = tasks;
        this.teams = teams;
        this.queries = queries;
    }

    AgentResult query(TeamMember actor, Long pageProjectId, AgentIntent intent, LocalDate referenceDate) {
        return queries.answer(actor, pageProjectId, intent, referenceDate);
    }

    public AgentResult resolveAndExecute(TeamMember actor, Long pageProjectId, AgentIntent intent,
                                        ZoneId zone, LocalDate referenceDate) {
        Map<String, String> resolved = new HashMap<>();
        try {
            if (pageProjectId != null) projects.requireAccessible(pageProjectId, actor);
            if (intent.query()) return query(actor, pageProjectId, intent, referenceDate);
            return switch (intent.action()) {
                case "CREATE_PROJECT" -> createProject(actor, intent);
                case "ADD_MEMBER" -> addMember(actor, resolveProject(actor, pageProjectId, intent.project(), resolved), intent);
                case "CREATE_TASK", "REASSIGN" -> {
                    requireCreator(actor);
                    Project project = resolveProject(actor, pageProjectId, intent.project(), resolved);
                    projects.requireWritable(project.getId(), actor);
                    yield "CREATE_TASK".equals(intent.action())
                            ? createTask(actor, project, intent, zone == null ? null : referenceDate, resolved)
                            : reassign(actor, project, intent, resolved);
                }
                case "COMBINATION" -> combination(intent.batch(), referenceDate);
                case "CLARIFY" -> question("请明确要执行的操作及其目标。", pageProjectId, null, List.of());
                case "CLARIFY_MEMBER_LIST" -> question("请用顿号分隔成员的完整姓名，再发送加入指令。", pageProjectId, null, List.of());
                default -> new AgentResult("NO_ACTION", "没有执行写入。如需修改项目或任务，请明确指定一项操作。", List.of(), List.of());
            };
        } catch (Question question) {
            AgentResult result = question.result;
            var pending = new AgentIntent(intent.action(), resolved.getOrDefault("project", intent.project()),
                    intent.name(), intent.visibility(), resolved.getOrDefault("member", intent.member()),
                    resolved.getOrDefault("stage", intent.stage()), resolved.getOrDefault("task", intent.task()),
                    intent.title(), resolved.getOrDefault("dueDate", intent.dueDate()), intent.priority());
            return new AgentResult(result.status(), result.message(), result.choices(), result.links(), result.projectId(),
                    result.choiceField(), pending);
        }
    }

    private AgentResult combination(BatchProposal proposal, LocalDate referenceDate) {
        String message = "请打开「组合操作」，核对预填的项目和每项操作，再确认整批执行。";
        if (proposal == null) return new AgentResult("NO_ACTION", message, List.of(), List.of());

        var actions = new ArrayList<BatchProposal.Action>();
        var unclearDates = new ArrayList<Integer>();
        for (var row : proposal.actions()) {
            String due = row.due();
            try {
                due = parseDate(due, referenceDate, null);
            } catch (Question ambiguity) {
                unclearDates.add(actions.size() + 1);
            }
            actions.add(new BatchProposal.Action(row.type(), row.member(), row.stage(), row.title(), due, row.task()));
        }
        if (!unclearDates.isEmpty()) {
            message += " 请核对截止日期，涉及第 " + unclearDates.stream().map(Object::toString)
                    .collect(Collectors.joining("、")) + " 行。";
        }
        var batch = new BatchProposal(proposal.project(), proposal.name(), proposal.visibility(), List.copyOf(actions));
        return new AgentResult("NO_ACTION", message, List.of(), List.of(), null, null, null, null, batch);
    }

    private AgentResult createProject(TeamMember actor, AgentIntent intent) {
        requireCreator(actor);
        if (blank(intent.name())) throw ask("新项目叫什么名字？", null, "name", List.of());
        String visibility = blank(intent.visibility()) ? "" : intent.visibility().strip().toUpperCase(Locale.ROOT);
        visibility = switch (visibility) {
            case "PRIVATE", "私有" -> "PRIVATE";
            case "SHARED", "共享" -> "SHARED";
            default -> throw ask("请选择私有或团队共享。", null, "visibility", List.of());
        };
        var project = projects.create(actor, intent.name().strip(), null, visibility);
        String label = "PRIVATE".equals(project.visibility()) ? "私有" : "团队共享";
        return done("已创建%s项目「%s」。".formatted(label, project.name()), project.id(), "打开项目", "/projects/" + project.id());
    }

    private AgentResult addMember(TeamMember actor, Project project, AgentIntent intent) {
        Long projectId = project.getId();
        projects.requireMemberManager(actor, projectId);
        Candidate member = resolve(intent.member(), "member", "团队成员", memberCandidates(actor), projectId);
        var addition = projects.addMemberIfAbsent(actor, projectId, member.id());
        String role = switch (addition.role()) {
            case "OWNER" -> "所有者";
            case "ADMIN" -> "管理员";
            case "VIEWER" -> "只读成员";
            default -> "普通成员";
        };
        String message = addition.added()
                ? "已将「%s」添加为项目普通成员。".formatted(member.name())
                : "「%s」已在项目中，当前角色为%s。".formatted(member.name(), role);
        return done(message, projectId, "打开项目", "/projects/" + projectId);
    }

    private AgentResult createTask(TeamMember actor, Project project, AgentIntent intent, LocalDate referenceDate,
                                   Map<String, String> resolved) {
        Long projectId = project.getId();
        var stages = projects.stages(project);
        if (stages.isEmpty()) {
            return new AgentResult("FAILED", "此项目还没有阶段，请先在项目详情添加阶段。", List.of(),
                    List.of(new AgentResult.Link("打开项目", "/projects/" + projectId)), projectId, null);
        }
        List<Question> questions = new ArrayList<>();
        String title = blank(intent.title()) ? "" : intent.title().strip();
        if (title.isEmpty() || title.length() > 128) {
            questions.add(ask("请提供 128 字符以内的任务名称。", projectId, "title", List.of()));
        }
        Candidate stage = resolvePending(intent.stage(), "stage", "阶段",
                stages.stream().map(row -> new Candidate(row.id(), row.name())).toList(), projectId, resolved, questions);
        Candidate member = resolvePending(intent.member(), "member", "负责人", memberCandidates(actor),
                projectId, resolved, questions);
        String dueDate = null;
        try {
            dueDate = parseDate(intent.dueDate(), referenceDate, projectId);
            if (dueDate != null) resolved.put("dueDate", dueDate);
        } catch (Question question) {
            questions.add(question);
        }
        if (!questions.isEmpty()) throw questions.getFirst();
        String priority = blank(intent.priority()) ? null : intent.priority().strip().toUpperCase(Locale.ROOT);
        var task = tasks.create(actor, projectId, title, null, member.id(), stage.id(), priority, dueDate, null);
        String date = task.dueDate() == null ? "" : "，截止日期 " + task.dueDate();
        return taskDone("已创建任务「%s」，负责人为「%s」%s。".formatted(task.title(), task.assigneeName(), date), task);
    }

    private AgentResult reassign(TeamMember actor, Project project, AgentIntent intent, Map<String, String> resolved) {
        Long projectId = project.getId();
        Map<Long, String> stages = projects.stages(project).stream()
                .collect(Collectors.toMap(ProjectService.StageView::id, ProjectService.StageView::name));
        var rows = tasks.list(actor, projectId);
        List<Question> questions = new ArrayList<>();
        Candidate task = resolvePending(intent.task(), "task", "任务", rows.stream()
                .filter(row -> blank(intent.stage()) || matches(intent.stage(), new Candidate(row.stageId(), stages.get(row.stageId()))))
                .map(row -> new Candidate(row.id(), row.title(),
                        "%s · %s · 当前负责人 %s".formatted(row.title(), stages.getOrDefault(row.stageId(), "阶段未知"), row.assigneeName()),
                        "#" + row.id() + ":" + row.assigneeId())).toList(), projectId, resolved, questions);
        Candidate member = resolvePending(intent.member(), "member", "新负责人", memberCandidates(actor),
                projectId, resolved, questions);
        if (!questions.isEmpty()) throw questions.getFirst();
        var previous = rows.stream().filter(row -> row.id().equals(task.id())).findFirst().orElseThrow();
        var updated = tasks.reassign(actor, task.id(), previous.assigneeId(), member.id());
        String message = previous.assigneeId().equals(updated.assigneeId())
                ? "「%s」已由「%s」负责。".formatted(updated.title(), updated.assigneeName())
                : "已改派「%s」的负责人，%s → %s。".formatted(updated.title(), previous.assigneeName(), updated.assigneeName());
        return taskDone(message, updated);
    }

    private Project resolveProject(TeamMember actor, Long pageProjectId, String name, Map<String, String> resolved) {
        var visible = projects.list(actor).stream().map(row -> new Candidate(row.id(), row.name())).toList();
        Candidate page = visible.stream().filter(row -> row.id().equals(pageProjectId)).findFirst().orElse(null);
        if (page != null && (blank(name) || List.of("当前项目", "本项目", "这个项目").contains(name) || matches(name, page))) {
            resolved.put("project", page.token());
            return projects.requireAccessible(page.id(), actor);
        }
        if (page != null && !name.startsWith("#")) {
            List<Candidate> choices = new ArrayList<>();
            choices.add(page);
            visible.stream().filter(row -> matches(name, row)).forEach(choices::add);
            throw ask("指令中的项目与当前页面不同。请选择要操作的项目，或补充准确的项目名称。", null,
                    "project", choices.stream().map(Candidate::choice).toList());
        }
        Candidate project = resolve(name, "project", "项目", visible, null);
        resolved.put("project", project.token());
        return projects.requireAccessible(project.id(), actor);
    }

    private List<Candidate> memberCandidates(TeamMember actor) {
        return teams.listMembers(actor).stream().map(member -> new Candidate(member.id(), member.displayName())).toList();
    }

    Set<String> teamMemberNames(TeamMember actor) {
        return memberCandidates(actor).stream().map(Candidate::name).filter(name -> !blank(name))
                .map(String::strip).collect(Collectors.toSet());
    }

    private Candidate resolvePending(String value, String field, String label, List<Candidate> candidates, Long projectId,
                                     Map<String, String> resolved, List<Question> questions) {
        try {
            Candidate candidate = resolve(value, field, label, candidates, projectId);
            resolved.put(field, candidate.token());
            return candidate;
        } catch (Question question) {
            questions.add(question);
            return null;
        }
    }

    private Candidate resolve(String value, String field, String label, List<Candidate> candidates, Long projectId) {
        if (blank(value)) throw ask("请指定" + label + "。", projectId, field, List.of());
        List<Candidate> matched = candidates.stream().filter(candidate -> matches(value, candidate)).toList();
        if (matched.size() == 1) return matched.getFirst();
        if (matched.isEmpty()) {
            String message = value.startsWith("#") ? "所选" + label + "已变化或不可用，请重新指定。"
                    : "没有找到匹配的" + label + "，请提供准确名称。";
            throw ask(message, projectId, field, List.of());
        }
        throw ask("找到多个同名" + label + "，请选择一项。", projectId, field,
                matched.stream().map(Candidate::choice).toList());
    }

    private static boolean matches(String value, Candidate candidate) {
        return candidate.token().equals(value) || !value.startsWith("#") && Objects.equals(value.strip(), candidate.name());
    }

    private String parseDate(String value, LocalDate reference, Long projectId) {
        if (blank(value)) return null;
        String date = value.strip();
        try {
            if (date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return LocalDate.parse(date).toString();
        } catch (DateTimeParseException ignored) {
            throw ask("请提供有效的截止日期，格式为 YYYY-MM-DD。", projectId, "dueDate", List.of());
        }
        if (reference != null) {
            LocalDate resolved = switch (date) {
                case "今天", "今日" -> reference;
                case "明天", "明日" -> reference.plusDays(1);
                case "后天" -> reference.plusDays(2);
                case "月底", "月末", "本月底", "本月末" -> reference.with(TemporalAdjusters.lastDayOfMonth());
                default -> null;
            };
            if (resolved != null) return resolved.toString();
            var weekday = WEEKDAY.matcher(date);
            if (weekday.matches()) {
                int offset = "一二三四五六日天".indexOf(weekday.group(2));
                return reference.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        .plusWeeks("下".equals(weekday.group(1)) ? 1 : 0).plusDays(Math.min(6, offset)).toString();
            }
        }
        throw ask("请确认具体截止日期，格式为 YYYY-MM-DD。", projectId, "dueDate", List.of());
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static void requireCreator(TeamMember actor) {
        if (!TeamMember.CREATOR.equals(actor.getRole())) throw new ApiException(403, "只有创建者可以执行该操作");
    }

    private static Question ask(String message, Long projectId, String field, List<AgentResult.Choice> choices) {
        return new Question(question(message, projectId, field, choices));
    }

    private static AgentResult question(String message, Long projectId, String field, List<AgentResult.Choice> choices) {
        return new AgentResult("QUESTION", message, choices, List.of(), projectId, field);
    }

    private static AgentResult done(String message, Long projectId, String label, String to) {
        return new AgentResult("DONE", message, List.of(), List.of(new AgentResult.Link(label, to)), projectId, null);
    }

    private static AgentResult taskDone(String message, TaskService.TaskView task) {
        return new AgentResult("DONE", message, List.of(), List.of(new AgentResult.Link("打开任务", "/tasks/" + task.id())),
                task.projectId(), null, null, "#" + task.id() + ":" + task.assigneeId());
    }

    private record Candidate(Long id, String name, String label, String token) {
        Candidate(Long id, String name) {
            this(id, name, name, "#" + id);
        }

        AgentResult.Choice choice() {
            return new AgentResult.Choice(token, label + "（#" + id + "）");
        }
    }

    private static class Question extends RuntimeException {
        private final AgentResult result;

        Question(AgentResult result) {
            this.result = result;
        }
    }
}
