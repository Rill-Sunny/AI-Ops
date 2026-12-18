package com.agentops.aiopsagent.investigation;

import com.agentops.aiopsagent.api.JsonSupport;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Executes structured plans against evidence produced by this task's registered deterministic cases. */
public final class InvestigationLoop {
    public enum Mode { AGENT, ONE_SHOT }

    public record Limits(int maxSteps, int maxModelCalls, Duration timeout, long maxCostMicros,
                         long reservationPerCallMicros) {
        public Limits {
            if (maxSteps < 0 || maxModelCalls < 0 || timeout.isNegative()
                    || maxCostMicros < 0 || reservationPerCallMicros <= 0) {
                throw new IllegalArgumentException("Invalid investigation limits");
            }
            timeout.toNanos();
        }
    }

    public record Usage(int promptTokens, int completionTokens) {
        public Usage {
            if (promptTokens < 0 || completionTokens < 0) throw new IllegalArgumentException("Negative token count");
        }
    }

    public record Reply(JsonNode plan, Long actualCostMicros, Usage usage, boolean truncated) {
        public Reply(JsonNode plan, Long actualCostMicros, Usage usage) { this(plan, actualCostMicros, usage, false); }
        public Reply(JsonNode plan, Long actualCostMicros) { this(plan, actualCostMicros, null); }
        public Reply {
            if (actualCostMicros != null && actualCostMicros < 0) throw new IllegalArgumentException("Negative cost");
        }
    }

    @FunctionalInterface
    public interface Planner {
        Reply plan(JsonNode context, Duration remaining) throws Exception;
        default boolean available() { return true; }
        default boolean fitsContext(JsonNode context) { return ContextWindow.bytes(context) <= 8192; }
        default long additionalCostMicros() { return 0; }
        default boolean reserve() { return true; }
        default void releaseUnusedReservation() {}
    }

    /** An adapter may raise this only before dispatching a request to the provider. */
    public static final class RequestNotSent extends RuntimeException {}

    public record Action(String tool, Integer caseIndex, @JsonInclude(JsonInclude.Include.NON_NULL) String resultId,
                         @JsonInclude(JsonInclude.Include.NON_NULL) InvestigationEvidence.SearchTopic topic) {
        public Action(String tool, Integer caseIndex) { this(tool, caseIndex, null, null); }
        public Action(String tool, Integer caseIndex, String resultId) { this(tool, caseIndex, resultId, null); }
    }
    public record Audit(int step, int call, String tool, Integer caseIndex, String status, JsonNode observation,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String resultId,
                        @JsonInclude(JsonInclude.Include.NON_NULL) InvestigationEvidence.SearchTopic topic) {
        public Audit(int step, int call, String tool, Integer caseIndex, String status, JsonNode observation) {
            this(step, call, tool, caseIndex, status, observation, null, null);
        }
        public Audit(int step, int call, String tool, Integer caseIndex, String status, JsonNode observation, String resultId) {
            this(step, call, tool, caseIndex, status, observation, resultId, null);
        }
    }
    public record ContextAudit(int beforeBytes, int afterBytes, boolean trimmed, List<Integer> removedSteps,
                               List<Integer> partialSteps, List<String> retainedEvidenceIds, int omittedEvidenceCount) {}
    public record Round(int call, String status, List<Action> actions, long accountedMicros, boolean costKnown,
                        Usage usage, List<InvestigationEvidence.Hypothesis> hypotheses, ContextAudit context) {}
    public record Result(Mode mode, String stopReason, int modelCalls, int steps, long costMicros,
                         long unconfirmedCostMicros, long elapsedMillis, List<Audit> history, List<Round> rounds,
                         List<InvestigationEvidence.Entry> evidence, List<InvestigationEvidence.Hypothesis> hypotheses,
                         ContextAudit undispatchedContext) {}

    private final LongSupplier nanoTime;
    public InvestigationLoop() { this(System::nanoTime); }
    InvestigationLoop(LongSupplier nanoTime) { this.nanoTime = nanoTime; }

    public Result run(Mode mode, JsonNode executionReport, Limits limits, Planner planner) {
        return runWithEvidence(mode, executionReport.path("cases").size(), () -> executionReport, limits, planner, audit -> {});
    }

    public Result runWithEvidence(Mode mode, int caseCount, Supplier<JsonNode> executionReport, Limits limits,
                                  Planner planner, Consumer<Audit> onAudit) {
        return runWithEvidence(mode, caseCount, executionReport, limits, planner, onAudit, null, null);
    }

    public Result runWithEvidence(Mode mode, int caseCount, Supplier<JsonNode> executionReport, Limits limits,
                                  Planner planner, Consumer<Audit> onAudit,
                                  InvestigationEvidence.Scope scope, InvestigationEvidence.Reader reader) {
        if (caseCount < 0) throw new IllegalArgumentException("Negative case count");
        if ((scope == null) != (reader == null)) throw new IllegalArgumentException("Evidence source requires its scope");
        var evidence = reader == null ? null : new InvestigationEvidence(scope, reader, caseCount);
        var session = new Session(Objects.requireNonNull(mode), caseCount, new EvidenceTools(caseCount, executionReport, evidence),
                limits, planner, onAudit);
        String stop;
        do { stop = session.advance(); } while (stop == null);
        return session.result(stop);
    }

    private final class Session {
        private final Mode mode;
        private final int caseCount;
        private final EvidenceTools tools;
        private final Limits limits;
        private final Planner planner;
        private final Consumer<Audit> onAudit;
        private final long start = nanoTime.getAsLong();
        private final List<Audit> history = new ArrayList<>();
        private final List<Round> rounds = new ArrayList<>();
        private long cost;
        private long unconfirmed;
        private ContextAudit pendingContext;

        Session(Mode mode, int caseCount, EvidenceTools tools, Limits limits, Planner planner, Consumer<Audit> onAudit) {
            this.mode = mode;
            this.caseCount = caseCount;
            this.tools = tools;
            this.limits = limits;
            this.planner = planner;
            this.onAudit = onAudit;
        }

        private long remainingNanos() { return limits.timeout().toNanos() - (nanoTime.getAsLong() - start); }

        private String advance() {
            if (remainingNanos() <= 0) return "TIME_LIMIT";
            if (history.size() >= limits.maxSteps()) return "STEP_LIMIT";
            if (rounds.size() >= limits.maxModelCalls()) return "MODEL_CALL_LIMIT";
            if (!planner.available()) return "MODEL_UNAVAILABLE";
            long reserve = limits.reservationPerCallMicros();
            long additional = planner.additionalCostMicros();
            long remainingBudget = limits.maxCostMicros() - cost;
            if (additional < 0 || additional > remainingBudget || reserve > remainingBudget - additional) return "COST_LIMIT";
            int maxActions = mode == Mode.AGENT ? 1 : limits.maxSteps() - history.size();
            long remainingMs = Math.max(0, remainingNanos() / 1_000_000L);
            var window = ContextWindow.prepare(Map.of("mode", mode.name(), "caseCount", caseCount, "maxActions", maxActions,
                    "tools", tools.names(), "remainingSteps", limits.maxSteps() - history.size(), "remainingModelCalls",
                    mode == Mode.ONE_SHOT ? 1 : limits.maxModelCalls() - rounds.size(), "remainingTimeMs",
                    Math.min(Integer.MAX_VALUE, remainingMs), "remainingBudgetMicros",
                    Math.min(Integer.MAX_VALUE, remainingBudget - additional)), history, tools.hypotheses(), planner::fitsContext);
            pendingContext = window.audit();
            JsonNode context = window.input();
            if (context == null) return "CONTEXT_LIMIT";
            if (remainingNanos() <= 0) return "TIME_LIMIT";
            if (!planner.reserve()) return "COST_LIMIT";
            long remaining = remainingNanos();
            if (remaining <= 0) {
                planner.releaseUnusedReservation();
                return "TIME_LIMIT";
            }
            Reply reply;
            try {
                reply = Objects.requireNonNull(planner.plan(context, Duration.ofNanos(remaining)));
            } catch (RequestNotSent e) {
                planner.releaseUnusedReservation();
                return remainingNanos() <= 0 ? "TIME_LIMIT" : "REQUEST_NOT_SENT";
            } catch (com.agentops.aiopsagent.api.ApiException control) { throw control; }
            catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                String reason = remainingNanos() <= 0 ? "TIME_LIMIT" : "MODEL_ERROR";
                recordRound(reason, List.of(), null, null);
                return reason;
            }
            Long actual = reply.actualCostMicros();
            String stop = null;
            List<Action> actions = List.of();
            if (reply.truncated()) stop = "OUTPUT_TRUNCATED";
            else if (actual != null && actual > reserve) stop = "COST_ESTIMATE_EXCEEDED";
            else if (remainingNanos() <= 0) stop = "TIME_LIMIT";
            else {
                try {
                    JsonNode plan = reply.plan();
                    if (plan == null || !plan.isObject() || !plan.path("actions").isArray()
                            || plan.size() != (plan.has("hypotheses") ? 2 : 1)) {
                        throw new IllegalArgumentException("Expected an actions array");
                    }
                    JsonNode requested = plan.get("actions");
                    if (requested.size() > maxActions) stop = mode == Mode.AGENT ? "INVALID_PLAN" : "STEP_LIMIT";
                    else {
                        var validated = new ArrayList<Action>();
                        for (JsonNode action : requested) {
                            Action checked = tools.validate(action);
                            if (checked.resultId() != null && !visibleResult(context, checked.resultId()))
                                throw new IllegalArgumentException("Web result was not in the model context");
                            validated.add(checked);
                        }
                        if (plan.has("hypotheses")) {
                            var proposals = plan.get("hypotheses");
                            for (JsonNode hypothesis : proposals) for (String side : List.of("supports", "opposes"))
                                for (JsonNode id : hypothesis.path(side)) {
                                    if (!pendingContext.retainedEvidenceIds().contains(id.asString("")))
                                        throw new IllegalArgumentException("Evidence was not in the model context");
                                }
                            tools.propose(proposals);
                        }
                        actions = List.copyOf(validated);
                    }
                } catch (IllegalArgumentException e) { stop = "INVALID_PLAN"; }
            }
            recordRound(stop == null ? "PLANNED" : stop, actions, actual, reply.usage());
            if (stop != null) return stop;
            for (Action action : actions) {
                stop = execute(action);
                if (stop != null) return stop;
            }
            if (mode == Mode.ONE_SHOT) return "ONE_SHOT_COMPLETE";
            return actions.isEmpty() ? "COMPLETED" : null;
        }

        private boolean visibleResult(JsonNode context, String resultId) {
            for (JsonNode row : context.path("history")) for (JsonNode entry : row.path("observation").path("evidence")) {
                if (resultId.equals(entry.path("resultId").asString(""))) return true;
            }
            return false;
        }

        private String execute(Action action) {
            if (remainingNanos() <= 0) return "TIME_LIMIT";
            JsonNode observation = JsonSupport.tree(Map.of());
            String status = "OK";
            String stop = null;
            try {
                tools.load();
                long remaining = remainingNanos();
                if (remaining <= 0) {
                    status = "TIMEOUT";
                    stop = "TIME_LIMIT";
                } else {
                    observation = tools.read(action, Duration.ofNanos(remaining));
                }
            } catch (com.agentops.aiopsagent.api.ApiException control) { throw control; }
            catch (RuntimeException e) {
                status = "ERROR";
                stop = "TOOL_ERROR";
            }
            var audit = new Audit(history.size() + 1, rounds.size(), action.tool(), action.caseIndex(), status, observation,
                    action.resultId(), action.topic());
            history.add(audit);
            onAudit.accept(audit);
            return remainingNanos() <= 0 ? "TIME_LIMIT" : stop;
        }

        private void recordRound(String status, List<Action> actions, Long actual, Usage usage) {
            long amount = actual == null ? limits.reservationPerCallMicros() : actual;
            // An adapter reporting a broken upper bound must still expose the charge and stop.
            cost = amount > Long.MAX_VALUE - cost ? Long.MAX_VALUE : cost + amount;
            if (actual == null) unconfirmed += amount;
            rounds.add(new Round(rounds.size() + 1, status, actions, amount, actual != null, usage, tools.hypotheses(), pendingContext));
            pendingContext = null;
        }

        private Result result(String stopReason) {
            return new Result(mode, stopReason, rounds.size(), history.size(), cost, unconfirmed,
                    Duration.ofNanos(nanoTime.getAsLong() - start).toMillis(), List.copyOf(history), List.copyOf(rounds),
                    tools.entries(), tools.hypotheses(), pendingContext);
        }
    }
}
