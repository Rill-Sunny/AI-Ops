package com.agentops.aiopsagent.investigation;

import com.agentops.aiopsagent.api.JsonSupport;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** The registry and executor share the same closed set of task-local evidence readers. */
final class EvidenceTools {
    private static final Set<String> OUTCOMES = Set.of("PASS", "FAIL", "TIMEOUT", "ERROR", "INCONCLUSIVE", "NOT_RUN");
    private static final Set<String> REASONS = Set.of("MATCHED", "EARLIER_STEP", "NO_CONFIRMED_RULE", "DEADLINE",
            "EXECUTION_ERROR", "NO_EXPECTATION", "MISSING_TOKEN", "EXTRACTION", "HTTP_STATUS", "RESPONSE_SHAPE",
            "VALUE_MISMATCH", "TERMINAL_STATE", "INTERRUPTED", "PROBE_ERROR", "AWAIT_DEADLINE", "GROUP",
            "GROUP_DEADLINE", "RESULT_UNKNOWN");

    private enum Tool {
        CASE_SUMMARY("case_summary", false),
        STEP_OUTCOMES("step_outcomes", true),
        EVIDENCE_COUNTS("evidence_counts", true),
        QUERY_LOGS("query_logs", true),
        QUERY_TRACE("query_trace", true),
        QUERY_DATABASE("query_database", true),
        QUERY_MIDDLEWARE("query_middleware", true),
        LOCATE_SOURCE("locate_source", true),
        READ_REFERENCE("read_reference", true),
        RETRIEVE_KNOWLEDGE("retrieve_knowledge", true),
        SEARCH_WEB("search_web", true),
        READ_WEB_PAGE("read_web_page", true);

        final String id;
        final boolean needsCase;

        Tool(String id, boolean needsCase) {
            this.id = id;
            this.needsCase = needsCase;
        }

        static Tool named(String id) {
            for (Tool tool : values()) if (tool.id.equals(id)) return tool;
            throw new IllegalArgumentException("Unregistered evidence tool");
        }
    }

    static final List<String> NAMES = Arrays.stream(Tool.values()).map(tool -> tool.id).toList();
    private static final List<String> SUMMARY_TOOLS = List.of(Tool.CASE_SUMMARY.id, Tool.STEP_OUTCOMES.id, Tool.EVIDENCE_COUNTS.id);
    private final int caseCount;
    private final Supplier<JsonNode> report;
    private final InvestigationEvidence evidence;
    private JsonNode cases;

    EvidenceTools(int caseCount, Supplier<JsonNode> report, InvestigationEvidence evidence) {
        this.caseCount = caseCount;
        this.report = report;
        this.evidence = evidence;
    }

    List<String> names() {
        if (evidence == null) return SUMMARY_TOOLS;
        return evidence.webEnabled() ? NAMES : NAMES.stream().filter(id -> !InvestigationEvidence.isWebTool(id)).toList();
    }
    List<InvestigationEvidence.Entry> entries() { return evidence == null ? List.of() : evidence.entries(); }
    List<InvestigationEvidence.Hypothesis> hypotheses() { return evidence == null ? List.of() : evidence.hypotheses(); }
    void propose(JsonNode proposals) {
        if (evidence == null) throw new IllegalArgumentException("Evidence reader unavailable");
        evidence.propose(proposals);
    }

    InvestigationLoop.Action validate(JsonNode action) {
        Tool tool = Tool.named(action.path("tool").asString(""));
        boolean hasTopic = tool == Tool.SEARCH_WEB && action.has("topic");
        int fieldCount = tool == Tool.READ_WEB_PAGE || hasTopic ? 3 : tool.needsCase ? 2 : 1;
        if (!names().contains(tool.id) || !action.isObject() || action.size() != fieldCount) {
            throw new IllegalArgumentException("Unexpected tool arguments");
        }
        Integer index = null;
        if (tool.needsCase) {
            JsonNode value = action.path("caseIndex");
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 0 || value.asInt() >= caseCount) {
                throw new IllegalArgumentException("Invalid task-local case index");
            }
            index = value.asInt();
        }
        if (tool == Tool.READ_WEB_PAGE) {
            var result = action.path("resultId");
            if (!result.isString() || !evidence.ownsResult(index, result.asString())) throw new IllegalArgumentException("Unknown web result");
            return new InvestigationLoop.Action(tool.id, index, result.asString());
        }
        if (hasTopic) {
            JsonNode topic = action.get("topic");
            if (!topic.isString()) throw new IllegalArgumentException("Expected registered search topic");
            return new InvestigationLoop.Action(tool.id, index, null, InvestigationEvidence.SearchTopic.valueOf(topic.asString()));
        }
        return new InvestigationLoop.Action(tool.id, index);
    }

    void load() {
        if (cases == null) {
            JsonNode results = report.get().path("cases");
            if (!results.isArray() || results.size() != caseCount) throw new IllegalStateException("Incomplete case results");
            cases = results;
        }
    }

    JsonNode read(InvestigationLoop.Action action, Duration remaining) {
        return switch (Tool.named(action.tool())) {
            case CASE_SUMMARY -> caseSummary();
            case STEP_OUTCOMES -> stepOutcomes(cases.get(action.caseIndex()));
            case EVIDENCE_COUNTS -> evidenceCounts(cases.get(action.caseIndex()));
            case QUERY_LOGS, QUERY_TRACE, QUERY_DATABASE, QUERY_MIDDLEWARE, LOCATE_SOURCE, READ_REFERENCE,
                 RETRIEVE_KNOWLEDGE, SEARCH_WEB, READ_WEB_PAGE ->
                    evidence.query(action.tool(), action.caseIndex(), action.resultId(), action.topic(), remaining);
        };
    }

    private JsonNode caseSummary() {
        var summary = new ArrayList<>();
        for (JsonNode result : cases) {
            summary.add(Map.of("caseIndex", summary.size(), "outcome", label(result, "outcome", OUTCOMES),
                    "stepCount", result.path("steps").size()));
        }
        return JsonSupport.tree(Map.of("cases", summary));
    }

    private static JsonNode stepOutcomes(JsonNode result) {
        var summary = new ArrayList<>();
        for (JsonNode step : result.path("steps")) {
            JsonNode code = step.path("httpStatus");
            int status = code.isIntegralNumber() && code.canConvertToInt() ? code.asInt() : 0;
            summary.add(Map.of("stepIndex", summary.size(), "outcome", label(step, "outcome", OUTCOMES),
                    "reason", label(step, "reason", REASONS), "httpStatus", status >= 100 && status <= 599 ? status : 0));
        }
        return JsonSupport.tree(Map.of("steps", summary));
    }

    private static JsonNode evidenceCounts(JsonNode result) {
        int participants = 0;
        int fields = 0;
        JsonNode steps = result.path("steps");
        for (JsonNode step : steps) {
            fields += step.path("observations").size();
            participants += step.path("participants").size();
            for (JsonNode member : step.path("participants")) fields += member.path("observations").size();
        }
        return JsonSupport.tree(Map.of("stepCount", steps.size(), "participantCount", participants, "observedFieldCount", fields));
    }

    private static String label(JsonNode node, String field, Set<String> allowed) {
        String value = node.path(field).asString("");
        return allowed.contains(value) ? value : "UNKNOWN";
    }
}
