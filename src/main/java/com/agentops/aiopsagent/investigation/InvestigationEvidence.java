package com.agentops.aiopsagent.investigation;

import com.agentops.aiopsagent.api.JsonSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** The task-scoped evidence catalog. Provider-facing observations contain only opaque IDs and classifications. */
public final class InvestigationEvidence {
    public record Scope(String taskId, String attemptId, String revision, String ruleVersion) {
        public Scope {
            if (taskId == null || taskId.isBlank() || attemptId == null || attemptId.isBlank()
                    || revision == null || !revision.matches("[0-9a-f]{40}") || ruleVersion == null || ruleVersion.isBlank()) {
                throw new IllegalArgumentException("Incomplete evidence scope");
            }
        }
    }

    @FunctionalInterface
    public interface Reader {
        List<Finding> read(String tool, int caseIndex, Duration remaining);
        default boolean webEnabled() { return false; }
        default List<Finding> search(int caseIndex, SearchTopic topic, Duration remaining) {
            return read("search_web", caseIndex, null, remaining);
        }
        default List<Finding> read(String tool, int caseIndex, String resultId, Duration remaining) {
            if (resultId != null) throw new IllegalArgumentException("Page reader unavailable");
            return read(tool, caseIndex, remaining);
        }
    }

    public enum SourceCategory { RUNTIME, SOURCE, API, RULE, DESIGN, HISTORY, KNOWLEDGE, EXTERNAL_KNOWLEDGE }
    public enum SearchTopic { MYSQL_LOCK_WAITS, REDIS_HEALTH, SPRING_AUTHENTICATION }
    public enum SemanticSummary {
        AUTHENTICATED_PROFILE, RESERVATION_LIFECYCLE, DEPENDENCY_HEALTH, DATABASE_LOCK_WAITS, DOCUMENT_MATCH,
        PROFILE_REQUIRES_ACTIVE_USER, ONE_ACTIVE_RESERVATION_PER_SESSION, CANCELLATION_RESTORES_QUOTA,
        READINESS_INCLUDES_REDIS, LOCK_WAIT_REQUIRES_CORRELATION
    }
    public enum Quality { DIRECT, CONTEXT, UNAVAILABLE }
    public enum Status { CONFIRMED, SUPPORTED, CONFLICTING, CONTRADICTED, INSUFFICIENT_EVIDENCE }
    public enum Kind {
        AUTHENTICATION_REJECTED, ACCOUNT_DISABLED, RESERVATION_ALREADY_ACTIVE, RESERVATION_NOT_ACTIVE,
        REDIS_UNAVAILABLE, LOCK_CONTENTION
    }

    /** Each signal is emitted only by its registered source. Missing capability may be reported by any reader. */
    public enum Signal {
        LOG_HTTP_401("query_logs"), LOG_HTTP_403("query_logs"), LOG_HTTP_409("query_logs"),
        LOG_HTTP_503("query_logs"), LOG_HTTP_OTHER("query_logs"),
        TRACE_UNAUTHORIZED("query_trace"), TRACE_FORBIDDEN("query_trace"), TRACE_ALREADY_ACTIVE("query_trace"),
        TRACE_NOT_ACTIVE("query_trace"), TRACE_HTTP_503("query_trace"), TRACE_HTTP_OTHER("query_trace"),
        TRACE_PROFILE_REJECTED("query_trace"), TRACE_HEALTH_UNAVAILABLE("query_trace"),
        TRACE_DB_SPAN_HIGH("query_trace"),
        DB_USER_ACTIVE("query_database"), DB_USER_DISABLED("query_database"), DB_RESERVATION_ACTIVE("query_database"),
        DB_RESERVATION_INACTIVE("query_database"), DB_LOCK_WAIT("query_database"), DB_NO_LOCK_WAIT("query_database"),
        DB_OTHER("query_database"), REDIS_REACHABLE("query_middleware"), REDIS_UNAVAILABLE("query_middleware"),
        RABBIT_REACHABLE("query_middleware"),
        SOURCE_AUTH_REQUIRED("locate_source"), SOURCE_ALREADY_ACTIVE("locate_source"), SOURCE_NOT_ACTIVE("locate_source"),
        SOURCE_DISABLED_USER("locate_source"), SOURCE_HEALTH_REDIS("locate_source"),
        LOCK_WAIT_REFERENCE("read_reference"),
        KNOWLEDGE_SOURCE("retrieve_knowledge"), KNOWLEDGE_API("retrieve_knowledge"), KNOWLEDGE_RULE("retrieve_knowledge"),
        KNOWLEDGE_DESIGN("retrieve_knowledge"), KNOWLEDGE_HISTORY("retrieve_knowledge"),
        WEB_SEARCH_RESULT("search_web"), WEB_PAGE_VERIFIED("read_web_page"), WEB_VERSION_MISMATCH("read_web_page"),
        WEB_UNVERIFIED_PAGE("read_web_page"), WEB_NO_RESULTS("search_web"), WEB_BUDGET_LIMIT(null), WEB_UNAVAILABLE(null),
        SOURCE_UNAVAILABLE(null);

        private final String tool;
        Signal(String tool) { this.tool = tool; }
    }

    public record Finding(Signal signal, Quality quality, String sourceReference, Instant windowStart, Instant windowEnd,
                          String correlationId, SemanticSummary summary, String resultId) {
        public Finding(Signal signal, Quality quality, String sourceReference, Instant windowStart, Instant windowEnd,
                       String correlationId) {
            this(signal, quality, sourceReference, windowStart, windowEnd, correlationId, null, null);
        }
        public Finding(Signal signal, Quality quality, String sourceReference, Instant windowStart, Instant windowEnd) {
            this(signal, quality, sourceReference, windowStart, windowEnd, null);
        }
        public static Finding knowledge(Signal signal, String reference, Instant start, Instant end, SemanticSummary summary) {
            return new Finding(signal, Quality.CONTEXT, reference, start, end, null, Objects.requireNonNull(summary), null);
        }
        public static Finding searchHit(String reference, Instant start, Instant end, String resultId, SemanticSummary summary) {
            return new Finding(Signal.WEB_SEARCH_RESULT, Quality.CONTEXT, reference, start, end, null,
                    Objects.requireNonNull(summary), Objects.requireNonNull(resultId));
        }
        public Finding {
            Objects.requireNonNull(signal);
            Objects.requireNonNull(quality);
            if (sourceReference == null || sourceReference.isBlank() || sourceReference.length() > 512
                    || sourceReference.chars().anyMatch(Character::isISOControl)
                    || windowStart == null || windowEnd == null || windowEnd.isBefore(windowStart)
                    || (correlationId != null && !correlationId.matches("[A-Za-z0-9_-]{1,80}"))
                    || (resultId != null && !isResultId(resultId)) || ((signal == Signal.WEB_SEARCH_RESULT) != (resultId != null))) {
                throw new IllegalArgumentException("Invalid evidence reference or time window");
            }
        }
    }

    public record Entry(String evidenceId, Scope scope, int caseIndex, String tool, SourceCategory sourceCategory,
                        Signal signal, Quality quality, String sourceReference, Instant windowStart, Instant windowEnd,
                        String correlationId, SemanticSummary summary, String resultId) {}
    public record Hypothesis(int caseIndex, Kind kind, List<String> supports, List<String> opposes, Status status) {}

    private static final Pattern ID = Pattern.compile("ev-[0-9a-f]{24}");
    private static final Pattern RESULT_ID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private final Scope scope;
    private final Reader reader;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final DiagnosisValidator diagnoses;

    public static boolean isEvidenceId(String value) { return value != null && ID.matcher(value).matches(); }
    public static boolean isResultId(String value) { return value != null && RESULT_ID.matcher(value).matches(); }
    public static List<String> toolNames() { return EvidenceTools.NAMES; }

    InvestigationEvidence(Scope scope, Reader reader, int caseCount) {
        this.scope = Objects.requireNonNull(scope);
        this.reader = Objects.requireNonNull(reader);
        this.diagnoses = new DiagnosisValidator(caseCount, entries);
    }

    JsonNode query(String tool, int caseIndex, Duration remaining) {
        return query(tool, caseIndex, null, remaining);
    }

    boolean webEnabled() { return reader.webEnabled(); }

    boolean ownsResult(int caseIndex, String resultId) {
        return isResultId(resultId) && entries.values().stream().anyMatch(entry -> entry.caseIndex() == caseIndex
                && entry.signal() == Signal.WEB_SEARCH_RESULT && resultId.equals(entry.resultId()));
    }

    JsonNode query(String tool, int caseIndex, String resultId, Duration remaining) {
        return query(tool, caseIndex, resultId, null, remaining);
    }

    JsonNode query(String tool, int caseIndex, String resultId, SearchTopic topic, Duration remaining) {
        if (isWebTool(tool) && !reader.webEnabled()) throw new IllegalArgumentException("Web tools disabled");
        if (topic != null && !tool.equals("search_web")) throw new IllegalArgumentException("Unexpected search topic");
        if (tool.equals("read_web_page") ? !ownsResult(caseIndex, resultId) : resultId != null)
            throw new IllegalArgumentException("Invalid task-local result ID");
        List<Finding> findings = tool.equals("search_web")
                ? reader.search(caseIndex, topic, remaining) : reader.read(tool, caseIndex, resultId, remaining);
        if (findings.isEmpty() || findings.size() > 32) throw new IllegalArgumentException("Invalid number of findings");
        var collected = new LinkedHashMap<String, Entry>();
        for (Finding finding : findings) {
            SourceCategory category = category(tool, finding.signal());
            validate(tool, category, finding);
            ObjectNode identity = (ObjectNode) JsonSupport.tree(finding);
            // The Day09 identity did not include optional retrieval fields. Preserve its IDs on re-import.
            if (finding.summary() == null) identity.remove("summary");
            if (finding.resultId() == null) identity.remove("resultId");
            String digest = JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(List.of(scope, caseIndex, tool, identity))));
            String id = "ev-" + digest.substring(0, 24);
            collected.put(id, new Entry(id, scope, caseIndex, tool, category, finding.signal(), finding.quality(),
                    finding.sourceReference(), finding.windowStart(), finding.windowEnd(), finding.correlationId(),
                    finding.summary(), finding.resultId()));
        }
        entries.putAll(collected);
        var visible = new ArrayList<>();
        for (Entry entry : collected.values()) {
            var view = new LinkedHashMap<String,Object>(Map.of("evidenceId", entry.evidenceId(), "sourceCategory", entry.sourceCategory(),
                    "signal", entry.signal(), "quality", entry.quality()));
            if (entry.summary() != null) view.put("summary", entry.summary());
            if (entry.resultId() != null) view.put("resultId", entry.resultId());
            visible.add(view);
        }
        return JsonSupport.tree(Map.of("evidence", visible));
    }

    static boolean isWebTool(String tool) { return tool.equals("search_web") || tool.equals("read_web_page"); }

    private static SourceCategory category(String tool, Signal signal) {
        return switch (tool) {
            case "locate_source" -> SourceCategory.SOURCE;
            case "retrieve_knowledge" -> switch (signal) {
                case KNOWLEDGE_SOURCE -> SourceCategory.SOURCE;
                case KNOWLEDGE_API -> SourceCategory.API;
                case KNOWLEDGE_RULE -> SourceCategory.RULE;
                case KNOWLEDGE_DESIGN -> SourceCategory.DESIGN;
                case KNOWLEDGE_HISTORY -> SourceCategory.HISTORY;
                default -> SourceCategory.KNOWLEDGE;
            };
            case "read_reference", "search_web", "read_web_page" -> SourceCategory.EXTERNAL_KNOWLEDGE;
            case "query_logs", "query_trace", "query_database", "query_middleware" -> SourceCategory.RUNTIME;
            default -> throw new IllegalArgumentException("Unregistered evidence source");
        };
    }

    private static void validate(String tool, SourceCategory category, Finding finding) {
        Signal signal = finding.signal();
        if (signal.tool != null && !tool.equals(signal.tool)) throw new IllegalArgumentException("Wrong evidence source");
        boolean webFailure = switch (signal) {
            case WEB_NO_RESULTS, WEB_BUDGET_LIMIT, WEB_UNAVAILABLE, WEB_VERSION_MISMATCH, WEB_UNVERIFIED_PAGE -> true;
            default -> false;
        };
        if (signal == Signal.SOURCE_UNAVAILABLE || webFailure) {
            if (finding.quality() != Quality.UNAVAILABLE || finding.summary() != null || (webFailure && !isWebTool(tool)))
                throw new IllegalArgumentException("Invalid capability status");
            return;
        }
        if (finding.quality() == Quality.UNAVAILABLE || (finding.summary() != null) != (tool.equals("retrieve_knowledge") || isWebTool(tool))) {
            throw new IllegalArgumentException("Invalid evidence quality or knowledge summary");
        }
        if (category != SourceCategory.RUNTIME && finding.quality() != Quality.CONTEXT) {
            throw new IllegalArgumentException("Code and reference material supply context only");
        }
    }

    void propose(JsonNode proposals) { diagnoses.propose(proposals); }
    List<Entry> entries() { return List.copyOf(entries.values()); }
    List<Hypothesis> hypotheses() { return diagnoses.evaluate(); }
}
