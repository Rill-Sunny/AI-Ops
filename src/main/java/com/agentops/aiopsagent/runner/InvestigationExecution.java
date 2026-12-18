package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.investigation.InvestigationEvidence;
import com.agentops.aiopsagent.investigation.InvestigationLoop;
import com.agentops.aiopsagent.model.deepseek.DeepSeekInvestigationPlanner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Service
@Profile("api")
class InvestigationExecution {
    private final PreparationStore store;
    private final DeepSeekInvestigationPlanner provider;
    private final ModelBudgetLedger ledger;
    private final InvestigationLoop.Limits limits;
    private final Environment env;
    private final ReproductionExecution reproductions;

    InvestigationExecution(PreparationStore store, DeepSeekInvestigationPlanner provider, ModelBudgetLedger ledger,
                           Environment env) {
        this.store = store;
        this.provider = provider;
        this.ledger = ledger;
        this.env = env;
        this.reproductions = new ReproductionExecution(store, env);
        limits = new InvestigationLoop.Limits(
                env.getProperty("AIOPS_INVESTIGATION_MAX_STEPS", Integer.class, 8),
                env.getProperty("AIOPS_INVESTIGATION_MAX_MODEL_CALLS", Integer.class, 2),
                Duration.ofMillis(env.getProperty("AIOPS_INVESTIGATION_TIMEOUT_MS", Long.class, 60_000L)),
                env.getProperty("AIOPS_INVESTIGATION_MAX_COST_MICROS", Long.class, 250_000L),
                provider.reservationPerCallMicros());
    }

    void execute(PreparationEngine engine, String mode) {
        long startedNanos = System.nanoTime();
        var job = engine.manifest();
        // Several observation tools may request the same evidence. The business steps run once.
        var cases = new Supplier<PreparationEngine.CaseRun>() {
            private PreparationEngine.CaseRun run;
            public PreparationEngine.CaseRun get() {
                if (run == null) run = engine.executeCases();
                return run;
            }
        };
        var report = new LinkedHashMap<String,Object>();
        report.put("mode", mode);
        report.put("revision", job.sourceSha());
        if (!mode.equals("FIXED_RULES")) {
            var planner = new BudgetedPlanner(job);
            var web = new TaskWebSearch(job, engine::archiveDirectory, env, planner);
            report.put("investigationLimits", Map.of("maxSteps", limits.maxSteps(), "maxModelCalls", limits.maxModelCalls(),
                    "timeoutMs", limits.timeout().toMillis(), "maxCostMicros", limits.maxCostMicros(),
                    "reservationPerCallMicros", limits.reservationPerCallMicros(), "accountLimitMicros", ledger.limitMicros(),
                    "replay", provider.replay()));
            try {
                engine.enableInvestigationEvidence();
                var investigation = new InvestigationLoop().runWithEvidence(InvestigationLoop.Mode.valueOf(mode),
                        job.snapshot().path("cases").size(), () -> JsonSupport.tree(cases.get()),
                        limits, planner,
                        audit -> store.event(job, "INVESTIGATION_TOOL", audit.status(), audit),
                        new InvestigationEvidence.Scope(job.taskId(), job.attemptId(), job.sourceSha(), job.ruleVersion()),
                        new InvestigationEvidence.Reader() {
                            public boolean webEnabled() { return web.enabled(); }
                            public List<InvestigationEvidence.Finding> search(int index, InvestigationEvidence.SearchTopic topic, Duration remaining) {
                                return web.read("search_web", index, null, topic, remaining);
                            }
                            public List<InvestigationEvidence.Finding> read(String tool, int index, Duration remaining) {
                                return switch (tool) {
                                    case "retrieve_knowledge" -> engine.retrieveKnowledge(index, remaining);
                                    case "search_web" -> web.read(tool, index, null, remaining);
                                    default -> readEvidence(engine, tool, index, remaining);
                                };
                            }
                            public List<InvestigationEvidence.Finding> read(String tool, int index, String id, Duration remaining) {
                                if (tool.equals("read_web_page")) return web.read(tool, index, id, remaining);
                                return InvestigationEvidence.Reader.super.read(tool, index, id, remaining);
                            }
                        });
                report.put("investigation", investigation);
                report.put("totalCostMicros", investigation.costMicros() + planner.additionalCostMicros());
                if (investigation.stopReason().equals("COST_LIMIT"))
                    report.put("costLimitScope", planner.accountDenied ? "ACCOUNT" : "TASK");
            } catch (com.agentops.aiopsagent.api.ApiException control) { throw control; }
            catch (RuntimeException failure) {
                // The separately persisted tool and charge rows remain available for reconciliation.
                report.put("investigation", Map.of("mode", mode, "stopReason", "INVESTIGATION_ERROR"));
            }
            report.put("webSearch", web.report());
        }
        var business = cases.get();
        report.put("cases", business.cases());
        if (business.reason() != null) report.put("reason", business.reason());
        if (mode.equals("AGENT")) {
            boolean budget = !report.containsKey("costLimitScope") && report.get("investigation") instanceof InvestigationLoop.Result result
                    && !result.stopReason().equals("COST_ESTIMATE_EXCEEDED")
                    && ((Number) report.getOrDefault("totalCostMicros", 0L)).longValue() < limits.maxCostMicros();
            try {
                reproductions.append(engine, business, report, startedNanos, () -> budget && !ledger.exhausted(provider.replay()));
            } catch (com.agentops.aiopsagent.api.ApiException control) { throw control; }
            catch (RuntimeException failure) {
                // Do not re-dispatch an environment after an uncertain database acknowledgement.
                report.put("reproduction", Map.of("stopReason", "REPRODUCTION_RECORD_ERROR", "first",
                        Map.of("ordinal", 0, "attemptId", job.attemptId(), "business", business)));
            }
        }
        try {
            store.finishExecution(job, business.outcome(), report);
        } catch (TransientDataAccessException | DataAccessResourceFailureException | TransactionException transientFailure) {
            // A lost commit acknowledgement must only retry the idempotent report transaction.
            store.finishExecution(job, business.outcome(), report);
        }
    }

    void resume(PreparationEngine engine,String mode) {
        var job=engine.manifest();
        // Paid calls and independent environments must not be redispatched on recovery.
        engine.verifyOutstandingWrites();
        reproductions.recover(engine);
        var business=engine.executeCases();
        var report=new LinkedHashMap<String,Object>();
        report.put("mode",mode); report.put("revision",job.sourceSha()); report.put("cases",business.cases());
        report.put("resumed",true);
        if(business.reason()!=null) report.put("reason",business.reason());
        if(!mode.equals("FIXED_RULES")) {
            var prior=store.view(job.taskId(),job.attemptId()).result().path("firstExecution").path("report");
            if(prior.isObject()) prior.properties().forEach(e->report.putIfAbsent(e.getKey(),e.getValue()));
            report.putIfAbsent("investigation",Map.of("stopReason","INTERRUPTED","mode",mode));
            if("AGENT".equals(mode)) report.put("reproduction",Map.of("stopReason","INTERRUPTED",
                    "firstAttemptId",job.attemptId(),"recordedAttempts",store.children(job)));
        }
        store.finishExecution(job,business.outcome(),report);
    }
    private List<InvestigationEvidence.Finding> readEvidence(PreparationEngine engine, String tool,
                                                              int caseIndex, Duration remaining) {
        if (!tool.equals("read_reference")) return engine.readEvidence(tool, caseIndex, remaining);
        // Versioned local reference. Opening the live manual is never part of a model tool call.
        var now = Instant.now();
        return List.of(new InvestigationEvidence.Finding(InvestigationEvidence.Signal.LOCK_WAIT_REFERENCE,
                InvestigationEvidence.Quality.CONTEXT,
                "https://dev.mysql.com/doc/refman/8.4/en/performance-schema-data-lock-waits-table.html", now, now));
    }

    private final class BudgetedPlanner implements InvestigationLoop.Planner, TaskWebSearch.Budget {
        private final JobManifest job;
        private final String attempt;
        private String account;
        private int call;
        private boolean accountDenied;
        private long modelMicros, searchMicros;
        private String searchAccount;
        private int searchCall;

        BudgetedPlanner(JobManifest job) { this.job = job; this.attempt = job.attemptId(); }
        public boolean available() { return provider.available(); }
        public boolean fitsContext(JsonNode context) { return provider.fitsContext(context); }
        public long additionalCostMicros() { return searchMicros; }
        public void reserveSearch(boolean replay, long micros) {
            store.checkWork(job);
            if (micros > limits.maxCostMicros() - modelMicros - searchMicros)
                throw new IllegalStateException("TASK_COST_LIMIT");
            searchAccount = ledger.account(replay);
            if (!ledger.reserveSearch(searchAccount, attempt, ++searchCall, micros))
                throw new IllegalStateException("ACCOUNT_LIMIT");
            searchMicros += micros;
        }
        public void settleSearch(long micros) { ledger.settleSearch(searchAccount, attempt, searchCall, micros); }
        public boolean reserve() {
            store.checkWork(job);
            account = ledger.account(provider.replay());
            accountDenied = !ledger.reserve(account, attempt, ++call, limits.reservationPerCallMicros());
            if (!accountDenied) modelMicros += limits.reservationPerCallMicros();
            return !accountDenied;
        }
        public void releaseUnusedReservation() {
            ledger.settle(account, attempt, call, limits.reservationPerCallMicros(), 0);
            modelMicros -= limits.reservationPerCallMicros();
        }
        public InvestigationLoop.Reply plan(JsonNode context, Duration remaining) throws java.io.IOException {
            store.checkWork(job);
            var reply = provider.plan(context, remaining);
            if (reply.actualCostMicros() != null) {
                ledger.settle(account, attempt, call, limits.reservationPerCallMicros(), reply.actualCostMicros());
                modelMicros -= limits.reservationPerCallMicros() - reply.actualCostMicros();
            }
            return reply;
        }
    }
}
