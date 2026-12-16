package com.teamwork.backend.agent;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agent/settings")
class ModelSettingsController {
    private final ModelSettings settings;

    ModelSettingsController(ModelSettings settings) {
        this.settings = settings;
    }

    @GetMapping
    ModelSettings.Snapshot snapshot() {
        return settings.snapshot();
    }

    @GetMapping("/status")
    ModelSettings.Status status() {
        return settings.status();
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void update(@RequestBody ModelSettings.Update input) {
        settings.update(input);
    }

    @PostMapping("/providers")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(@RequestBody ModelSettings.ProviderInput input) {
        settings.save(input);
    }

    @DeleteMapping("/providers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long id) {
        settings.delete(id);
    }

    @PostMapping("/models")
    List<String> models(@RequestBody ModelSettings.ProviderInput input) {
        return settings.models(input);
    }

    @PostMapping("/test")
    ModelSettings.TestResult test(@RequestBody ModelSettings.ProviderInput input) {
        return settings.test(input);
    }
}
