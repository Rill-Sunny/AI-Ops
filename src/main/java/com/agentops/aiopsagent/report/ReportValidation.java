package com.agentops.aiopsagent.report;

import com.agentops.aiopsagent.investigation.InvestigationEvidence;
import com.agentops.aiopsagent.task.TaskService;
import tools.jackson.databind.JsonNode;

import java.util.*;

final class ReportValidation {
    private static final Set<String> VALID_STOPS = Set.of("COMPLETED", "ONE_SHOT_COMPLETE", "STEP_LIMIT", "MODEL_CALL_LIMIT",
            "COST_LIMIT", "TIME_LIMIT", "CONTEXT_LIMIT", "COST_ESTIMATE_EXCEEDED", "TOOL_ERROR");

    static void check(TaskService.Task task, List<ReportService.Attempt> attempts, JsonNode execution, Set<String> issues) {
        var mode = execution.path("mode").asString("");
        var inv = execution.path("investigation");
        if (!Set.of("AGENT","ONE_SHOT","FIXED_RULES").contains(mode)) issues.add("UNKNOWN_EXECUTION_MODE");
        if (mode.equals("FIXED_RULES")) {
            if (!inv.isMissingNode() || execution.has("caseAssessments") || execution.has("reproduction"))
                issues.add("UNEXPECTED_DIAGNOSTIC_DATA");
            return;
        }
        var stop = inv.path("stopReason").asString("");
        if (!VALID_STOPS.contains(stop)) issues.add(stop.equals("OUTPUT_TRUNCATED") ? "OUTPUT_TRUNCATED" : "INCOMPLETE_INVESTIGATION");
        if (!inv.isObject() || !mode.equals(inv.path("mode").asString("")) || !inv.path("evidence").isArray()
                || !inv.path("hypotheses").isArray() || !inv.path("rounds").isArray()
                || !inv.path("modelCalls").isIntegralNumber() || inv.path("rounds").size()!=inv.path("modelCalls").asInt()
                || !inv.path("history").isArray() || !inv.path("steps").isIntegralNumber()
                || inv.path("history").size()!=inv.path("steps").asInt()
                || !execution.path("totalCostMicros").isIntegralNumber()) issues.add("INVALID_INVESTIGATION_STRUCTURE");
        for (var round : inv.path("rounds")) {
            String status = round.path("status").asString("");
            if (status.equals("OUTPUT_TRUNCATED")) issues.add("OUTPUT_TRUNCATED");
            else if (!status.equals("PLANNED") && !VALID_STOPS.contains(status)) issues.add("INVALID_MODEL_ROUND");
        }

        var catalog = new HashMap<String,Integer>();
        int count = task.snapshot().path("cases").size();
        for (var evidence : inv.path("evidence")) {
            var id = evidence.path("evidenceId").asString("");
            var scope = evidence.path("scope");
            int index = caseIndex(evidence, count);
            boolean valid = InvestigationEvidence.isEvidenceId(id) && index >= 0
                    && task.taskId().equals(scope.path("taskId").asString(""))
                    && Objects.equals(task.attemptId(),scope.path("attemptId").asString(""))
                    && task.snapshot().path("projectVersion").path("sourceSha").equals(scope.path("revision"))
                    && task.snapshot().path("ruleVersion").path("version").equals(scope.path("ruleVersion"))
                    && !evidence.path("sourceReference").asString("").isBlank()
                    && !evidence.path("signal").asString("").isBlank() && !evidence.path("quality").asString("").isBlank();
            if (!valid || catalog.putIfAbsent(id,index) != null) issues.add("INVALID_EVIDENCE");
        }
        for (var hypothesis : inv.path("hypotheses")) {
            int index = caseIndex(hypothesis, count);
            boolean knownKind = Arrays.stream(InvestigationEvidence.Kind.values()).anyMatch(k -> k.name().equals(hypothesis.path("kind").asString("")));
            if (index < 0 || !knownKind || !Set.of("CONFIRMED","SUPPORTED","CONFLICTING","CONTRADICTED","INSUFFICIENT_EVIDENCE")
                    .contains(hypothesis.path("status").asString(""))) issues.add("INVALID_HYPOTHESIS");
            references(hypothesis.path("supports"), index, catalog, issues);
            references(hypothesis.path("opposes"), index, catalog, issues);
            if ("CONFIRMED".equals(hypothesis.path("status").asString("")) && hypothesis.path("supports").isEmpty())
                issues.add("UNSUPPORTED_CONCLUSION");
        }
        if (!mode.equals("AGENT")) return;
        var replay = execution.path("reproduction");
        var cases = execution.path("cases");
        var first = replay.path("first");
        var assessments = execution.path("caseAssessments");
        if (!assessments.isArray() || assessments.size()!=count || !replay.path("attempts").isArray()
                || !replay.path("failures").isArray() || !replay.path("stopReason").isString()
                || !Objects.equals(task.attemptId(),first.path("attemptId").asString(""))
                || !cases.equals(first.path("business").path("cases"))) issues.add("INCOMPLETE_REPRODUCTION");
        var childIds = new HashSet<String>();
        for (var recorded : replay.path("attempts")) {
            String id = recorded.path("attemptId").asString("");
            var child = attempts.stream().filter(a -> a.ordinal()>0 && a.id().equals(id)).findFirst();
            if (!childIds.add(id) || child.isEmpty() || child.get().ordinal()!=recorded.path("ordinal").asInt(-1)
                    || !child.get().execution().path("cases").equals(recorded.path("business").path("cases")))
                issues.add("INVALID_ATTEMPT_REFERENCE");
        }
        if (childIds.size() != attempts.stream().filter(a -> a.ordinal()>0).count()) issues.add("INCOMPLETE_REPRODUCTION");
        Set<Integer> seen = new HashSet<>();
        for (var row : assessments) {
            int index = caseIndex(row,count);
            if (index < 0 || !seen.add(index) || !row.path("caseId").equals(cases.path(index).path("caseId"))
                    || !row.path("businessOutcome").equals(cases.path(index).path("outcome")) || !row.path("classification").isString()) {
                issues.add("INVALID_ASSESSMENT");
                continue;
            }
            references(row.path("evidenceIds"), index, catalog, issues);
            String expected = reference(task.taskId(),task.attemptId(),index);
            var permitted = new HashSet<String>();
            for (var child : attempts) {
                if (child.ordinal()>0 && child.execution().path("cases").path(index).path("caseId").equals(row.path("caseId")))
                    permitted.add(reference(task.taskId(),child.id(),index));
            }
            if (!row.path("firstReference").asString("").equals(expected) || !row.path("attemptReferences").isArray())
                issues.add("INVALID_ATTEMPT_REFERENCE");
            for (var ref : row.path("attemptReferences")) if (!permitted.remove(ref.asString(""))) issues.add("INVALID_ATTEMPT_REFERENCE");
            if (!permitted.isEmpty()) issues.add("INVALID_ATTEMPT_REFERENCE");
        }
    }

    private static void references(JsonNode refs, int index, Map<String,Integer> catalog, Set<String> issues) {
        if (!refs.isArray()) issues.add("INVALID_REFERENCE_LIST");
        for (var ref : refs) if (!Objects.equals(catalog.get(ref.asString("")),index)) issues.add("INVALID_EVIDENCE_REFERENCE");
    }
    private static int caseIndex(JsonNode row, int count) {
        var node = row.path("caseIndex");
        return node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= 0 && node.intValue()<count ? node.intValue() : -1;
    }
    private static String reference(String task, String attempt, int index) {
        return "/api/tasks/" + task + "/attempts/" + attempt + "#/result/execution/cases/" + index;
    }
}
