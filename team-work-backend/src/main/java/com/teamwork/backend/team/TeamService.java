package com.teamwork.backend.team;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.teamwork.backend.account.Account;
import com.teamwork.backend.account.AccountMapper;
import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.InviteAttemptLimiter;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
public class TeamService {

    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final int CODE_LENGTH = 5;

    private final TeamMapper teams;
    private final TeamMemberMapper members;
    private final AccountMapper accounts;
    private final InviteAttemptLimiter inviteAttemptLimiter;
    private final JdbcTemplate db;
    private final TeamHandover handover;
    private final ApplicationEventPublisher events;
    private final SecureRandom random = new SecureRandom();

    public TeamService(TeamMapper teams, TeamMemberMapper members, AccountMapper accounts,
                       InviteAttemptLimiter inviteAttemptLimiter, JdbcTemplate db,
                       TeamHandover handover, ApplicationEventPublisher events) {
        this.teams = teams;
        this.members = members;
        this.accounts = accounts;
        this.inviteAttemptLimiter = inviteAttemptLimiter;
        this.db = db;
        this.handover = handover;
        this.events = events;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TeamView create(Account account, String name) {
        requireUnattached(account.getId());
        Team team = new Team();
        team.setName(name);
        team.setCreatedBy(account.getId());
        team.setOwnerId(account.getId());
        team.setCreatedAt(LocalDateTime.now());
        saveWithFreshCode(team, teams::insert);
        return addMember(team, account.getId(), TeamMember.CREATOR);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TeamView join(Account account, String code) {
        requireUnattached(account.getId());
        inviteAttemptLimiter.check(account.getId());
        Team team = teams.selectOne(new LambdaQueryWrapper<Team>()
                .eq(Team::getInviteCode, code.trim().toUpperCase(Locale.ROOT)).last("FOR UPDATE"));
        if (team == null) {
            inviteAttemptLimiter.fail(account.getId());
            throw new ApiException(400, "邀请码不正确");
        }
        inviteAttemptLimiter.succeed(account.getId());
        return addMember(team, account.getId(), TeamMember.MEMBER);
    }

    private TeamView addMember(Team team, Long accountId, String role) {
        TeamMember member = new TeamMember();
        member.setTeamId(team.getId());
        member.setAccountId(accountId);
        member.setRole(role);
        member.setCreatedAt(LocalDateTime.now());
        try {
            members.insert(member);
        } catch (DuplicateKeyException conflict) {
            // A duplicate active membership also rolls back any newly inserted team.
            throw new ApiException(409, "已经在团队中");
        }
        return TeamView.of(team, role, TeamMember.CREATOR.equals(role));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TeamView transfer(TeamMember actor, Long successorId) {
        if (successorId.equals(actor.getAccountId())) {
            throw new ApiException(400, "请选择另一位团队成员作为新队长");
        }
        // The team row serializes mutations of existing memberships. Project writes
        // lock project before member, so keep the same order for ownership transfer.
        Team team = lockTeam(actor.getTeamId());
        boolean hasProjects = handover.lockOwnedProjects(team.getId(), actor.getAccountId());
        TeamMember previous = requireOwner(actor, team);
        TeamMember successor = lockMember(team.getId(), successorId);
        if (successor == null || !TeamMember.MEMBER.equals(successor.getRole())) {
            throw new ApiException(400, "请选择本团队的其他成员作为新队长");
        }
        if (hasProjects) handover.transferProjects(team.getId(), actor.getAccountId(), successorId);
        previous.setRole(TeamMember.MEMBER);
        successor.setRole(TeamMember.CREATOR);
        members.updateById(previous);
        members.updateById(successor);
        team.setOwnerId(successorId);
        saveWithFreshCode(team, teams::updateById);
        return TeamView.of(team, previous.getRole(), false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void leave(TeamMember actor) {
        Team team = lockTeam(actor.getTeamId());
        TeamMember current = requireCurrent(actor);
        if (!TeamMember.MEMBER.equals(current.getRole()) || current.getAccountId().equals(team.getOwnerId())) {
            throw new ApiException(409, "队长必须先把管理权转让给同队成员，再退出团队");
        }
        handover.releaseMember(team.getId(), current.getAccountId());
        members.deleteById(current.getId());
        events.publishEvent(new TeamMemberLeft(team.getId(), current.getAccountId(), current.getId()));
    }

    public TeamView view(TeamMember member) {
        Team team = requireTeam(member.getTeamId());
        boolean owner = team.getOwnerId().equals(member.getAccountId());
        if (owner != TeamMember.CREATOR.equals(member.getRole())) {
            throw new ApiException(409, "队长身份已变化，请刷新后重试");
        }
        return TeamView.of(team, member.getRole(), owner);
    }

    public List<MemberView> listMembers(TeamMember actor) {
        List<TeamMember> memberships = members.selectList(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getTeamId, actor.getTeamId())
                .orderByAsc(TeamMember::getId));
        if (memberships.stream().noneMatch(m -> actor.getId().equals(m.getId()))) {
            throw new ApiException(409, "团队成员身份已变化，请刷新后重试");
        }
        List<Long> accountIds = memberships.stream().map(TeamMember::getAccountId).toList();
        Map<Long, Account> byId = accounts.selectList(new LambdaQueryWrapper<Account>().in(Account::getId, accountIds))
                .stream()
                .collect(Collectors.toMap(Account::getId, account -> account));
        return memberships.stream().map(membership -> {
            Account account = byId.get(membership.getAccountId());
            String displayName = account == null ? "" : account.getDisplayName();
            return new MemberView(membership.getAccountId(), displayName, membership.getRole());
        }).toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TeamView regenerateInvite(TeamMember creator) {
        Team team = lockTeam(creator.getTeamId());
        requireOwner(creator, team);
        saveWithFreshCode(team, teams::updateById);
        return TeamView.of(team, TeamMember.CREATOR, true);
    }

    public Team requireTeam(Long teamId) {
        Team team = teams.selectById(teamId);
        if (team == null) {
            throw new ApiException(404, "团队不存在");
        }
        return team;
    }

    // The account row always exists, even when the unique membership row is absent.
    // Lock it before checking the account's eligibility to create or join a team.
    private void requireUnattached(Long accountId) {
        db.queryForObject("SELECT id FROM account WHERE id=? FOR UPDATE", Long.class, accountId);
        if (members.selectOne(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getAccountId, accountId)) != null) {
            throw new ApiException(409, "已经在团队中");
        }
    }

    private Team lockTeam(Long teamId) {
        Team team = teams.selectOne(new LambdaQueryWrapper<Team>().eq(Team::getId, teamId).last("FOR UPDATE"));
        if (team == null) throw new ApiException(404, "团队不存在");
        return team;
    }

    private TeamMember lockMember(Long teamId, Long accountId) {
        return members.selectOne(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getTeamId, teamId).eq(TeamMember::getAccountId, accountId).last("FOR UPDATE"));
    }

    private TeamMember requireCurrent(TeamMember actor) {
        TeamMember current = lockMember(actor.getTeamId(), actor.getAccountId());
        if (current == null || !actor.getId().equals(current.getId()) || !actor.getRole().equals(current.getRole())) {
            throw new ApiException(409, "团队成员身份已变化，请刷新后重试");
        }
        return current;
    }

    private TeamMember requireOwner(TeamMember actor, Team team) {
        TeamMember current = requireCurrent(actor);
        if (!TeamMember.CREATOR.equals(current.getRole()) || !actor.getAccountId().equals(team.getOwnerId())) {
            throw new ApiException(403, "只有队长可以执行该操作");
        }
        return current;
    }

    private void saveWithFreshCode(Team team, Consumer<Team> save) {
        String previous = team.getInviteCode();
        for (int attempt = 0; attempt < 10; attempt++) {
            StringBuilder code = new StringBuilder(CODE_LENGTH);
            for (int i = 0; i < CODE_LENGTH; i++) {
                code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
            }
            if (code.toString().equals(previous)) continue;
            team.setInviteCode(code.toString());
            try {
                save.accept(team);
                return;
            } catch (DuplicateKeyException collision) {
                // Only invite-code collisions are retryable. The unique key arbitrates concurrent writes.
                if (!String.valueOf(collision.getMostSpecificCause().getMessage()).contains("uk_team_invite_code")) {
                    throw collision;
                }
            }
        }
        throw new ApiException(409, "邀请码生成失败，请重试");
    }

    public record TeamView(Long id, String name, String role, String inviteCode) {
        static TeamView of(Team team, String role, boolean includeCode) {
            return new TeamView(team.getId(), team.getName(), role, includeCode ? team.getInviteCode() : null);
        }
    }

    public record MemberView(Long id, String displayName, String role) {
    }
}
