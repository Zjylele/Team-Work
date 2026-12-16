package com.teamwork.backend.planning;

import com.teamwork.backend.common.ApiException;
import com.teamwork.backend.common.CurrentAccount;
import com.teamwork.backend.project.ProjectService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/projects/{projectId}/planning")
public class PlanningController {
    private final CurrentAccount account;
    private final ProjectService projects;
    private final PlanningMapper plans;
    private final PlanningWrites writes;

    public PlanningController(CurrentAccount account, ProjectService projects, PlanningMapper plans, PlanningWrites writes) {
        this.account = account;
        this.projects = projects;
        this.plans = plans;
        this.writes = writes;
    }

    @GetMapping
    public List<Entry> list(@PathVariable long projectId) {
        projects.requireAccessible(projectId, account.requireMember());
        return plans.list(projectId).stream().map(plan -> new Entry(plan, plans.tasks(plan.id()))).toList();
    }

    @PostMapping
    public void create(@PathVariable long projectId, @Valid @RequestBody Form form) {
        writes.create(projectId, account.requireCreator(), form);
    }

    @PutMapping("/{planId}")
    @Transactional
    public void update(@PathVariable long projectId, @PathVariable long planId, @Valid @RequestBody Change change) {
        authorize(projectId);
        PlanningWrites.validateDates(change.form());
        if (plans.lock(projectId, planId) == null || plans.update(projectId, planId, change.form()) == 0) {
            throw new ApiException(404, "计划不存在");
        }
        plans.clearTasks(planId);
        writes.linkTasks(projectId, planId, change.taskIds());
    }

    @DeleteMapping("/{planId}")
    @Transactional
    public void delete(@PathVariable long projectId, @PathVariable long planId) {
        authorize(projectId);
        plans.delete(projectId, planId);
    }

    private void authorize(long projectId) {
        projects.requireWritable(projectId, account.requireCreator());
    }

    public record Entry(PlanningMapper.Plan plan, List<Long> taskIds) {}
    public record Form(@NotNull @Pattern(regexp = "CYCLE|MODULE|MILESTONE") String kind,
                       @NotBlank @Size(max = 80) String name,
                       @NotNull @Size(max = 1000) String description,
                       LocalDate startDate, LocalDate endDate,
                       @Size(max = 1000) Set<@NotNull Long> taskIds) {
        public Form {
            if (taskIds == null) taskIds = Set.of();
        }
    }
    public record Change(@NotNull @Valid Form form, @NotNull @Size(max = 1000) Set<@NotNull Long> taskIds) {}
}
