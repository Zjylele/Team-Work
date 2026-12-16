package com.teamwork.backend.agent;

import java.util.List;

public record DraftData(String name, String visibility, Long templateId, String goal, String deliverables,
                 String acceptance, boolean skipBrief, List<String> stages, List<Task> tasks,
                 List<Plan> plans, String notes, List<String> removed) {
    public record Task(String id, String title, String stage, Long ownerId, String ownerName,
                       String due, String source, String evidence, String dependency) {}
    public record Plan(String id, String type, String name, String start, String end, List<String> taskIds) {}
}
