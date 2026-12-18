package com.agentops.aiopsagent.execution;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.runner.ContainerHttpProbe;
import tools.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.Set;

/** The intersection of this operator policy and the versioned OpenAPI is executable. */
public final class ExecutionPolicy {
    private static final Set<String> OPERATIONS = Set.of("GET /users/me", "GET /actuator/health",
            "POST /auth/login", "POST /auth/register", "POST /sessions/{sessionId}/reservations",
            "POST /reservations/{id}/cancel", "GET /activities/{id}", "POST /ticket-orders", "GET /ticket-orders/{orderId}",
            "POST /ticket-orders/{orderId}/pay", "POST /ticket-orders/{orderId}/cancel", "POST /ticket-refunds",
            "POST /ticket-refunds/{refundId}/process", "GET /sessions/{sessionId}/seat-layout");
    private ExecutionPolicy() {}

    public static void validateCredentials(JsonNode node) {
        if (node.isArray()) { node.forEach(ExecutionPolicy::validateCredentials); return; }
        if (!node.isObject()) return;
        for (var field : node.properties()) {
            String key = field.getKey().toLowerCase(java.util.Locale.ROOT);
            if (key.equals("password") && !"{password}".equals(field.getValue().asString(""))) reject();
            if (Set.of("authorization","accesstoken","refreshtoken","api_key","apikey").contains(key)) reject();
            validateCredentials(field.getValue());
        }
        if (node.has("equals") && node.path("jsonPath").asString("").toLowerCase(java.util.Locale.ROOT)
                .matches(".*(token|password|authorization|secret).*")) reject();
    }
    public static void validate(JsonNode definition, JsonNode openapi) {
        validateCredentials(definition);
        var ids = new HashSet<String>();
        var bindings = new HashSet<>(Set.of("userId","sessionId","username"));
        boolean loginToken = false;
        int cost = 0;
        for (var step : definition.path("steps")) {
            String type = step.path("type").asString();
            if (type.equals("await") || type.equals("concurrent")) {
                unique(ids, step);
                if (type.equals("concurrent")) {
                    if (step.path("concurrency").asInt() > 4 || step.path("repetitions").asInt() > 12
                            || step.path("step").has("extract")) reject();
                    cost += step.path("repetitions").asInt();
                }
                step = step.path("step");
            }
            unique(ids, step);
            cost++;
            switch (step.path("type").asString()) {
                case "http" -> {
                    String method = step.path("method").asString(), path = step.path("path").asString();
                    boolean basic = step.path("basicCheck").asBoolean(false);
                    if (basic) {
                        if (!ContainerHttpProbe.basicTemplate(method,path) || step.has("body") || step.has("extract")
                                || step.has("credentialRef") && (!"initial-user".equals(step.path("credentialRef").asString(""))
                                || !(path.startsWith("/admin/") || path.startsWith("/publisher/")))) reject();
                    } else if (!OPERATIONS.contains(method + " " + path)) reject();
                    if (!path.equals("/actuator/health") && !openapi.path("paths").path(path)
                            .has(method.toLowerCase(java.util.Locale.ROOT))) reject();
                    if (step.has("credentialRef") && !Set.of("initial-user", "login-token").contains(step.get("credentialRef").asString())) reject();
                    if ("login-token".equals(step.path("credentialRef").asString("")) && !loginToken) reject();
                    if (!basic) for (String name : Set.of("id","orderId","refundId"))
                        if (path.contains("{"+name+"}") && !bindings.contains(name)) reject();
                    if (path.equals("/auth/login") && !type.equals("concurrent")) loginToken = true;
                    if (path.startsWith("/auth/")) {
                        var body = step.path("body");
                        boolean fresh = path.equals("/auth/register") && "{newUsername}".equals(body.path("username").asString(""));
                        if (body.size() != 2 || (!fresh && !body.path("username").asString("").equals("{username}"))
                                || !body.path("password").asString("").equals("{password}")) reject();
                    } else if (!basic && Set.of("/ticket-orders","/ticket-refunds").contains(path)) {
                        if (!TicketCase.validBody(path,step.path("body"),bindings)) reject();
                    } else if (step.has("body") && !step.path("body").isEmpty()) reject();
                    validateExpectations(step,bindings);
                    for (var entry : step.path("extract").properties()) {
                        if (!entry.getKey().matches("[A-Za-z][A-Za-z0-9_]{0,39}") ||
                                Set.of("sessionId","paidSessionId","paidZoneId","userId","username","password").contains(entry.getKey())
                                || !Set.of("$.id","$.reservationId","$.sessionId","$.userId","$.status","$.role","$.orderId","$.tickets[0].ticketId","$.refundId").contains(entry.getValue().asString())) reject();
                        bindings.add(entry.getKey());
                    }
                }
                case "readonlyProbe" -> {
                    if (!Set.of("reservation-balance","initial-user-state","ticket-stock").contains(step.path("probeId").asString())
                            || step.path("arguments").size() > 0) reject();
                    validateExpectations(step,bindings);
                    for (var check : step.path("expect")) if (check.has("status")) reject();
                }
                default -> reject();
            }
        }
        if (cost > 60) reject();
    }
    private static void validateExpectations(JsonNode step, Set<String> bindings) {
        for (var check : step.path("expect")) {
            String value = check.path("equals").asString("");
            if (value.matches("\\{[A-Za-z][A-Za-z0-9_]*}") && !bindings.contains(value.substring(1,value.length()-1))) reject();
        }
    }
    private static void unique(Set<String> ids, JsonNode step) {
        if (!ids.add(step.path("id").asString())) reject();
    }
    private static void reject() { throw ApiException.invalid("Step exceeds the registered execution policy"); }
}
