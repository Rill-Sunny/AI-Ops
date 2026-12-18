package com.agentops.aiopsagent.security;

import com.agentops.aiopsagent.api.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;

public record ApiAccess(String clientId, Set<String> projects, Set<String> operations) {
    public static ApiAccess from(HttpServletRequest request) {
        return (ApiAccess) request.getAttribute(ApiAccess.class.getName());
    }
    public void require(String project, String operation) {
        if (!(projects.contains("*") || projects.contains(project))
                || !(operations.contains("*") || operations.contains(operation))) {
            throw new ApiException(403, "FORBIDDEN", "API key does not permit this project/operation");
        }
    }
}
