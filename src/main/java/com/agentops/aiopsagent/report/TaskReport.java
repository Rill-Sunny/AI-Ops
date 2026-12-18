package com.agentops.aiopsagent.report;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.task.TaskService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

final class TaskReport {
    static final List<String> OUTCOMES = List.of("ERROR", "FAIL", "TIMEOUT", "INCONCLUSIVE", "PASS");
    private static final Set<String> HTTP_METHODS = Set.of("get","post","put","patch","delete","head","options","trace");
    private static final Map<String,String> FOLLOW_UP = Map.of(
            "ACCOUNT_DISABLED","核对该账号是否应处于停用状态，并按已确认规则复查用例的预期状态码。",
            "AUTHENTICATION_REJECTED","核对用例的测试身份与登录步骤，重新验证受保护接口。",
            "RESERVATION_ALREADY_ACTIVE","核对测试账号已有的有效预约，复查重复预约的预期。",
            "RESERVATION_NOT_ACTIVE","核对取消前的预约状态，复查重复取消的响应契约。",
            "REDIS_UNAVAILABLE","检查该环境的 Redis 可用性，恢复后重跑健康检查。",
            "LOCK_CONTENTION","对照同一请求与时间窗的锁等待记录，检查持锁事务。");

    static ObjectNode object() { return (ObjectNode) JsonSupport.tree(Map.of()); }

    static ObjectNode fields(JsonNode source, String... keys) {
        var output = object();
        for (String key : keys) if (source.has(key)) output.set(key, source.get(key));
        return output;
    }

    static ObjectNode build(TaskService.Task task, List<ReportService.Attempt> attempts, List<ReportService.Timeline> events) {
        var report = object();
        var primary = attempts.stream().filter(a -> a.ordinal() == 0).findFirst().orElse(null);
        JsonNode execution = primary == null ? object() : primary.execution();
        var snapshot = task.snapshot();
        var registered = snapshot.path("cases");
        var cases = execution.path("cases");
        var investigation = execution.path("investigation");
        var version = snapshot.path("projectVersion");
        var rules = snapshot.path("ruleVersion");
        var issues = new LinkedHashSet<String>();
        var limits = new LinkedHashSet<String>();

        report.put("schemaVersion", 1);
        report.putNull("publication");
        report.putArray("validationIssues");
        var identity = fields(JsonSupport.tree(task), "taskId","parentTaskId","projectId","status","branch","createdAt","snapshotSha256","attemptId");
        identity.set("projectVersion", fields(version, "version","sourceSha","openapiSha256"));
        identity.set("ruleVersion", fields(rules, "version","contentSha256"));
        report.set("task", identity);
        var summary = report.putObject("results");
        summary.put("preparation", primary == null || primary.state() == null ? "NOT_STARTED" : primary.state());
        summary.put("business", primary == null || primary.outcome() == null ? "NOT_RUN" : primary.outcome());
        if (primary != null && primary.failure() != null) summary.put("failure", primary.failure());
        summary.put("mode", execution.path("mode").asString("NOT_RUN"));

        var coverage = report.putArray("coverage");
        var firstResults = report.putArray("firstResults");
        var executedOperations = new TreeSet<String>();
        boolean finished = primary != null && OUTCOMES.contains(Objects.toString(primary.outcome(),""));
        if (!finished) issues.add("BUSINESS_RESULTS_UNAVAILABLE");
        if (!registered.isArray() || registered.isEmpty()) issues.add("INVALID_CASE_MANIFEST");
        if (!cases.isArray() || cases.size() != registered.size()) issues.add("INCOMPLETE_CASES");
        if (finished && !version.path("sourceSha").equals(execution.path("revision"))) issues.add("REVISION_MISMATCH");
        List<String> outcomes = new ArrayList<>();
        for (int i = 0; i < registered.size(); i++) {
            var registration = registered.path(i);
            var requested = registration.path("definition");
            var planned = requested.path("steps");
            var result = cases.path(i);
            var steps = result.path("steps");
            var row = fields(registration, "caseId","version","contentSha256");
            row.set("ruleRefs", requested.path("ruleRefs"));
            row.put("plannedSteps", planned.size());
            var covered = row.putArray("executedSteps");
            coverage.add(row);
            var first = fields(result, "caseId","outcome","ruleRefs");
            var details = first.putArray("steps");
            if (result.isObject()) firstResults.add(first);
            if (!result.isObject() || !registration.path("caseId").equals(result.path("caseId"))
                    || !requested.path("ruleRefs").equals(result.path("ruleRefs"))
                    || !steps.isArray() || !planned.isArray() || steps.size() != planned.size()) issues.add("INCOMPLETE_CASE_STRUCTURE");
            List<String> stepOutcomes = new ArrayList<>();
            for (int j = 0; j < steps.size(); j++) {
                var step = steps.path(j);
                var definition = planned.path(j);
                var safe = stepResult(step, definition, issues, executedOperations);
                var status = step.path("outcome").asString("");
                details.add(safe);
                if (step.path("attempts").asInt() > 0) covered.add(fields(step, "id","operation"));
                stepOutcomes.add(status);
                if (!status.equals("PASS") && !status.equals("NOT_RUN")) limits.add(step.path("reason").asString("MISSING_STEP_REASON"));
            }
            String outcome = result.path("outcome").asString("");
            if (!OUTCOMES.contains(outcome) || !outcome.equals(stepOutcomes.stream().filter(s -> !s.equals("PASS")).findFirst().orElse("PASS")))
                issues.add("INVALID_CASE_OUTCOME");
            outcomes.add(outcome);
        }
        if (finished && !Objects.equals(primary.outcome(), OUTCOMES.stream().filter(outcomes::contains).findFirst().orElse("PASS")))
            issues.add("BUSINESS_OUTCOME_MISMATCH");
        var paths = version.path("openapi").path("paths");
        long registeredOperations = paths.properties().stream().flatMap(p -> p.getValue().propertyNames().stream())
                .filter(HTTP_METHODS::contains).count();
        var apiCoverage = report.putObject("apiCoverage");
        apiCoverage.put("registeredOperations",registeredOperations).set("observedOperations",JsonSupport.tree(executedOperations));

        var reproductions = report.putArray("reproductions");
        for (var attempt : attempts) if (attempt.ordinal() > 0) {
            var child = reproductions.addObject();
            child.put("attemptId", attempt.id()).put("ordinal", attempt.ordinal()).put("state", attempt.state()).put("business", attempt.outcome());
            var childCases = child.putArray("cases");
            for (var replay : attempt.execution().path("cases")) childCases.add(fields(replay, "caseId","outcome"));
        }
        var replay = execution.path("reproduction");
        if (replay.isObject()) {
            var reproduction = summary.putObject("reproduction");
            reproduction.set("stopReason", replay.path("stopReason"));
            var failures = reproduction.putArray("failures");
            for (var failure : replay.path("failures"))
                failures.add(fields(failure,"caseIndex","caseId","fingerprint","retryable","status","replayCount"));
        }
        var conclusions = report.putObject("diagnosis");
        var assessments = conclusions.putArray("assessments");
        for (var row : execution.path("caseAssessments")) assessments.add(fields(row,"caseIndex","caseId","businessOutcome",
                "classification","firstReference","evidenceIds","attemptReferences"));
        var hypotheses = conclusions.putArray("hypotheses");
        for (var h : investigation.path("hypotheses")) hypotheses.add(fields(h,"caseIndex","kind","status","supports","opposes"));
        conclusions.put("status", investigation.isObject() ? (investigation.path("hypotheses").isEmpty() ?
                "NO_CONFIRMED_CAUSE" : "SEE_HYPOTHESIS_STATUS") : "NOT_RUN");
        var evidence = report.putArray("evidence");
        for (var entry : investigation.path("evidence")) {
            var item = fields(entry,"evidenceId","caseIndex","tool","sourceCategory","signal","quality","sourceReference",
                    "windowStart","windowEnd","correlationId","summary","resultId");
            item.set("scope",fields(entry.path("scope"),"attemptId","taskId","revision","ruleVersion"));
            evidence.add(item);
        }
        ReportValidation.check(task, attempts, execution, issues);
        var accounting = report.putObject("cost");
        if ("FIXED_RULES".equals(execution.path("mode").asString(""))) accounting.put("totalMicrosUsd",0);
        else if (execution.path("totalCostMicros").isIntegralNumber()) accounting.set("totalMicrosUsd",execution.get("totalCostMicros"));
        else accounting.putNull("totalMicrosUsd");
        if (investigation.has("unconfirmedCostMicros")) accounting.set("unconfirmedMicrosUsd", investigation.get("unconfirmedCostMicros"));
        if (execution.path("investigationLimits").has("replay")) accounting.set("replay", execution.path("investigationLimits").get("replay"));
        report.put("stopReason", investigation.path("stopReason").asString(execution.path("reason").asString(finished ? "BUSINESS_FINISHED" : task.status())));
        report.put("performanceComparison","NOT_MEASURED");
        report.set("timeline", JsonSupport.tree(events));
        if (investigation.isObject() && !"COMPLETED".equals(investigation.path("stopReason").asString("")))
            limits.add(investigation.path("stopReason").asString("MISSING_STOP_REASON"));
        if (!"PASS".equals(summary.path("business").asString()) && investigation.path("hypotheses").isEmpty()) limits.add("NO_CONFIRMED_CAUSE");
        report.set("limitations", JsonSupport.tree(limits));
        var recommendations = report.putArray("recommendations");
        if (issues.isEmpty()) for (var h : hypotheses) {
            String advice = FOLLOW_UP.get(h.path("kind").asString(""));
            if ("CONFIRMED".equals(h.path("status").asString("")) && advice != null) {
                var action = recommendations.addObject();
                action.put("suggestion",advice).set("evidenceIds",h.get("supports"));
                action.set("caseIndex",h.get("caseIndex"));
            }
        }
        report.set("validationIssues", JsonSupport.tree(issues));
        report.put("publication", issues.isEmpty() ? "COMPLETE" : "PARTIAL");
        return report;
    }

    private static ObjectNode stepResult(JsonNode step, JsonNode definition, Set<String> issues, Set<String> operations) {
        var out = fields(step, "id","operation","outcome","reason","httpStatus","attempts");
        String type = definition.path("type").asString("");
        String operation = switch (type) {
            case "http" -> definition.path("method").asString("") + " " + definition.path("path").asString("");
            case "readonlyProbe" -> definition.path("probeId").asString("");
            default -> type;
        };
        String outcome = step.path("outcome").asString("");
        if (!step.path("id").isString() || !step.path("id").equals(definition.path("id"))
                || (!OUTCOMES.contains(outcome) && !outcome.equals("NOT_RUN")) || !step.path("reason").isString()
                || operation.isEmpty() || !operation.equals(step.path("operation").asString(""))
                || !step.path("httpStatus").isIntegralNumber() || !step.path("attempts").isIntegralNumber()
                || step.path("attempts").asInt(-1)<0) issues.add("INVALID_STEP");
        var expected = out.putArray("expectedHttpStatuses");
        for (var assertion : definition.path("expect")) if (assertion.path("status").isIntegralNumber()) expected.add(assertion.get("status"));
        int status = step.path("httpStatus").asInt();
        out.put("expectedRejection", "PASS".equals(step.path("outcome").asString("")) && status >= 400
                && expected.valueStream().anyMatch(code -> code.asInt()==status));
        if (status > 0 && definition.path("type").asString("").equals("http")) operations.add(step.path("operation").asString(""));
        if (!step.path("participants").isArray() || (!type.equals("concurrent") && !step.path("participants").isEmpty()))
            issues.add("INVALID_STEP");
        var participants = out.putArray("participants");
        var nested = definition.path("step");
        for (var child : step.path("participants")) {
            if (!nested.path("id").equals(child.path("id")) || !OUTCOMES.contains(child.path("outcome").asString("")))
                issues.add("INVALID_PARTICIPANT");
            participants.add(stepResult(child,nested,issues,operations));
        }
        if ("concurrent".equals(definition.path("type").asString("")) && "GROUP".equals(step.path("reason").asString(""))
                && participants.size()!=definition.path("repetitions").asInt()) issues.add("INCOMPLETE_PARTICIPANTS");
        return out;
    }
}
