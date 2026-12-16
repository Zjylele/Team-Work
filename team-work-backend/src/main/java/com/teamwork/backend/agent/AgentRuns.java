package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.CurrentAccount;
import com.teamwork.backend.project.ProjectService;
import com.teamwork.backend.team.TeamMember;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.teamwork.backend.agent.AgentController.Request;
import static com.teamwork.backend.agent.AgentController.Response;
import static com.teamwork.backend.agent.AgentRunStore.Run;
import static com.teamwork.backend.agent.AgentRunStore.Scope;

@Service
class AgentRuns {
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final Duration QUESTION_LIFETIME = Duration.ofMinutes(30);
    private static final Pattern QUOTED_TEXT = Pattern.compile("“[^”]*”|‘[^’]*’|「[^」]*」|『[^』]*』|\"[^\"]*\"|'[^']*'");
    private static final Pattern READ_ONLY = Pattern.compile("(?:不要|不用|无需|请勿|不必|禁止|别|不)\\s*(?:实际|帮我|进行|做|任何)*\\s*(?:执行|修改|更改|变更|写入|操作|创建|添加|改派|动)|(?:只|仅)(?:需要|需|想)?\\s*(?:查询|查看|看一下|统计|列出)|只读");
    private static final Pattern READ_REQUEST = Pattern.compile("^(?:请|帮我|请帮我|想|我想|我只想|我只要|麻烦你?)*\\s*(?:查询|查看|查一下|查下|列出|统计|看看|看一下|告诉我)|(?:几个|多少)(?:个)?项目|项目(?:数量|有几个|有多少|列表)|(?:谁负责|进度如何|有哪些任务|有哪些项目|有没有逾期)");
    private static final Pattern PROJECT_COUNT = Pattern.compile("(?:几个|多少)\\s*(?:个)?\\s*项目|项目(?:总数|数量|有几个|有多少)");
    private static final Pattern PROJECT_LIST = Pattern.compile("(?:列出|查看)\\s*(?:所有|全部|可见|当前团队的|当前可以查看的)?\\s*项目(?:列表)?|有哪些项目|项目列表");
    private static final Pattern CURRENT_PROGRESS = Pattern.compile("^(?:请问\\s*)?(?:(?:当前|这个|本)\\s*)?项目\\s*(?:的\\s*)?(?:进度|进展)\\s*(?:怎么样|怎样|如何|到哪了)[。？?！!\\s]*$");
    private static final Pattern CURRENT_TODOS = Pattern.compile("^(?:请问\\s*)?(?:(?:当前|这个|本)\\s*)?项目\\s*(?:还有|有)(?:哪些|什么)\\s*(?:未完成的?任务|待办(?:任务)?)[。？?！!\\s]*$");
    private static final Pattern MULTIPLE_MEMBERS = Pattern.compile("^(?:请帮我|请|帮我)?\\s*(?:把|将)\\s*(?<members>.+?)"
            + "\\s*(?<plural>都|一起)?\\s*(?:加入|加到|添加到|添加至)\\s*"
            + "(?:(?:项目\\s*)?[‘“「\"'](?<quoted>[^’”」\"']+)[’”」\"']\\s*(?:项目)?|"
            + "(?<plain>[^‘’“”「」\"'，,。；;！？!?]+?)(?:项目)?)[。！!\\s]*$");
    private static final Pattern MEMBER_PUNCTUATION = Pattern.compile("[、，,]");
    private static final Pattern MEMBER_CONJUNCTION = Pattern.compile("\\s*(?:以及|和|与|及)\\s*");
    private final AgentRunStore store;
    private final AgentModel model;
    private final ModelSettings settings;
    private final AgentTools tools;
    private final CurrentAccount account;
    private final ProjectService projects;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    AgentRuns(AgentRunStore store, AgentModel model, ModelSettings settings, AgentTools tools, CurrentAccount account,
              ProjectService projects, TransactionTemplate transactions, ObjectMapper json) {
        this.store = store;
        this.model = model;
        this.settings = settings;
        this.tools = tools;
        this.account = account;
        this.projects = projects;
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactions.getTransactionManager()));
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = json;
    }

    Response submit(Request request) {
        TeamMember actor = account.requireMember();
        return AgentMembershipScope.capture(actor).call(() -> submit(actor, request));
    }

    private Response submit(TeamMember actor, Request request) {
        if (!settings.enabled()) throw new ApiException(403, "团队已暂停智能体，仍可查询历史回执");
        String message = request.message() == null ? "" : request.message().strip();
        if (message.isEmpty() && request.choiceId() == null) {
            throw new ApiException(400, "请输入操作指令");
        }
        ZoneId zone;
        try {
            zone = ZoneId.of(request.timeZone());
        } catch (DateTimeException ex) {
            throw new ApiException(400, "无法识别时区，请刷新页面后重试");
        }
        checkProject(actor, request.projectId());
        Scope scope = scope(actor, request.projectId());
        String hash = digest(json.writeValueAsString(request));
        Claim claim;
        try {
            claim = transactions.execute(tx -> reserve(actor, scope, request, hash, zone));
        } catch (DuplicateKeyException ex) {
            throw new ApiException(409, "请求编号已在另一项目下使用");
        }
        if (claim.existing() != null) return response(request.requestId(), claim.existing(), actor);

        AgentIntent intent;
        try {
            intent = interpret(actor, request, message, claim);
        } catch (AgentModel.ProviderException ex) {
            return fail(actor, scope, request.requestId(), claim, "RETRY", "模型暂时未能处理请求，可以重试。");
        }

        try {
            return transactions.execute(tx -> finish(actor, scope, request, claim, intent, zone));
        } catch (ApiException ex) {
            return fail(actor, scope, request.requestId(), claim, "FAILED", ex.getMessage());
        }
    }

    Response read(UUID id) {
        TeamMember actor = account.requireMember();
        return response(id, requireRun(scope(actor, null), id), actor);
    }

    void cancel(UUID id) {
        TeamMember actor = account.requireMember();
        Run run = requireRun(scope(actor, null), id);
        Scope scope = new Scope(actor.getTeamId(), actor.getAccountId(), run.page());
        transactions.executeWithoutResult(tx -> {
            TeamMember locked = settings.lockActor(actor, false);
            store.lockScope(scope);
            Run current = requireRun(scope, id);
            response(id, current, locked);
            if (List.of("PROCESSING", "QUESTION", "RETRY").contains(current.status())) {
                AgentResult canceled = result("NO_ACTION", "已取消本次指令。");
                save(scope, id, current.attempt(), canceled.status(), null, canceled);
            }
        });
    }

    private Claim reserve(TeamMember actor, Scope scope, Request request, String hash, ZoneId zone) {
        actor = settings.lockActor(actor, false);
        UUID id = request.requestId();
        UUID head = store.lockScope(scope);
        Run existing = store.find(scope, id);
        if (existing != null && (!existing.hash().equals(hash) || existing.page() != scope.page())) {
            throw new ApiException(409, "该请求编号已用于其他指令");
        }
        if (existing != null && (!canRetry(existing) || !id.equals(head))) {
            return new Claim(null, null, null, null, null, existing);
        }

        Run previous = request.previousRunId() == null ? null : requireRun(scope, request.previousRunId());
        if (previous != null) {
            if (previous.page() != scope.page() || (existing == null && !request.previousRunId().equals(head))
                    || !List.of("QUESTION", "DONE").contains(previous.status()) || expired(previous, QUESTION_LIFETIME)) {
                throw new ApiException(409, "此前的补问已结束，请重新发起指令");
            }
        }
        boolean answering = previous != null && "QUESTION".equals(previous.status());
        AgentResult question = answering ? readResult(previous) : null;
        AgentResult reference = previous != null && !answering ? readResult(previous) : null;
        AgentIntent pending = answering ? json.readValue(previous.pending(), AgentIntent.class) : null;
        if (answering && pending.query()) {
            checkProject(actor, request.projectId());
            checkProject(actor, question.projectId());
            question = visibleQueryQuestion(actor, question);
        } else if (previous != null) {
            response(request.previousRunId(), previous, actor);
        }
        if (request.choiceId() != null && (question == null || question.choiceField() == null
                || question.choices().stream().noneMatch(option -> option.id().equals(request.choiceId())))) {
            throw new ApiException(400, "请选择本次补问列出的候选项");
        }
        if (request.choiceId() == null && !model.isAvailable()) {
            throw new ApiException(503, "请由团队创建者在智能体管理中配置可用的对话模型");
        }

        LocalDate date = existing != null ? existing.date() : answering ? previous.date() : LocalDate.now(zone);
        String attempt = UUID.randomUUID().toString();
        if (existing == null) {
            store.insert(scope, id, hash, request.previousRunId(), date, attempt);
            store.setLatest(scope, id);
        } else {
            store.update(scope, id, attempt, "PROCESSING", null, null);
        }
        return new Claim(attempt, date, pending, question, reference, null);
    }

    private AgentIntent interpret(TeamMember actor, Request request, String message, Claim claim) {
        String field = claim.question() == null ? null : claim.question().choiceField();
        String unquoted = QUOTED_TEXT.matcher(message).replaceAll(" ◯ ");
        String shortQuery = shortQueryAction(message);
        boolean readOnly = shortQuery != null || READ_ONLY.matcher(unquoted).find() || READ_REQUEST.matcher(unquoted).find();
        if (request.choiceId() != null) {
            return readOnly && !claim.pending().query() ? readFallback(unquoted)
                    : merge(claim.pending(), null, field, request.choiceId());
        }
        if (claim.question() != null && !claim.question().choices().isEmpty()) {
            String selected = typedChoice(message, claim.question().choices());
            if (selected != null) return readOnly && !claim.pending().query() ? readFallback(unquoted)
                    : merge(claim.pending(), null, field, selected);
            if (!readOnly) return null;
        }

        if (shortQuery != null) return emptyIntent(shortQuery);
        AgentIntent multiple = readOnly ? null : expandMemberAddition(actor, message);
        if (multiple != null) return multiple;

        // Selected object tokens only travel between the server and the UI. The provider sees field names.
        AgentIntent proposed = model.interpret(message, withoutTokens(claim.pending()));
        if (proposed == null || proposed.action() == null) throw new AgentModel.ProviderException();
        proposed = withoutTokens(proposed);
        if (readOnly && !proposed.query()) return readFallback(unquoted);
        if (proposed.query() && (claim.pending() == null || !claim.pending().query() || readOnly)) {
            return withReference(proposed, claim.reference(), request.projectId());
        }
        if ("NO_ACTION".equals(proposed.action()) || "COMBINATION".equals(proposed.action())) {
            return withReference(proposed, claim.reference(), request.projectId());
        }
        if (AgentCommandText.requestsWrite(proposed.action(), unquoted, proposed.project())) {
            return withReference(proposed, claim.reference(), request.projectId());
        }
        if (claim.pending() == null || claim.pending().action().startsWith("CLARIFY")) {
            return AgentCommandText.writes(proposed.action()) ? emptyIntent("CLARIFY")
                    : withReference(proposed, claim.reference(), request.projectId());
        }
        if (AgentCommandText.writes(claim.pending().action())) {
            if (!claim.pending().action().equals(proposed.action())) return null;
            String value = fieldValue(proposed, field);
            if (!AgentCommandText.answersWriteField(field, message, value)) return null;
            return merge(claim.pending(), null, field, value);
        }
        if (!claim.pending().action().equals(proposed.action()) && !"CLARIFY".equals(proposed.action())) {
            return emptyIntent("NO_ACTION");
        }
        String value = fieldValue(proposed, field);
        if (value == null || value.isBlank()) return null;
        return merge(claim.pending(), proposed, field, null);
    }

    private static AgentIntent readFallback(String message) {
        String shortQuery = shortQueryAction(message);
        if (shortQuery != null) return emptyIntent(shortQuery);
        return emptyIntent(PROJECT_COUNT.matcher(message).find() ? "QUERY_COUNT"
                : PROJECT_LIST.matcher(message).find() ? "QUERY_PROJECTS" : "NO_ACTION");
    }

    private static String shortQueryAction(String message) {
        if (CURRENT_PROGRESS.matcher(message).matches()) return "QUERY_PROGRESS";
        if (CURRENT_TODOS.matcher(message).matches()) return "QUERY_OPEN";
        return switch (message.replaceFirst("[。？?！!]+$", "").strip()) {
            case "项目数", "项目数量", "项目总数" -> "QUERY_COUNT";
            case "项目列表" -> "QUERY_PROJECTS";
            case "进度", "项目进度" -> "QUERY_PROGRESS";
            case "我的待办", "我的任务" -> "QUERY_MINE";
            case "逾期", "逾期任务" -> "QUERY_OVERDUE";
            case "即将到期", "即将到期任务" -> "QUERY_UPCOMING";
            case "工作量", "成员工作量" -> "QUERY_WORKLOAD";
            case "建议", "推进建议", "项目建议" -> "QUERY_ADVICE";
            case "任务列表", "任务搜索" -> "QUERY_TASKS";
            default -> null;
        };
    }

    private static AgentIntent emptyIntent(String action) {
        return new AgentIntent(action, null, null, null, null, null, null, null, null, null);
    }

    private AgentIntent expandMemberAddition(TeamMember actor, String message) {
        var match = MULTIPLE_MEMBERS.matcher(message);
        if (!match.matches()) return null;
        List<String> members = new ArrayList<>();
        String[] groups = MEMBER_PUNCTUATION.split(match.group("members"), -1);
        boolean plural = match.group("plural") != null;
        if (!plural && groups.length == 1 && !MEMBER_CONJUNCTION.matcher(groups[0]).find()) return null;
        Set<String> roster = tools.teamMemberNames(actor);
        for (String raw : groups) {
            String group = raw.strip();
            if (group.isEmpty() || group.startsWith("#")) return emptyIntent("CLARIFY_MEMBER_LIST");
            if (groups.length > 1 && roster.contains(group)) {
                members.add(group);
                continue;
            }
            List<List<String>> partitions = memberPartitions(group, roster);
            if (partitions.size() > 1) return emptyIntent("CLARIFY_MEMBER_LIST");
            if (partitions.size() == 1) {
                members.addAll(partitions.getFirst());
            } else if (groups.length > 1) {
                members.add(group);
            } else if (plural) {
                members.addAll(unmatchedMemberPair(group, roster));
            }
        }
        String project = Objects.requireNonNullElseGet(match.group("quoted"), () -> match.group("plain")).strip();
        if (!plural && members.size() == 1) return null;
        if (members.size() < 2 || members.size() > 50 || project.startsWith("#")) {
            return emptyIntent("CLARIFY_MEMBER_LIST");
        }
        var batch = new BatchProposal(project, null, null, members.stream()
                .map(member -> new BatchProposal.Action("ADD_MEMBER", member, null, null, null, null)).toList());
        return new AgentIntent("COMBINATION", batch.project(), null, null, null, null, null, null, null, null, batch);
    }

    private static List<List<String>> memberPartitions(String text, Set<String> roster) {
        // Two viable partitions are enough to know that choosing one would be unsafe.
        var suffixes = new HashMap<Integer, List<List<String>>>();
        suffixes.put(text.length(), List.of(List.of()));
        for (int start = text.length() - 1; start >= 0; start--) {
            List<List<String>> partitions = new ArrayList<>(2);
            for (String name : roster) {
                if (!text.startsWith(name, start)) continue;
                int end = start + name.length();
                if (end < text.length()) {
                    var separator = MEMBER_CONJUNCTION.matcher(text).region(end, text.length());
                    if (!separator.lookingAt() || separator.end() == text.length()) continue;
                    end = separator.end();
                }
                for (List<String> suffix : suffixes.getOrDefault(end, List.of())) {
                    List<String> partition = new ArrayList<>(suffix.size() + 1);
                    partition.add(name);
                    partition.addAll(suffix);
                    partitions.add(partition);
                    if (partitions.size() == 2) break;
                }
                if (partitions.size() == 2) break;
            }
            if (!partitions.isEmpty()) suffixes.put(start, partitions);
        }
        return suffixes.getOrDefault(0, List.of());
    }

    private static List<String> unmatchedMemberPair(String text, Set<String> roster) {
        var separator = MEMBER_CONJUNCTION.matcher(text);
        if (!separator.find()) return List.of();
        String first = text.substring(0, separator.start()).strip();
        String second = text.substring(separator.end()).strip();
        if (separator.find() || !couldBeCompleteName(first, roster) || !couldBeCompleteName(second, roster)) {
            return List.of();
        }
        return List.of(first, second);
    }

    private static boolean couldBeCompleteName(String name, Set<String> roster) {
        return !name.startsWith("#") && (roster.contains(name) || name.codePointCount(0, name.length()) >= 2);
    }

    private static String typedChoice(String message, List<AgentResult.Choice> choices) {
        for (int index = 0; index < choices.size(); index++) {
            var choice = choices.get(index);
            if (message.equals(choice.label()) || message.equals("第" + (index + 1) + "项")) return choice.id();
        }
        return null;
    }

    private Response finish(TeamMember origin, Scope scope, Request request, Claim claim, AgentIntent intent, ZoneId zone) {
        TeamMember actor = settings.lockActor(origin, false);
        UUID id = request.requestId();
        UUID head = store.lockScope(scope);
        Run live = requireRun(scope, id);
        if (!claim.attempt().equals(live.attempt()) || !"PROCESSING".equals(live.status())) {
            return response(id, live, actor);
        }
        if (!id.equals(head)) {
            AgentResult superseded = result("NO_ACTION", "已有更新的指令，本次操作已结束。");
            save(scope, id, claim.attempt(), superseded.status(), null, superseded);
            return view(id, superseded);
        }
        if (expired(live, LEASE)) {
            AgentResult retry = result("RETRY", "请求处理超时，可以重试。");
            save(scope, id, claim.attempt(), retry.status(), null, retry);
            return view(id, retry);
        }
        checkProject(actor, request.projectId());
        if (claim.question() != null) checkProject(actor, claim.question().projectId());
        if (claim.reference() != null) checkProject(actor, claim.reference().projectId());
        if (!settings.enabled()) throw new ApiException(403, "团队已暂停智能体，本次操作未执行");
        AgentResult outcome;
        if (intent != null) {
            outcome = tools.resolveAndExecute(actor, request.projectId(), intent, zone, claim.date());
        } else {
            outcome = claim.pending().query() ? visibleQueryQuestion(actor, claim.question()) : claim.question();
        }
        boolean answer = "ANSWER".equals(outcome.status());
        AgentIntent pending = switch (outcome.status()) {
            case "QUESTION" -> Objects.requireNonNullElse(outcome.pendingIntent(), intent == null ? claim.pending() : intent);
            case "ANSWER" -> outcome.pendingIntent();
            default -> null;
        };
        var stored = answer ? new AgentResult("ANSWER", "", List.of(), List.of(), outcome.projectId(), null)
                : new AgentResult(outcome.status(), outcome.message(), outcome.choices(), outcome.links(),
                        outcome.projectId(), outcome.choiceField(), null, outcome.taskReference(), outcome.batch());
        save(scope, id, claim.attempt(), outcome.status(), pending, stored);
        return view(id, outcome);
    }

    private Response fail(TeamMember origin, Scope scope, UUID id, Claim claim, String status, String message) {
        return transactions.execute(tx -> {
            TeamMember actor = settings.lockActor(origin, false);
            store.lockScope(scope);
            Run run = requireRun(scope, id);
            if (claim.attempt().equals(run.attempt()) && "PROCESSING".equals(run.status())) {
                AgentResult failed = result(status, message);
                save(scope, id, claim.attempt(), status, null, failed);
                return response(id, requireRun(scope, id), actor);
            }
            return response(id, run, actor);
        });
    }

    private Response response(UUID id, Run run, TeamMember actor) {
        Long page = run.page() == 0 ? null : run.page();
        checkProject(actor, page);
        AgentResult outcome = readResult(run);
        if (outcome != null) checkProject(actor, outcome.projectId());
        if ("ANSWER".equals(run.status()) && run.pending() != null) {
            var filter = json.readValue(run.pending(), AgentIntent.class);
            return view(id, tools.query(actor, page, filter, run.date()));
        }
        if ("QUESTION".equals(run.status()) && expired(run, QUESTION_LIFETIME)) {
            return view(id, result("NO_ACTION", "补问已过期，请重新发起指令。"));
        }
        if ("PROCESSING".equals(run.status()) && expired(run, LEASE)) {
            return view(id, result("RETRY", "请求处理超时，可以重试。"));
        }
        if (outcome != null && "project".equals(outcome.choiceField())) {
            if ("QUESTION".equals(run.status()) && run.pending() != null
                    && json.readValue(run.pending(), AgentIntent.class).query()) {
                return view(id, visibleQueryQuestion(actor, outcome));
            }
            for (var choice : outcome.choices()) {
                checkProject(actor, Long.valueOf(choice.id().substring(1)));
            }
        }
        return view(id, outcome == null ? result("PROCESSING", "正在处理指令。") : outcome);
    }

    private AgentResult visibleQueryQuestion(TeamMember actor, AgentResult question) {
        if (question.choices().isEmpty()) return question;
        var currentProjects = projects.list(actor).stream().collect(Collectors.toMap(
                project -> "#" + project.id(), ProjectService.ProjectView::name));
        var choices = question.choices().stream().filter(choice -> currentProjects.containsKey(choice.id()))
                .map(choice -> new AgentResult.Choice(choice.id(), "%s（%s）".formatted(
                        currentProjects.get(choice.id()), choice.id()))).toList();
        if (choices.equals(question.choices())) return question;
        String message = choices.isEmpty() ? "请提供一个可查看的项目名称。" : "请选择仍可查看的项目。";
        return new AgentResult(question.status(), message, choices, question.links(), question.projectId(),
                question.choiceField());
    }

    private AgentResult readResult(Run run) {
        return run.result() == null ? null : json.readValue(run.result(), AgentResult.class);
    }

    private void save(Scope scope, UUID id, String attempt, String status, AgentIntent pending, AgentResult result) {
        store.update(scope, id, attempt, status, pending == null ? null : json.writeValueAsString(pending),
                json.writeValueAsString(result));
    }

    private Run requireRun(Scope scope, UUID id) {
        Run run = store.find(scope, id);
        if (run == null) throw new ApiException(404, "指令不存在");
        return run;
    }

    private void checkProject(TeamMember actor, Long id) {
        if (id != null) projects.requireAccessible(id, actor);
    }

    private static Scope scope(TeamMember actor, Long page) {
        return new Scope(actor.getTeamId(), actor.getAccountId(), page == null ? 0 : page);
    }

    private static boolean canRetry(Run run) {
        return "RETRY".equals(run.status()) || ("PROCESSING".equals(run.status()) && expired(run, LEASE));
    }

    private static boolean expired(Run run, Duration timeout) {
        return run.updatedAt().plus(timeout).isBefore(Instant.now());
    }

    private static AgentResult result(String status, String message) {
        return new AgentResult(status, message, List.of(), List.of());
    }

    private static Response view(UUID id, AgentResult value) {
        return new Response(id, value.status(), value.message(), value.choices(), value.links(), value.batch());
    }

    private static AgentIntent withoutTokens(AgentIntent value) {
        if (value == null) return null;
        return new AgentIntent(value.action(), literal(value.project()), value.name(), value.visibility(),
                literal(value.member()), literal(value.stage()), literal(value.task()), value.title(),
                value.dueDate(), value.priority(), value.batch());
    }

    private static String literal(String value) {
        return value != null && value.strip().startsWith("#") ? null : value;
    }

    private static AgentIntent withReference(AgentIntent value, AgentResult last, Long page) {
        if (last == null || last.projectId() == null) return value;
        String project = value.project();
        if ("刚才那个项目".equals(project) || (page == null && "这个项目".equals(project))) {
            project = "#" + last.projectId();
        }
        String task = value.task();
        if ("REASSIGN".equals(value.action()) && List.of("刚才那项", "刚才的任务", "刚才那项任务").contains(Objects.toString(task, ""))) {
            task = last.taskReference();
            if (task != null && project == null) project = "#" + last.projectId();
        }
        return new AgentIntent(value.action(), project, value.name(), value.visibility(), value.member(), value.stage(),
                task, value.title(), value.dueDate(), value.priority(), value.batch());
    }

    private static AgentIntent merge(AgentIntent old, AgentIntent next, String field, String selected) {
        AgentIntent answer = next == null ? new AgentIntent(null, null, null, null, null, null, null, null, null, null) : next;
        return new AgentIntent(old.action(),
                pick("project", field, selected, old.project(), answer.project()),
                pick("name", field, selected, old.name(), answer.name()),
                pick("visibility", field, selected, old.visibility(), answer.visibility()),
                pick("member", field, selected, old.member(), answer.member()),
                pick("stage", field, selected, old.stage(), answer.stage()),
                pick("task", field, selected, old.task(), answer.task()),
                pick("title", field, selected, old.title(), answer.title()),
                pick("dueDate", field, selected, old.dueDate(), answer.dueDate()),
                pick("priority", field, selected, old.priority(), answer.priority()), old.batch());
    }

    private static String fieldValue(AgentIntent value, String field) {
        if (field == null) return null;
        return switch (field) {
            case "project" -> value.project();
            case "name" -> value.name();
            case "visibility" -> value.visibility();
            case "member" -> value.member();
            case "stage" -> value.stage();
            case "task" -> value.task();
            case "title" -> value.title();
            case "dueDate" -> value.dueDate();
            case "priority" -> value.priority();
            default -> null;
        };
    }

    private static String pick(String key, String field, String selected, String current, String answer) {
        if (Objects.equals(key, field) && selected != null) return selected;
        if (answer != null && (current == null || Objects.equals(key, field))) return answer;
        return current;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record Claim(String attempt, LocalDate date, AgentIntent pending, AgentResult question,
                         AgentResult reference, Run existing) {}
}
