package com.agentops.aiopsagent.rules;

import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
@RequestMapping("/api/projects/{projectId}/rule-versions")
public class RuleController {
    private final RuleService rules;
    public RuleController(RuleService rules) { this.rules = rules; }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    RuleService.Version register(@PathVariable String projectId,
            @Valid @RequestBody RuleService.Registration input, HttpServletRequest request) {
        var access = ApiAccess.from(request);
        access.require(projectId, "rule:write");
        return rules.register(projectId, input, access.clientId());
    }
    @GetMapping("/{version}")
    RuleService.Version get(@PathVariable String projectId, @PathVariable String version, HttpServletRequest request) {
        ApiAccess.from(request).require(projectId, "rule:read");
        return rules.get(projectId, version);
    }
}
