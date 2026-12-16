package com.teamwork.backend.agent;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class AgentCommandText {
    private static final String TRAILING_PUNCTUATION = "[。！!？?]+$";
    private static final Pattern REQUEST_PREFIX = Pattern.compile(
            "^(?:(?:请(?:你)?|麻烦(?:你)?|帮我|替我|我(?:想要|要你|需要你))\\s*)*");
    private static final Pattern POLITE_QUESTION = Pattern.compile("^(?:可以|能否|能不能|可否|能)\\s*(?=请|麻烦|帮我|替我)");
    private static final Pattern POLITE_END = Pattern.compile("，?\\s*(可以吗|行吗|好吗|吗)$");
    private static final Pattern SENTENCE_BREAK = Pattern.compile("[。；;！？!?\\r\\n]");
    private static final Pattern INDIRECT = Pattern.compile(
            "怎么|怎样|如何|能否(?:查看|查询)|在哪|哪里|哪个页面|什么(?:是|叫|时候|方式)|是否|有没有|需不需要|"
                    + "(?:^|[，,。；;])\\s*(?:如果|假如|假设|比如|例如|听说|取消|暂缓|停止)|"
                    + "(?:项目|任务|成员)\\s*(?:是|后|之前|以后|还没|很|(?:不)?需要|能不能|的(?:方法|步骤|流程|权限)|"
                    + "(?:会|要|必须)\\s*(?:先\\s*)?(?:收费|付费|审核|审批))|"
                    + "(?:不要|不用|无需|请勿|不必|禁止|别|暂不|先不)\\s*(?:实际|帮我|替我|再|继续|执行|进行)*\\s*"
                    + "(?:建|新建|创建|建立|添加|新增|加入|改派|重派|指派|分配|换|操作|修改)|"
                    + "(?:并(?:且|同时|再)?|然后|再|同时|接着|还要)\\s*(?:创建|新建|新增|建立|添加|加入|改派|重派)");
    private static final String CREATE = "(?:创建|新建|建立|新增|设立|建)";
    private static final String ADD = "(?:加入(?:到)?|加进|加到|添加(?:到|至|进)|纳入)";
    private static final String ASSIGN = "(?:改派|重派|重新(?:指派|分配)|转派|转交|指派|分配|交给|改给)";
    private static final String ARGUMENT = "[^。；;！!？?]+?";
    private static final String PROJECT_QUALIFIERS = "(?:\\s*(?:一个|个|一项|新的|新|私有|团队共享|共享|◯|这个))*";
    private static final String NAMED_PROJECT = "(?:\\s*(?:名为|命名为|叫做|叫)\\s*(?:◯|[\\p{L}\\p{N}·_-]{1,64})"
            + "\\s*的" + PROJECT_QUALIFIERS + ")?";
    private static final Pattern MEMBER_ADDITION_TO_NAMED_PROJECT = Pattern.compile(
            "^(?:把|将)\\s*" + ARGUMENT + ADD + "\\s*(?<project>" + ARGUMENT + ")$");
    private static final Map<String, Pattern> WRITE = Map.of(
            "CREATE_PROJECT", Pattern.compile("^" + CREATE + PROJECT_QUALIFIERS + NAMED_PROJECT
                    + "\\s*项目|^(?:立项|给.{1,80}?立项)"),
            "ADD_MEMBER", Pattern.compile("^(?:(?:把|将)\\s*" + ARGUMENT + ADD + "\\s*(?:" + ARGUMENT + ")?项目|"
                    + "(?:把|将)\\s*" + ARGUMENT + ADD + "\\s*◯|"
                    + "(?:在|给|为)\\s*(?:" + ARGUMENT + ")?项目\\s*(?:增加|新增|添加|加入|邀请)\\s*"
                    + "(?:项目成员|成员|(?!.{0,80}(?:任务|待办|阶段|项目))\\S)|"
                    + "(?:增加|新增|添加|加入|邀请)\\s*(?:项目成员|成员|.+?(?:到|加入|进|至).*?项目))"),
            "CREATE_TASK", Pattern.compile("^(?:(?:在|给|为)\\s*" + ARGUMENT + ")?" + CREATE
                    + "(?:\\s*(?:一个|个|一项|项|一条|条|新的|新))*(?:" + ARGUMENT + ")?(?:任务|待办)"),
            "REASSIGN", Pattern.compile("^(?:" + ASSIGN + "|(?:把|将)\\s*" + ARGUMENT
                    + "(?:" + ASSIGN + "|(?:负责人)?(?:改|更换|换)(?:为|成|给))|"
                    + "(?:给|为)\\s*" + ARGUMENT + "(?:改派|重派|(?:负责人)?(?:改|更换|换)(?:为|成|给))|"
                    + "(?:更换|修改|变更)\\s*(?:任务)?负责人)"));
    private static final String FIELD_NAME = "(?:就叫|叫做|叫|命名为)";
    private static final Map<String, Pattern> REPLY_LABELS = Map.of(
            "name", replyLabel("项目(?:名称|名)?|名字|名称|" + FIELD_NAME),
            "title", replyLabel("任务(?:名称|名)?|名字|名称|" + FIELD_NAME),
            "project", replyLabel("项目(?:名称|名)?|选择|选"),
            "member", replyLabel("负责人|成员|选择|选"),
            "stage", replyLabel("阶段|选择|选"),
            "task", replyLabel("任务(?:名称|名)?|选择|选"),
            "dueDate", replyLabel("截止日期|截止时间|到期日|截止到|到"),
            "priority", replyLabel("优先级|设为|选"),
            "visibility", replyLabel("可见性|设为|选"));
    private static final Pattern SPEECH = Pattern.compile("^(?:取消|算了|等等|等一下|我们(?:先|再|聊)|先(?:聊|说|看看)|"
            + "聊聊|换个话题|暂时|待会|其实|因为|这是|我(?:觉得|认为|听说|还没|还不|不想))");
    private static final Pattern WRAPPED_REPLY = Pattern.compile("^[‘“「『\"'](.*)[’”」』\"']$");
    private static final Pattern FULL_DATE = Pattern.compile("(\\d{4})(?:年|[-/])(\\d{1,2})(?:月|[-/])(\\d{1,2})日?");

    private AgentCommandText() {}

    static boolean writes(String action) {
        return WRITE.containsKey(action);
    }

    static boolean requestsWrite(String action, String message, String project) {
        Pattern command = WRITE.get(action);
        if (command == null || INDIRECT.matcher(message).find()) return false;
        String body = REQUEST_PREFIX.matcher(message.strip()).replaceFirst("");
        boolean prefixedRequest = !body.equals(message.strip());
        var polite = POLITE_QUESTION.matcher(body);
        boolean politeQuestion = polite.lookingAt();
        if (politeQuestion) body = REQUEST_PREFIX.matcher(body.substring(polite.end())).replaceFirst("");
        boolean question = body.endsWith("?") || body.endsWith("？");
        body = body.replaceFirst(TRAILING_PUNCTUATION, "").strip();
        var ending = POLITE_END.matcher(body);
        if (ending.find()) {
            if (!politeQuestion && (!prefixedRequest || "吗".equals(ending.group(1)))) return false;
            body = body.substring(0, ending.start()).strip();
        }
        if (question && !prefixedRequest && !politeQuestion || SENTENCE_BREAK.matcher(body).find()) return false;
        if (!command.matcher(body).find() && !matchesNamedProjectAddition(action, body, project)) return false;
        String instruction = body;
        return WRITE.entrySet().stream().noneMatch(other -> !other.getKey().equals(action)
                && other.getValue().matcher(instruction).find());
    }

    private static boolean matchesNamedProjectAddition(String action, String body, String project) {
        if (!"ADD_MEMBER".equals(action) || project == null || project.isBlank()) return false;
        var addition = MEMBER_ADDITION_TO_NAMED_PROJECT.matcher(body);
        return addition.matches() && addition.group("project").strip().equals(project.strip());
    }

    static boolean answersWriteField(String field, String message, String value) {
        if (field == null || value == null || value.isBlank() || message.endsWith("?") || message.endsWith("？")) return false;
        String reply = message.replaceFirst(TRAILING_PUNCTUATION, "").strip();
        if (SPEECH.matcher(reply).find()) return false;
        if (sameFieldValue(field, reply, value)) return true;
        reply = reply.replaceFirst("(?:就好|即可|吧)$", "").strip();
        var label = REPLY_LABELS.get(field);
        return sameFieldValue(field, label.matcher(reply).replaceFirst(""), value);
    }

    private static Pattern replyLabel(String label) {
        return Pattern.compile("^(?:" + label + ")\\s*(?:就叫|叫做|叫|是|为)?\\s*[：:]?\\s*");
    }

    private static boolean sameFieldValue(String field, String reply, String value) {
        reply = reply.strip();
        var wrapped = WRAPPED_REPLY.matcher(reply);
        if (wrapped.matches()) reply = wrapped.group(1).strip();
        else if (SENTENCE_BREAK.matcher(reply).find()) return false;
        value = value.strip();
        if (reply.equals(value)) return true;
        return switch (field) {
            case "visibility" -> switch (value.toUpperCase(Locale.ROOT)) {
                case "PRIVATE" -> reply.matches("私有(?:项目)?|仅自己可见|(?i:private)");
                case "SHARED" -> reply.matches("(?:团队)?共享(?:项目)?|团队可见|(?i:shared)");
                default -> false;
            };
            case "priority" -> switch (value.toUpperCase(Locale.ROOT)) {
                case "NONE" -> reply.matches("无(?:优先级)?|不设优先级|(?i:none)");
                case "LOW" -> reply.matches("低(?:优先级)?|(?i:low)");
                case "MEDIUM" -> reply.matches("中(?:等|优先级)?|普通|(?i:medium)");
                case "HIGH" -> reply.matches("高(?:优先级)?|(?i:high)");
                case "URGENT" -> reply.matches("紧急|(?i:urgent)");
                default -> false;
            };
            case "dueDate" -> matchesDate(reply, value);
            default -> false;
        };
    }

    private static boolean matchesDate(String reply, String value) {
        String date = reply.replaceFirst("^(?:截止到|截至|到)\\s*", "").replaceFirst("(?:到期|截止)$", "").strip();
        if (date.equals(value)) return true;
        var full = FULL_DATE.matcher(date);
        return full.matches() && value.equals(String.format(Locale.ROOT, "%s-%02d-%02d", full.group(1),
                Integer.parseInt(full.group(2)), Integer.parseInt(full.group(3))));
    }
}
