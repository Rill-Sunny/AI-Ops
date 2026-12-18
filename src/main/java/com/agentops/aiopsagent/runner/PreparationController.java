package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@Profile("api")
@RequestMapping("/api/tasks/{id}")
public class PreparationController {
    private final PreparationService preparations;
    public PreparationController(PreparationService preparations) { this.preparations = preparations; }
    @GetMapping("/preparation")
    PreparationStore.View get(@PathVariable String id, HttpServletRequest request) {
        return preparations.get(id, ApiAccess.from(request));
    }
    @GetMapping("/evidence/{evidenceId}")
    JsonNode evidence(@PathVariable String id, @PathVariable String evidenceId, HttpServletRequest request) {
        return preparations.evidence(id, evidenceId, ApiAccess.from(request));
    }
    @GetMapping("/attempts/{attemptId}")
    PreparationStore.View attempt(@PathVariable String id, @PathVariable String attemptId, HttpServletRequest request) {
        return preparations.attempt(id, attemptId, ApiAccess.from(request));
    }
    @PostMapping("/cleanup")
    ResponseEntity<PreparationStore.View> cleanup(@PathVariable String id, HttpServletRequest request) {
        return ResponseEntity.accepted().body(preparations.requestCleanup(id, ApiAccess.from(request)));
    }
    @PostMapping("/execute/{mode}")
    ResponseEntity<PreparationStore.View> execute(@PathVariable String id, @PathVariable String mode, HttpServletRequest request) {
        return ResponseEntity.accepted().body(preparations.execute(id, ApiAccess.from(request), mode));
    }
}
