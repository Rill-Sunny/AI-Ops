package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.execution.CaseExecutor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Compares independent runs of the same pinned, ordered deterministic cases. */
final class FailureReproduction {
    private static final int MAX_REPLAYS = 2;
    private static final Set<String> ASSERTION_FAILURES = Set.of("HTTP_STATUS", "VALUE_MISMATCH", "RESPONSE_SHAPE", "TERMINAL_STATE");
    private static final Set<String> STABLE_VALUES = Set.of("assertionIndex", "$.status", "$.code", "$.role",
            "$.active", "$.mine", "$.remaining", "$.capacity");
    private final LongSupplier nanoTime;

    FailureReproduction() { this(System::nanoTime); }
    FailureReproduction(LongSupplier nanoTime) { this.nanoTime = nanoTime; }

    @FunctionalInterface
    interface ChildRunner {
        ChildResult run(String childAttemptId, int ordinal, Duration remaining) throws Exception;
    }
    record ChildResult(PreparationEngine.CaseRun business, String issue) {}
    record Comparison(int caseIndex, String caseId, String expectedFingerprint, String observedFingerprint, String outcome) {}
    record Attempt(int ordinal, String attemptId, PreparationEngine.CaseRun business, String issue, List<Comparison> comparisons) {}
    record Failure(int caseIndex, String caseId, String fingerprint, boolean retryable, String status, int replayCount) {}
    record Report(Attempt first, List<Attempt> attempts, List<Failure> failures, String stopReason) {}

    Report run(String firstAttemptId, PreparationEngine.CaseRun first, Set<Integer> evidenceSufficient, int maxReplays,
               Duration remaining, BooleanSupplier budgetAvailable, ChildRunner runner) {
        Objects.requireNonNull(firstAttemptId);
        Objects.requireNonNull(first);
        Objects.requireNonNull(evidenceSufficient);
        if (maxReplays < 0) throw new IllegalArgumentException("Negative replay count");
        var start = nanoTime.getAsLong();
        long allowance = remaining.isNegative() ? 0 : remaining.toNanos();
        var original = new Attempt(0, firstAttemptId, snapshot(first), null, List.of());
        var failures = new ArrayList<Failure>();
        for (int i = 0; i < original.business().cases().size(); i++) {
            CaseExecutor.Result row = original.business().cases().get(i);
            if ("PASS".equals(row.outcome())) continue;
            String key = fingerprint(row);
            String status = key == null ? "NOT_RETRYABLE" : evidenceSufficient.contains(i) ? "EVIDENCE_SUFFICIENT" : "INCOMPLETE";
            failures.add(new Failure(i, row.caseId(), key, key != null, status, 0));
        }
        var attempts = new ArrayList<Attempt>();
        String stop = settled(first, failures);
        while (stop == null) {
            if (Thread.currentThread().isInterrupted()) { stop = "INTERRUPTED"; break; }
            if (attempts.size() >= Math.min(MAX_REPLAYS, maxReplays)) { stop = "ATTEMPT_LIMIT"; break; }
            if (allowance <= nanoTime.getAsLong() - start) { stop = "TIME_LIMIT"; break; }
            try {
                if (!budgetAvailable.getAsBoolean()) { stop = "COST_LIMIT"; break; }
            } catch (RuntimeException unavailable) {
                stop = "BUDGET_UNAVAILABLE";
                break;
            }
            long left = allowance - (nanoTime.getAsLong() - start);
            if (left <= 0) { stop = "TIME_LIMIT"; break; }
            int ordinal = attempts.size() + 1;
            String id = UUID.randomUUID().toString();
            ChildResult child;
            try {
                child = runner.run(id, ordinal, Duration.ofNanos(left));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                child = new ChildResult(null, "INTERRUPTED");
            } catch (Exception failure) {
                if(failure instanceof com.agentops.aiopsagent.api.ApiException control) throw control;
                child = new ChildResult(null, "CHILD_EXECUTION_ERROR");
            }
            var business = child == null || child.business() == null ? null : snapshot(child.business());
            String issue = child == null ? "CHILD_NO_RESULT" : issueCode(child.issue());
            boolean samePrefix = business != null && matchesCaseSequence(original.business(), business);
            if (issue == null) {
                if (!samePrefix) issue = business == null ? "CHILD_NO_RESULT" : "CHILD_INPUT_MISMATCH";
                else if (business.cases().size() < original.business().cases().size() || business.reason() != null
                        || "ERROR".equals(business.outcome())) issue = "CHILD_INCOMPLETE";
            }
            var comparisons = new ArrayList<Comparison>();
            for (int i = 0; i < failures.size(); i++) {
                Failure target = failures.get(i);
                if (!target.retryable()) continue;
                boolean pending = target.status().equals("INCOMPLETE");
                CaseExecutor.Result row = samePrefix && target.caseIndex() < business.cases().size()
                        ? business.cases().get(target.caseIndex()) : null;
                Comparison comparison = compare(target, row);
                comparisons.add(comparison);
                // A sibling may still need another whole-suite attempt after this failure was already reproduced.
                String status = pending && comparison.outcome().equals("SAME_FAILURE") ? "REPRODUCED" : target.status();
                failures.set(i, new Failure(target.caseIndex(), target.caseId(), target.fingerprint(), true, status, target.replayCount() + 1));
                if (pending && comparison.outcome().equals("UNDETERMINED") && issue == null) issue = "CHILD_INCOMPLETE";
            }
            attempts.add(new Attempt(ordinal, id, business, issue, List.copyOf(comparisons)));
            if (Thread.currentThread().isInterrupted() || "INTERRUPTED".equals(issue)) stop = "INTERRUPTED";
            else if (allowance <= nanoTime.getAsLong() - start || "TIME_LIMIT".equals(issue)) stop = "TIME_LIMIT";
            else if (issue != null) stop = "CHILD_ERROR";
            else stop = settled(first, failures);
        }
        // Only comparable, completed observations justify saying that the original failure did not recur.
        if (stop.equals("ATTEMPT_LIMIT")) failures.replaceAll(f -> f.status().equals("INCOMPLETE") && f.replayCount() > 0
                ? new Failure(f.caseIndex(), f.caseId(), f.fingerprint(), true, "NOT_REPRODUCED", f.replayCount()) : f);
        return new Report(original, List.copyOf(attempts), List.copyOf(failures), stop);
    }

    private static String settled(PreparationEngine.CaseRun first, List<Failure> failures) {
        if (failures.isEmpty()) return "PASS".equals(first.outcome()) ? "NO_FAILURE" : "NOT_RETRYABLE";
        if (failures.stream().anyMatch(f -> f.status().equals("INCOMPLETE"))) return null;
        if (failures.stream().anyMatch(f -> f.status().equals("REPRODUCED"))) return "REPRODUCED";
        return failures.stream().anyMatch(Failure::retryable) ? "EVIDENCE_SUFFICIENT" : "NOT_RETRYABLE";
    }

    private static Comparison compare(Failure target, CaseExecutor.Result row) {
        String observed = row == null ? null : fingerprint(row);
        String outcome;
        if (row != null && "PASS".equals(row.outcome())) outcome = "PASSED";
        else if (observed == null) outcome = "UNDETERMINED";
        else outcome = target.fingerprint().equals(observed) ? "SAME_FAILURE" : "DIFFERENT_FAILURE";
        return new Comparison(target.caseIndex(), target.caseId(), target.fingerprint(), observed, outcome);
    }

    private static PreparationEngine.CaseRun snapshot(PreparationEngine.CaseRun run) {
        var cases = run.cases().stream().map(row -> new CaseExecutor.Result(row.caseId(),
                row.ruleRefs() == null ? null : row.ruleRefs().deepCopy(), row.outcome(),
                row.steps().stream().map(FailureReproduction::snapshot).toList())).toList();
        return new PreparationEngine.CaseRun(run.outcome(), cases, run.reason());
    }

    private static CaseExecutor.Step snapshot(CaseExecutor.Step step) {
        return new CaseExecutor.Step(step.id(), step.operation(), step.outcome(), step.reason(), step.httpStatus(), step.attempts(),
                step.participants().stream().map(FailureReproduction::snapshot).toList(), Map.copyOf(step.observations()));
    }

    private static boolean matchesCaseSequence(PreparationEngine.CaseRun expected, PreparationEngine.CaseRun actual) {
        if (actual.cases().size() > expected.cases().size()) return false;
        for (int index = 0; index < actual.cases().size(); index++) {
            var a = expected.cases().get(index);
            var b = actual.cases().get(index);
            if (!Objects.equals(a.caseId(), b.caseId()) || !Objects.equals(a.ruleRefs(), b.ruleRefs())) return false;
        }
        return true;
    }

    private static String issueCode(String code) {
        if (code == null) return null;
        return code.matches("[A-Z][A-Z0-9_]{0,63}") ? code : "CHILD_EXECUTION_ERROR";
    }

    static String fingerprint(CaseExecutor.Result row) {
        if (!"FAIL".equals(row.outcome()) || row.ruleRefs() == null || row.ruleRefs().isEmpty()) return null;
        for (var step : row.steps()) {
            if ("PASS".equals(step.outcome())) continue;
            var identity = stepIdentity(step);
            if (identity == null) return null;
            return JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(List.of(row.caseId(), row.ruleRefs(), identity))));
        }
        return null;
    }

    private static Map<String,Object> stepIdentity(CaseExecutor.Step step) {
        if (!"FAIL".equals(step.outcome())) return null;
        var identity = new LinkedHashMap<String,Object>();
        identity.put("stepId", step.id());
        identity.put("operation", step.operation());
        identity.put("reason", step.reason());
        identity.put("httpStatus", step.httpStatus());
        if ("GROUP".equals(step.reason())) {
            // Participants may complete in a different order against a fresh database.
            var signals = new TreeSet<String>();
            for (var member : step.participants()) {
                if ("PASS".equals(member.outcome())) continue;
                var memberIdentity = stepIdentity(member);
                if (memberIdentity == null) return null;
                signals.add(JsonSupport.canonical(JsonSupport.tree(memberIdentity)));
            }
            if (signals.isEmpty()) return null;
            identity.put("participantFailures", signals);
        } else if (!ASSERTION_FAILURES.contains(step.reason())) return null;
        var stable = new TreeMap<String,Object>();
        step.observations().forEach((key, value) -> {
            if (STABLE_VALUES.contains(key)) stable.put(key, value);
        });
        identity.put("observations", stable);
        return identity;
    }
}
