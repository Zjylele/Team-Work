package com.teamwork.backend.agent;

import java.util.List;

public record DraftData(String name, String visibility, Long templateId, String goal, String deliverables,
                 String acceptance, boolean skipBrief, List<String> stages, List<Task> tasks,
                 List<Plan> plans, String notes, List<String> removed, String extractionWarning) {
    static final int MAX_ITEMS = 50;

    public DraftData {
        // Drafts saved before extraction warnings were recorded have no such field.
        if (extractionWarning == null) extractionWarning = "";
    }

    DraftData withExtractionWarning(String warning) {
        return new DraftData(name, visibility, templateId, goal, deliverables, acceptance, skipBrief,
                stages, tasks, plans, notes, removed, warning);
    }

    public record Task(String id, String title, String stage, Long ownerId, String ownerName,
                       String due, String source, String evidence, String dependency) {}
    public record Plan(String id, String type, String name, String start, String end, List<String> taskIds) {}
}
