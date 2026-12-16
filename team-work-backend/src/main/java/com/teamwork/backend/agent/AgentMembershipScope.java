package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.team.TeamMember;

import java.util.function.Supplier;

/** A server-captured membership, not a team chosen by the caller or taken from the session. */
record AgentMembershipScope(long teamId, long accountId, long membershipId) {
    private static final ScopedValue<AgentMembershipScope> ACTIVE = ScopedValue.newInstance();

    static AgentMembershipScope capture(TeamMember member) {
        return new AgentMembershipScope(member.getTeamId(), member.getAccountId(), member.getId());
    }

    static AgentMembershipScope boundOrNull() {
        return ACTIVE.isBound() ? ACTIVE.get() : null;
    }

    <T> T call(Supplier<T> work) {
        return ScopedValue.where(ACTIVE, this).call(work::get);
    }

    void requireSame(TeamMember member) {
        if (!equals(capture(member))) throw changed();
    }

    static ApiException changed() {
        return new ApiException(409, "团队成员身份已变化，请重新发起操作");
    }
}
