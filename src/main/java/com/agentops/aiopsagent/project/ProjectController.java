package com.agentops.aiopsagent.project;

import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
@RequestMapping("/api/projects")
public class ProjectController {
    private final ProjectService projects;
    public ProjectController(ProjectService projects) { this.projects = projects; }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    ProjectService.Project register(@Valid @RequestBody ProjectService.Registration input, HttpServletRequest request) {
        ApiAccess.from(request).require(input.projectId(), "project:write");
        return projects.register(input);
    }
    @GetMapping("/{id}")
    ProjectService.Project get(@PathVariable String id, HttpServletRequest request) {
        ApiAccess.from(request).require(id, "project:read");
        return projects.get(id);
    }
    @PostMapping("/{id}/versions") @ResponseStatus(HttpStatus.CREATED)
    ProjectService.Version registerVersion(@PathVariable String id,
            @Valid @RequestBody ProjectService.VersionRegistration input, HttpServletRequest request) {
        ApiAccess.from(request).require(id, "project:write");
        return projects.registerVersion(id, input);
    }
    @GetMapping("/{id}/versions/{version}")
    ProjectService.Version version(@PathVariable String id, @PathVariable String version, HttpServletRequest request) {
        ApiAccess.from(request).require(id, "project:read");
        return projects.version(id, version);
    }
}
