package com.teamwork.backend.agent;

import java.util.List;

public record DraftPreview(List<String> blockers, List<String> warnings, String planText,
                    String briefText, List<String> additions) {}
