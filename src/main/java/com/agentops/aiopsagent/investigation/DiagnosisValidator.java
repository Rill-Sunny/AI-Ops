package com.agentops.aiopsagent.investigation;

import com.agentops.aiopsagent.investigation.InvestigationEvidence.*;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.agentops.aiopsagent.investigation.InvestigationEvidence.Signal.*;

/** Links proposals to the evidence actually collected and grades the bounded operational claims. */
final class DiagnosisValidator {
    private record Key(int caseIndex, Kind kind) {}
    private record Links(Set<String> supports, Set<String> opposes) {}
    private final int caseCount;
    private final Map<String, Entry> evidence;
    private final Map<Key, Links> proposals = new LinkedHashMap<>();

    DiagnosisValidator(int caseCount, Map<String, Entry> evidence) {
        this.caseCount = caseCount;
        this.evidence = evidence;
    }

    void propose(JsonNode items) {
        if (!items.isArray() || items.size() > 8) throw new IllegalArgumentException("Invalid hypothesis list");
        var staged = new LinkedHashMap<Key, Links>();
        for (JsonNode item : items) {
            JsonNode index = item.path("caseIndex");
            if (!item.isObject() || item.size() != 4 || !index.isIntegralNumber() || !index.canConvertToInt()
                    || index.intValue() < 0 || index.intValue() >= caseCount) throw new IllegalArgumentException("Invalid hypothesis");
            var key = new Key(index.intValue(), Kind.valueOf(item.path("kind").asString("")));
            var support = references(key, item.path("supports"), true);
            var opposition = references(key, item.path("opposes"), false);
            if (staged.put(key, new Links(support, opposition)) != null) throw new IllegalArgumentException("Repeated hypothesis");
        }
        // Stage the whole model turn before changing the durable hypothesis history.
        staged.forEach((key, links) -> {
            var existing = proposals.computeIfAbsent(key, ignored -> new Links(new LinkedHashSet<>(), new LinkedHashSet<>()));
            existing.supports().addAll(links.supports());
            existing.opposes().addAll(links.opposes());
        });
    }

    private Set<String> references(Key key, JsonNode ids, boolean support) {
        if (!ids.isArray() || ids.size() > 16) throw new IllegalArgumentException("Invalid evidence references");
        var result = new LinkedHashSet<String>();
        for (JsonNode id : ids) {
            String ref = id.asString("");
            Entry entry = evidence.get(ref);
            if (!id.isString() || entry == null || entry.caseIndex() != key.caseIndex() || !result.add(ref)
                    || !(support ? supports(key.kind(), entry.signal()) || relatedKnowledge(key.kind(), entry)
                                 : opposes(key.kind(), entry.signal()))) {
                throw new IllegalArgumentException("Unrelated or invalid evidence reference");
            }
        }
        return result;
    }

    private static boolean relatedKnowledge(Kind kind, Entry entry) {
        if (entry.summary() == null || entry.quality() != Quality.CONTEXT || entry.signal() == WEB_SEARCH_RESULT) return false;
        return switch (entry.summary()) {
            case AUTHENTICATED_PROFILE, PROFILE_REQUIRES_ACTIVE_USER -> kind == Kind.ACCOUNT_DISABLED || kind == Kind.AUTHENTICATION_REJECTED;
            case RESERVATION_LIFECYCLE, ONE_ACTIVE_RESERVATION_PER_SESSION, CANCELLATION_RESTORES_QUOTA ->
                    kind == Kind.RESERVATION_ALREADY_ACTIVE || kind == Kind.RESERVATION_NOT_ACTIVE;
            case DEPENDENCY_HEALTH, READINESS_INCLUDES_REDIS -> kind == Kind.REDIS_UNAVAILABLE;
            case DATABASE_LOCK_WAITS, LOCK_WAIT_REQUIRES_CORRELATION -> kind == Kind.LOCK_CONTENTION;
            case DOCUMENT_MATCH -> false;
        };
    }

    List<Hypothesis> evaluate() {
        var result = new ArrayList<Hypothesis>();
        proposals.forEach((key, links) -> {
            var against = new LinkedHashSet<String>();
            for (String ref : links.opposes()) {
                if (key.kind() != Kind.LOCK_CONTENTION || matchingSpan(evidence.get(ref), links)) against.add(ref);
            }
            // A later observation remains relevant even if the next plan omits contrary evidence.
            for (Entry entry : evidence.values()) {
                if (entry.caseIndex() == key.caseIndex() && direct(entry) && opposes(key.kind(), entry.signal())
                        && (key.kind() != Kind.LOCK_CONTENTION || matchingSpan(entry, links))) {
                    against.add(entry.evidenceId());
                }
            }
            Set<Signal> observed = EnumSet.noneOf(Signal.class);
            for (String id : links.supports()) {
                var entry = evidence.get(id);
                if (direct(entry)) observed.add(entry.signal());
            }
            boolean counter = against.stream().map(evidence::get).anyMatch(DiagnosisValidator::direct);
            Status status;
            if (counter) status = observed.isEmpty() ? Status.CONTRADICTED : Status.CONFLICTING;
            else if (confirmed(key.kind(), observed, links)) status = Status.CONFIRMED;
            else status = observed.isEmpty() ? Status.INSUFFICIENT_EVIDENCE : Status.SUPPORTED;
            result.add(new Hypothesis(key.caseIndex(), key.kind(), List.copyOf(links.supports()), List.copyOf(against), status));
        });
        return List.copyOf(result);
    }

    private static boolean direct(Entry entry) {
        return entry.sourceCategory() == SourceCategory.RUNTIME && entry.quality() == Quality.DIRECT;
    }

    // A sampled instance-level wait or a snapshot taken after a slow span cannot establish that request's cause.
    private boolean matchingSpan(Entry lock, Links links) {
        if (lock.correlationId() == null) return false;
        return links.supports().stream().map(evidence::get).anyMatch(span ->
                span.signal() == TRACE_DB_SPAN_HIGH && direct(span) && lock.correlationId().equals(span.correlationId())
                        && !lock.windowStart().isAfter(span.windowEnd()) && !span.windowStart().isAfter(lock.windowEnd()));
    }

    private static boolean supports(Kind kind, Signal signal) {
        return switch (kind) {
            case AUTHENTICATION_REJECTED -> Set.of(TRACE_UNAUTHORIZED, LOG_HTTP_401, SOURCE_AUTH_REQUIRED).contains(signal);
            case ACCOUNT_DISABLED -> Set.of(DB_USER_DISABLED, TRACE_UNAUTHORIZED, TRACE_FORBIDDEN, TRACE_PROFILE_REJECTED,
                    LOG_HTTP_401, LOG_HTTP_403, SOURCE_DISABLED_USER).contains(signal);
            case RESERVATION_ALREADY_ACTIVE -> Set.of(TRACE_ALREADY_ACTIVE, LOG_HTTP_409, DB_RESERVATION_ACTIVE,
                    SOURCE_ALREADY_ACTIVE).contains(signal);
            case RESERVATION_NOT_ACTIVE -> Set.of(TRACE_NOT_ACTIVE, LOG_HTTP_409, DB_RESERVATION_INACTIVE,
                    SOURCE_NOT_ACTIVE).contains(signal);
            case REDIS_UNAVAILABLE -> Set.of(Signal.REDIS_UNAVAILABLE, TRACE_HTTP_503, TRACE_HEALTH_UNAVAILABLE,
                    LOG_HTTP_503, SOURCE_HEALTH_REDIS).contains(signal);
            case LOCK_CONTENTION -> Set.of(DB_LOCK_WAIT, TRACE_DB_SPAN_HIGH, LOCK_WAIT_REFERENCE).contains(signal);
        };
    }

    private static boolean opposes(Kind kind, Signal signal) {
        return switch (kind) {
            case AUTHENTICATION_REJECTED -> false;
            case ACCOUNT_DISABLED -> signal == DB_USER_ACTIVE;
            case RESERVATION_ALREADY_ACTIVE -> signal == DB_RESERVATION_INACTIVE || signal == TRACE_NOT_ACTIVE;
            case RESERVATION_NOT_ACTIVE -> signal == DB_RESERVATION_ACTIVE || signal == TRACE_ALREADY_ACTIVE;
            case REDIS_UNAVAILABLE -> signal == REDIS_REACHABLE;
            case LOCK_CONTENTION -> signal == DB_NO_LOCK_WAIT;
        };
    }

    private boolean confirmed(Kind kind, Set<Signal> observed, Links links) {
        return switch (kind) {
            case AUTHENTICATION_REJECTED -> observed.contains(TRACE_UNAUTHORIZED) && observed.contains(LOG_HTTP_401);
            case ACCOUNT_DISABLED -> observed.contains(DB_USER_DISABLED)
                    && citesMatchingSource(links, TRACE_PROFILE_REJECTED, SOURCE_DISABLED_USER);
            case RESERVATION_ALREADY_ACTIVE -> observed.contains(TRACE_ALREADY_ACTIVE) && observed.contains(DB_RESERVATION_ACTIVE);
            case RESERVATION_NOT_ACTIVE -> observed.contains(TRACE_NOT_ACTIVE) && observed.contains(DB_RESERVATION_INACTIVE);
            case REDIS_UNAVAILABLE -> observed.contains(Signal.REDIS_UNAVAILABLE)
                    && citesMatchingSource(links, TRACE_HEALTH_UNAVAILABLE, SOURCE_HEALTH_REDIS);
            case LOCK_CONTENTION -> links.supports().stream().map(evidence::get)
                    .anyMatch(entry -> entry.signal() == DB_LOCK_WAIT && direct(entry) && matchingSpan(entry, links));
        };
    }

    // The fixed-version source anchor and the specialized span must describe the very same request.
    private boolean citesMatchingSource(Links links, Signal traceSignal, Signal sourceSignal) {
        var cited = links.supports().stream().map(evidence::get).toList();
        var requests = new LinkedHashSet<String>();
        for (Entry entry : cited) {
            if (direct(entry) && entry.signal() == traceSignal && entry.correlationId() != null) requests.add(entry.correlationId());
        }
        return cited.stream().anyMatch(entry -> entry.sourceCategory() == SourceCategory.SOURCE
                && entry.signal() == sourceSignal && requests.contains(entry.correlationId()));
    }
}
