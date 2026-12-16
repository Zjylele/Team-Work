package com.teamwork.backend.project;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.task.TaskItem;
import com.teamwork.backend.task.TaskMapper;
import com.teamwork.backend.team.TeamMember;
import com.teamwork.backend.team.TeamMemberMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class ProjectService {

    private final ProjectMapper projects;
    private final StageMapper stages;
    private final TaskMapper tasks;
    private final ProjectMemberMapper projectMembers;
    private final TeamMemberMapper teamMembers;
    private final ProjectTemplateService templates;
    private final ProjectPageMapper pages;
    private final JdbcTemplate db;

    public ProjectService(ProjectMapper projects, StageMapper stages, TaskMapper tasks, ProjectMemberMapper projectMembers, TeamMemberMapper teamMembers, ProjectTemplateService templates, ProjectPageMapper pages, JdbcTemplate db) {
        this.projects = projects;
        this.stages = stages;
        this.tasks = tasks;
        this.projectMembers = projectMembers;
        this.teamMembers = teamMembers;
        this.templates = templates;
        this.pages = pages;
        this.db = db;
    }

    public List<ProjectView> list(TeamMember member) {
        return projects.selectList(new LambdaQueryWrapper<Project>()
                        .eq(Project::getTeamId, member.getTeamId())
                        .orderByAsc(Project::getId))
                .stream()
                .filter(p -> !"PRIVATE".equals(p.getVisibility()) || member.getAccountId().equals(p.getOwnerId()) || projectMembers.role(p.getId(), member.getAccountId()) != null)
                .map(p -> new ProjectView(p.getId(), p.getName(), p.getVisibility(), role(p, member)))
                .toList();
    }

    @Transactional
    public ProjectView rename(TeamMember creator, Long projectId, String name) {
        TeamMember active = requireActiveTeamActor(creator, projectId, true);
        Project project = requireAccessible(projectId, active);
        requireWritable(projectId, active);
        if ("PRIVATE".equals(project.getVisibility()) && !active.getAccountId().equals(project.getOwnerId())) throw new ApiException(403, "无权修改该项目");
        projects.update(null, new LambdaUpdateWrapper<Project>().eq(Project::getId, projectId)
                .eq(Project::getTeamId, active.getTeamId()).set(Project::getName, name));
        project.setName(name);
        return ProjectView.from(project);
    }

    @Transactional
    public void delete(TeamMember creator, Long projectId) {
        TeamMember active = requireActiveTeamActor(creator, projectId, true);
        Project project = requireAccessible(projectId, active);
        requireWritable(projectId, active);
        if ("PRIVATE".equals(project.getVisibility()) && !active.getAccountId().equals(project.getOwnerId())) {
            throw new ApiException(403, "无权删除该项目");
        }
        projects.deleteById(projectId);
    }

    @Transactional
    public ProjectView create(TeamMember creator, String name) {
        return create(creator, name, null, "SHARED");
    }

    @Transactional
    public ProjectView create(TeamMember creator, String name, Long templateId, String visibility) {
        return create(creator, name, templateId, visibility, null);
    }

    @Transactional
    public ProjectView create(TeamMember creator, String name, Long templateId, String visibility, Brief brief) {
        requireActiveTeamActor(creator, null, true);
        if (name == null || name.isBlank() || name.length() > 64) throw new ApiException(400, "请填写 64 字符以内的项目名称");
        if (!"PRIVATE".equals(visibility) && !"SHARED".equals(visibility)) throw new ApiException(400, "visibility 只能是 PRIVATE 或 SHARED");
        Project project = new Project();
        project.setTeamId(creator.getTeamId());
        project.setName(name);
        project.setVisibility(visibility);
        project.setOwnerId(creator.getAccountId());
        project.setCreatedAt(LocalDateTime.now());
        projects.insert(project);
        if (templateId != null) templates.applyTemplate(project.getId(), templateId);
        if (brief != null) {
            createPage(creator, project.getId(), "立项说明", brief.content());
        }
        return ProjectView.from(project);
    }

    public ProjectPage createPage(TeamMember creator, long projectId, String title, String content) {
        if (!TeamMember.CREATOR.equals(creator.getRole())) throw new ApiException(403, "只有创建者可以创建文档");
        requireWritable(projectId, creator);
        if (title == null || title.isBlank() || title.length() > 120 || content == null || content.length() > 16000) {
            throw new ApiException(400, "文档标题最长 120 字符，正文最长 16000 字符");
        }
        ProjectPage page = new ProjectPage();
        page.setProjectId(projectId);
        page.setTitle(title.strip());
        page.setContent(content);
        pages.insert(page);
        return page;
    }

    public record Brief(
            @NotBlank(message = "请填写项目目标") @Size(max = 1000) String goal,
            @NotBlank(message = "请填写本期交付物") @Size(max = 1000) String deliverable,
            @NotBlank(message = "请填写验收条件") @Size(max = 1000) String acceptance
    ) {
        public String content() {
            return """
                    项目目标
                    %s

                    本期交付物
                    %s

                    验收条件
                    %s""".formatted(goal.strip(), deliverable.strip(), acceptance.strip());
        }
    }

    public Project requireInTeam(Long projectId, Long teamId) {
        Project project = projects.selectById(projectId);
        if (project == null || !project.getTeamId().equals(teamId)) {
            throw new ApiException(404, "项目不存在");
        }
        return project;
    }

    public Project requireAccessible(Long projectId, TeamMember member) {
        Project p = requireInTeam(projectId, member.getTeamId());
        if ("PRIVATE".equals(p.getVisibility()) && !member.getAccountId().equals(p.getOwnerId()) && projectMembers.role(projectId, member.getAccountId()) == null) throw new ApiException(404, "项目不存在");
        return p;
    }

    @Transactional
    public ProjectView updateVisibility(TeamMember actor, Long projectId, String visibility) {
        if (!"PRIVATE".equals(visibility) && !"SHARED".equals(visibility)) throw new ApiException(400, "visibility 只能是 PRIVATE 或 SHARED");
        TeamMember active = requireActiveTeamActor(actor, projectId, false);
        Project p = requireAccessible(projectId, active);
        if (!active.getAccountId().equals(p.getOwnerId()) &&
                ("PRIVATE".equals(p.getVisibility()) || !TeamMember.CREATOR.equals(active.getRole()))) {
            throw new ApiException(403, "无权修改项目可见性");
        }
        projects.update(null, new LambdaUpdateWrapper<Project>().eq(Project::getId, projectId)
                .eq(Project::getTeamId, active.getTeamId()).set(Project::getVisibility, visibility));
        return new ProjectView(p.getId(), p.getName(), visibility, active.getAccountId().equals(p.getOwnerId()) ? "OWNER" : "ADMIN");
    }

    @Transactional
    public void setMemberRole(TeamMember actor, Long projectId, Long accountId, String role) {
        TeamMember active = requireActiveTeamActor(actor, projectId, false);
        Project p = requireMemberManager(active, projectId);
        if (accountId.equals(p.getOwnerId())) throw new ApiException(400, "不能修改项目所有者角色");
        if (!List.of("ADMIN", "MEMBER", "VIEWER").contains(role)) throw new ApiException(400, "无效的项目角色");
        requireTeamMember(p.getTeamId(), accountId);
        projectMembers.put(projectId, accountId, role);
    }

    public Project requireMemberManager(TeamMember actor, Long projectId) {
        Project project = requireInTeam(projectId, actor.getTeamId());
        if (!actor.getAccountId().equals(project.getOwnerId())) {
            throw new ApiException(403, "仅项目所有者可管理项目成员");
        }
        return project;
    }

    @Transactional
    public MemberAddition addMemberIfAbsent(TeamMember actor, Long projectId, Long accountId) {
        TeamMember active = requireActiveTeamActor(actor, projectId, false);
        Project project = requireMemberManager(active, projectId);
        requireTeamMember(project.getTeamId(), accountId);
        if (accountId.equals(project.getOwnerId())) return new MemberAddition("OWNER", false);
        // The project lock serializes add-only operations with role changes.
        String role = projectMembers.lockRole(projectId, accountId);
        if (role != null) return new MemberAddition(role, false);
        projectMembers.addIfAbsent(projectId, accountId);
        return new MemberAddition("MEMBER", true);
    }

    public TeamMember requireActiveMembership(TeamMember actor, boolean ownerRequired) {
        return requireActiveTeamActor(actor, null, ownerRequired);
    }

    private TeamMember requireActiveTeamActor(TeamMember actor, Long projectId, boolean ownerRequired) {
        // Shared team/member locks fence ownership transfers without blocking concurrent project creation.
        if (db.queryForList("SELECT id FROM team WHERE id=? FOR SHARE", Long.class, actor.getTeamId()).isEmpty()) {
            throw new ApiException(404, "团队不存在");
        }
        if (projectId != null && db.queryForList("SELECT id FROM project WHERE id=? AND team_id=? FOR UPDATE",
                Long.class, projectId, actor.getTeamId()).isEmpty()) {
            throw new ApiException(404, "项目不存在");
        }
        TeamMember active = teamMembers.selectOne(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getId, actor.getId()).eq(TeamMember::getTeamId, actor.getTeamId())
                .eq(TeamMember::getAccountId, actor.getAccountId()).last("FOR SHARE"));
        if (active == null) throw new ApiException(403, "团队成员身份已变化，请刷新");
        if (ownerRequired && !TeamMember.CREATOR.equals(active.getRole())) {
            throw new ApiException(403, "只有团队负责人可以执行此操作");
        }
        return active;
    }

    private void requireTeamMember(Long teamId, Long accountId) {
        if (teamMembers.selectOne(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getTeamId, teamId).eq(TeamMember::getAccountId, accountId)
                .last("FOR SHARE")) == null) {
            throw new ApiException(400, "成员必须属于该团队");
        }
    }

    public record MemberAddition(String role, boolean added) {}

    public List<ProjectMemberMapper.Member> members(TeamMember actor, long projectId) {
        requireAccessible(projectId, actor);
        Project p = requireInTeam(projectId, actor.getTeamId());
        List<ProjectMemberMapper.Member> rows = new java.util.ArrayList<>(projectMembers.list(projectId));
        if (rows.stream().noneMatch(m -> java.util.Objects.equals(m.accountId(), p.getOwnerId()))) rows.add(new ProjectMemberMapper.Member(p.getOwnerId(), "项目所有者", "OWNER"));
        return rows;
    }

    public String role(Project p, TeamMember member) {
        if (member.getAccountId().equals(p.getOwnerId())) return "OWNER";
        String role = projectMembers.role(p.getId(), member.getAccountId());
        return role == null ? "MEMBER" : role;
    }

    public void requireWritable(Long projectId, TeamMember member) {
        Project p = requireAccessible(projectId, member);
        if ("VIEWER".equals(role(p, member))) throw new ApiException(403, "只读项目成员不能修改内容");
    }

    public void requireAssignable(Long projectId, Long accountId, Long teamId) {
        Project p = requireInTeam(projectId, teamId);
        TeamMember target = teamMembers.selectOne(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getTeamId, teamId).eq(TeamMember::getAccountId, accountId)
                .last("FOR SHARE"));
        if (target == null) throw new ApiException(400, "负责人必须是团队成员");
        if ("PRIVATE".equals(p.getVisibility()) && !accountId.equals(p.getOwnerId()) && projectMembers.role(projectId, accountId) == null) throw new ApiException(400, "负责人必须有权访问该私有项目");
        if ("VIEWER".equals(projectMembers.role(projectId, accountId))) throw new ApiException(400, "只读成员不能被分配任务");
    }

    public List<StageView> stages(Project project) {
        return stages.selectList(new LambdaQueryWrapper<Stage>()
                        .eq(Stage::getProjectId, project.getId())
                        .orderByAsc(Stage::getSortOrder)
                        .orderByAsc(Stage::getId))
                .stream()
                .map(StageView::from)
                .toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public StageView addStage(TeamMember creator, Long projectId, String name) {
        lockWritableProject(projectId, creator);
        Integer maxOrder = stages.selectList(new LambdaQueryWrapper<Stage>().eq(Stage::getProjectId, projectId))
                .stream()
                .map(Stage::getSortOrder)
                .max(Integer::compareTo)
                .orElse(0);
        Stage stage = new Stage();
        stage.setProjectId(projectId);
        stage.setName(name);
        stage.setSortOrder(maxOrder + 1);
        stages.insert(stage);
        return StageView.from(stage);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<StageView> reorderStages(TeamMember creator, Long projectId, List<Long> stageIds) {
        lockWritableProject(projectId, creator);
        var currentStages = stages.selectList(new LambdaQueryWrapper<Stage>()
                        .eq(Stage::getProjectId, projectId).last("FOR UPDATE"))
                .stream().collect(Collectors.toMap(Stage::getId, Function.identity()));
        if (stageIds.size() != currentStages.size() || !currentStages.keySet().equals(new HashSet<>(stageIds))) {
            throw new ApiException(409, "阶段已变化，请刷新后重试");
        }

        List<StageView> orderedStages = new ArrayList<>(stageIds.size());
        for (int index = 0; index < stageIds.size(); index++) {
            Stage stage = currentStages.get(stageIds.get(index));
            int sortOrder = index + 1;
            if (stage.getSortOrder() != sortOrder) {
                stage.setSortOrder(sortOrder);
                stages.updateById(stage);
            }
            orderedStages.add(StageView.from(stage));
        }
        return orderedStages;
    }

    private void lockWritableProject(Long projectId, TeamMember creator) {
        TeamMember active = requireActiveTeamActor(creator, projectId, true);
        requireWritable(projectId, active);
    }

    @Transactional
    public StageView updateStage(TeamMember creator, Long stageId, String name, Integer sortOrder) {
        creator = requireActiveMembership(creator, true);
        Stage stage = lockStage(stageId);
        requireWritable(stage.getProjectId(), creator);
        if (name == null && sortOrder == null) {
            throw new ApiException(400, "请提供阶段名称或顺序");
        }
        if (name != null) {
            if (name.isBlank() || name.length() > 64) {
                throw new ApiException(400, "阶段名称最长 64 个字符");
            }
            stage.setName(name);
        }
        if (sortOrder != null) {
            stage.setSortOrder(sortOrder);
        }
        stages.updateById(stage);
        return StageView.from(stage);
    }

    @Transactional
    public void deleteStage(TeamMember creator, Long stageId) {
        creator = requireActiveMembership(creator, true);
        Stage stage = lockStage(stageId);
        requireInTeam(stage.getProjectId(), creator.getTeamId());
        requireWritable(stage.getProjectId(), creator);
        if (tasks.selectOne(new LambdaQueryWrapper<TaskItem>()
                .eq(TaskItem::getStageId, stageId).last("LIMIT 1 FOR UPDATE")) != null) {
            throw new ApiException(409, "阶段下还有任务，不能删除");
        }
        stages.deleteById(stage.getId());
    }

    private Stage lockStage(Long stageId) {
        Stage stage = stages.selectOne(new LambdaQueryWrapper<Stage>()
                .eq(Stage::getId, stageId).last("FOR UPDATE"));
        if (stage == null) {
            throw new ApiException(404, "阶段不存在");
        }
        return stage;
    }

    public Stage requireStage(TeamMember member, Long stageId) {
        Stage stage = stages.selectById(stageId);
        if (stage == null) {
            throw new ApiException(404, "阶段不存在");
        }
        requireInTeam(stage.getProjectId(), member.getTeamId());
        return stage;
    }

    public record ProjectView(Long id, String name, String visibility, String role) {
        static ProjectView from(Project project) {
            return new ProjectView(project.getId(), project.getName(), project.getVisibility(), "MEMBER");
        }
    }

    public record StageView(Long id, Long projectId, String name, Integer sortOrder) {
        static StageView from(Stage stage) {
            return new StageView(stage.getId(), stage.getProjectId(), stage.getName(), stage.getSortOrder());
        }
    }
}
