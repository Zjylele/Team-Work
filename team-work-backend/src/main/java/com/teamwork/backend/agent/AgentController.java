package com.teamwork.backend.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/agent/runs")
public class AgentController {
    private final AgentRuns runs;

    public AgentController(AgentRuns runs) {
        this.runs = runs;
    }

    @PostMapping
    public Response submit(@Valid @RequestBody Request request) {
        return runs.submit(request);
    }

    @GetMapping("/{id}")
    public Response read(@PathVariable UUID id) {
        return runs.read(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@PathVariable UUID id) {
        runs.cancel(id);
    }

    public record Request(@jakarta.validation.constraints.NotNull UUID requestId, @Positive Long projectId,
                          @Size(max = 1500) String message, UUID previousRunId, @Size(max = 80) String choiceId,
                          @NotBlank @Size(max = 80) String timeZone) {}

    public record Response(UUID requestId, String status, String message,
                           List<AgentResult.Choice> choices, List<AgentResult.Link> links, BatchProposal batch) {}
}
