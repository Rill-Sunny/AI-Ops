package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.investigation.InvestigationLoop;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Coordinates durable attempts with the isolated runner. Children execute frozen business steps only. */
final class ReproductionExecution {
    private final PreparationStore store;
    private final int maxAttempts;
    private final Duration timeout;
    private final Duration taskTimeout;

    ReproductionExecution(PreparationStore store, Environment env) {
        this.store = store;
        maxAttempts = env.getProperty("AIOPS_REPRODUCTION_MAX_ATTEMPTS", Integer.class, 2);
        timeout = Duration.ofMillis(env.getProperty("AIOPS_REPRODUCTION_TIMEOUT_MS", Long.class, 300_000L));
        taskTimeout = Duration.ofMillis(env.getProperty("AIOPS_TASK_TIMEOUT_MS", Long.class, 660_000L));
        if (maxAttempts < 0 || maxAttempts > 2 || invalid(timeout) || invalid(taskTimeout))
            throw new IllegalArgumentException("Invalid reproduction limits");
    }

    private static boolean invalid(Duration limit) { return limit.isNegative() || limit.compareTo(Duration.ofDays(1)) > 0; }

    /** Continue only children that were already registered. Their original attempt IDs and deadlines remain authoritative. */
    void recover(PreparationEngine primary) {
        var parent=primary.manifest();
        for(String id:store.unfinishedChildren(parent)) {
            var view=store.view(parent.taskId(),id);
            var job=tools.jackson.databind.json.JsonMapper.builder().build().treeToValue(view.manifest(),JobManifest.class);
            var child=primary.existingChild(job);
            store.setupWrites(job).checkInterrupted();
            if("PENDING".equals(view.state())) {
                long remaining=remainingMillis(parent,id);
                if(!store.begin(id)) throw CheckpointSecrets.unknown();
                if(remaining<=0) store.state(job,"FAILED","PREPARATION_FAILED","REPRODUCTION_DEADLINE");
                else {
                    try {
                        child=primary.childEngine(job,Instant.now().plusMillis(remaining));
                        child.prepareFrom(primary);
                    } catch(com.agentops.aiopsagent.api.ApiException control) { throw control; }
                    catch(Exception failure) { throw CheckpointSecrets.unknown(); }
                    store.state(job,"READY","PREPARED",null);
                }
                view=store.view(parent.taskId(),id);
            }
            if(!"CLEANING".equals(view.state())) {
                if("RUNNING".equals(view.state())) {
                    child.restore();
                    store.state(job,"READY","PREPARED",null);
                }
                if("EXECUTING".equals(view.state()) || "NOT_RUN".equals(view.businessResult()) && view.failureCode()==null) {
                    child.restore();
                    child.verifyOutstandingWrites();
                    if(!"EXECUTING".equals(view.state()) && !store.beginExecution(id,"REPRODUCTION")) throw CheckpointSecrets.unknown();
                    long remaining=remainingMillis(parent,id);
                    PreparationEngine.CaseRun business;
                    if(remaining<=0) {
                        business=new PreparationEngine.CaseRun("ERROR",List.of(),"REPRODUCTION_DEADLINE");
                    } else {
                        try { child=primary.childEngine(job,Instant.now().plusMillis(remaining)); }
                        catch(Exception unavailable) { throw CheckpointSecrets.unknown(); }
                        child.restore();
                        business=child.executeCases();
                    }
                    var report=new java.util.LinkedHashMap<String,Object>();
                    report.put("mode","REPRODUCTION"); report.put("firstAttemptId",parent.attemptId());
                    report.put("cases",business.cases()); report.put("resumed",true);
                    if(business.reason()!=null) report.put("reason",business.reason());
                    store.finishExecution(job,business.outcome(),report);
                }
                if(!store.beginCleanup(id)) throw CheckpointSecrets.unknown();
            }
            if(PreparationService.archiveAndClean(store,job,child,view.failureCode()!=null)!=null) throw CheckpointSecrets.unknown();
        }
    }
    private long remainingMillis(JobManifest parent,String child) {
        return Math.min(timeout.toMillis()-store.elapsedPreparationMillis(child),
                taskTimeout.toMillis()-store.elapsedPreparationMillis(parent.attemptId()));
    }

    void append(PreparationEngine primary, PreparationEngine.CaseRun first, Map<String,Object> report,
                long startedNanos, BooleanSupplier budgetAvailable) {
        var job = primary.manifest();
        var investigation = report.get("investigation") instanceof InvestigationLoop.Result result ? result : null;
        var confirmed = InvestigationOutcomes.confirmedCases(first, investigation);
        report.put("reproductionLimits", Map.of("maxAttempts", maxAttempts, "timeoutMs", timeout.toMillis(),
                "taskTimeoutMs", taskTimeout.toMillis()));
        // Freeze the complete first observation before the first independent environment is admitted.
        store.result(job, "firstExecution", Map.of("attemptId", job.attemptId(), "business", first, "report", report));
        var taskRemaining = taskTimeout.minusMillis(store.elapsedPreparationMillis(job.attemptId()));
        var remaining = timeout.minusNanos(System.nanoTime() - startedNanos);
        if (taskRemaining.compareTo(remaining) < 0) remaining = taskRemaining;
        var replay = new FailureReproduction().run(job.attemptId(), first, confirmed, maxAttempts,
                remaining.isNegative() ? Duration.ZERO : remaining, budgetAvailable,
                (childId, ordinal, left) -> runChild(primary, childId, ordinal, left));
        report.put("reproduction", replay);
        report.put("caseAssessments", InvestigationOutcomes.summarize(job, investigation, replay));
    }

    private FailureReproduction.ChildResult runChild(PreparationEngine primary, String id, int ordinal, Duration remaining) {
        var deadline = Instant.now().plus(remaining);
        var parent = primary.manifest();
        var job = parent.forAttempt(id);
        store.registerChild(parent, job, ordinal);
        PreparationEngine child = null;
        PreparationEngine.CaseRun business = null;
        String issue = null;
        try {
            if (!store.begin(id)) throw new PreparationFailure("REPRODUCTION_ALREADY_STARTED");
            child = primary.childEngine(job, deadline);
            child.prepareFrom(primary);
            child.validateCases();
            store.state(job, "READY", "PREPARED", null);
            if (!store.beginExecution(id, "REPRODUCTION")) throw new PreparationFailure("REPRODUCTION_ALREADY_STARTED");
            business = child.executeCases();
            if ("REPRODUCTION_DEADLINE".equals(business.reason())) issue = "TIME_LIMIT";
            var report = new java.util.LinkedHashMap<String,Object>();
            report.put("mode", "REPRODUCTION");
            report.put("firstAttemptId", parent.attemptId());
            report.put("ordinal", ordinal);
            report.put("cases", business.cases());
            if (business.reason() != null) report.put("reason", business.reason());
            store.finishExecution(job, business.outcome(), report);
        } catch (Exception failure) {
            if(failure instanceof com.agentops.aiopsagent.api.ApiException control) throw control;
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            String code = failure instanceof PreparationFailure known ? known.code() : "REPRODUCTION_EXECUTION_ERROR";
            issue = code.equals("REPRODUCTION_DEADLINE") ? "TIME_LIMIT" : code;
            store.result(job, "reproductionFailure", Map.of("code", code, "stage", child == null ? "SETUP" : child.stage()));
            store.state(job, "FAILED", "PREPARATION_FAILED", code);
        }
        if (child != null) {
            String cleanupIssue = store.beginCleanup(id) ? PreparationService.archiveAndClean(store, job, child, issue != null)
                    : "CHILD_CLEANUP_INCOMPLETE";
            if (cleanupIssue != null) issue = cleanupIssue;
        }
        if (business == null) business = new PreparationEngine.CaseRun("ERROR", List.of(), issue);
        var outcome = new FailureReproduction.ChildResult(business, issue);
        store.event(parent, "REPRODUCTION", issue == null ? "OBSERVED" : "INCOMPLETE",
                Map.of("ordinal", ordinal, "attemptId", id, "outcome", business.outcome()));
        return outcome;
    }
}
