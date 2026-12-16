package com.teamwork.backend.agent;

import java.util.List;

public record AgentResult(String status, String message, List<Choice> choices, List<Link> links,
                          Long projectId, String choiceField, AgentIntent pendingIntent, String taskReference,
                          BatchProposal batch) {
    public AgentResult(String status, String message, List<Choice> choices, List<Link> links,
                       Long projectId, String choiceField, AgentIntent pendingIntent, String taskReference) {
        this(status, message, choices, links, projectId, choiceField, pendingIntent, taskReference, null);
    }
    public AgentResult(String status, String message, List<Choice> choices, List<Link> links,
                       Long projectId, String choiceField, AgentIntent pendingIntent) {
        this(status, message, choices, links, projectId, choiceField, pendingIntent, null);
    }
    public AgentResult(String status, String message, List<Choice> choices, List<Link> links,
                       Long projectId, String choiceField) {
        this(status, message, choices, links, projectId, choiceField, null);
    }
    public AgentResult(String status, String message, List<Choice> choices, List<Link> links) {
        this(status, message, choices, links, null, null);
    }

    public record Choice(String id, String label) {}
    public record Link(String label, String to) {}
}
