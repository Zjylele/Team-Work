package com.teamwork.backend.team;

/** Published synchronously in the transaction that removes this specific membership. */
public record TeamMemberLeft(Long teamId, Long accountId, Long membershipId) {}
