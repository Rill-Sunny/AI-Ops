package com.agentops.aiopsagent.cases;

import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
@RequestMapping("/api/projects/{projectId}/cases")
public class CaseController {
    private final CaseService cases;
    public CaseController(CaseService cases) { this.cases = cases; }
    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    CaseService.Version register(@PathVariable String projectId,
            @Valid @RequestBody CaseService.Registration input, HttpServletRequest request) {
        ApiAccess.from(request).require(projectId, "case:write");
        return cases.register(projectId, input);
    }
    @GetMapping("/{caseId}/versions/{version}")
    CaseService.Version get(@PathVariable String projectId, @PathVariable String caseId,
            @PathVariable String version, HttpServletRequest request) {
        ApiAccess.from(request).require(projectId, "case:read");
        return cases.get(projectId, caseId, version);
    }
}
