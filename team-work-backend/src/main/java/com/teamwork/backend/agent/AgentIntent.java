package com.teamwork.backend.agent;

public record AgentIntent(String action, String project, String name, String visibility, String member,
                          String stage, String task, String title, String dueDate, String priority, BatchProposal batch) {
    public AgentIntent(String action, String project, String name, String visibility, String member,
                       String stage, String task, String title, String dueDate, String priority) {
        this(action, project, name, visibility, member, stage, task, title, dueDate, priority, null);
    }

    boolean query() { return action != null && action.startsWith("QUERY_"); }
}
