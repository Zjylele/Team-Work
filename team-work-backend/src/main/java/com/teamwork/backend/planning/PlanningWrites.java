package com.teamwork.backend.planning;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.project.ProjectService;
import com.teamwork.backend.team.TeamMember;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Set;

@Service
public class PlanningWrites {
    private final ProjectService projects;
    private final PlanningMapper plans;

    public PlanningWrites(ProjectService projects, PlanningMapper plans) {
        this.projects = projects;
        this.plans = plans;
    }

    @Transactional
    public long create(long projectId, TeamMember actor, PlanningController.Form form) {
        if (!TeamMember.CREATOR.equals(actor.getRole())) throw new ApiException(403, "只有创建者可以创建计划");
        projects.requireWritable(projectId, actor);
        validateDates(form);
        var plan = new PlanningMapper.NewPlan(projectId, form);
        plans.create(plan);
        linkTasks(projectId, plan.getId(), form.taskIds());
        return plan.getId();
    }

    void linkTasks(long projectId, long planId, Set<Long> taskIds) {
        for (Long taskId : taskIds) {
            if (plans.addTask(projectId, planId, taskId) == 0) {
                throw new ApiException(400, "任务不属于当前项目或已删除");
            }
        }
    }

    static void validateDates(PlanningController.Form form) {
        String error = dateError(form.kind(), form.startDate(), form.endDate());
        if (error != null) throw new ApiException(400, error);
    }

    public static String dateError(String kind, LocalDate start, LocalDate end) {
        if ("MILESTONE".equals(kind) && (end == null || (start != null && !start.equals(end)))) return "里程碑需要一个目标日期";
        if ("CYCLE".equals(kind) && (start == null || end == null)) return "迭代需要开始和结束日期";
        if (start != null && end != null && end.isBefore(start)) return "结束日期不能早于开始日期";
        return null;
    }
}
