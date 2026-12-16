package com.teamwork.backend.agent;

import java.util.List;

public record DraftReceipt(long projectId, List<Long> taskIds, List<Long> documentIds, int membersAdded, int plansAdded, List<Long> planIds) {}
