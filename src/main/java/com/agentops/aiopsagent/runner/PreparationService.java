package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskService;
import com.agentops.aiopsagent.task.TaskLeases;
import com.agentops.aiopsagent.execution.ExecutionPolicy;
import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

@Service
@Profile("api")
public class PreparationService {
    private final PreparationStore store;
    private final TaskLeases leases;
    private final InvestigationExecution execution;
    private final RunnerRecipe recipe;
    private final Path workRoot;
    private final Path artifactRoot;
    private final Path cache;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("runner-preparation").factory());
    private final Map<String, PreparationEngine> live = new ConcurrentHashMap<>();
    private final Set<TaskLeases.Lease> scheduled = ConcurrentHashMap.newKeySet();
    private final AtomicReference<TaskLeases.Lease> initialized = new AtomicReference<>();

    public PreparationService(PreparationStore store, InvestigationExecution execution, Environment env, TaskLeases leases) throws Exception {
        this.store = store;
        this.leases = leases;
        this.execution = execution;
        recipe = env.getProperty("agent.runner.enabled", Boolean.class, false)
                ? RunnerRecipe.load(Path.of(env.getRequiredProperty("agent.runner.recipe"))) : null;
        workRoot = Path.of(env.getRequiredProperty("agent.runner.work-root"));
        artifactRoot = Path.of(env.getRequiredProperty("agent.runner.artifact-root"));
        cache = Path.of(env.getRequiredProperty("agent.runner.maven-repository"));
    }
    public void validate(TaskService.Task task) {
        if (recipe != null) {
            recipe.repository(task);
            JobManifest.checkRuntime(task.snapshot().path("replay"),recipe);
            for (var registered : task.snapshot().path("cases"))
                com.agentops.aiopsagent.execution.ExecutionPolicy.validateCredentials(registered.path("definition"));
        }
    }
    public void submit(TaskService.Task task, TaskLeases.Lease lease) {
        if (recipe == null) return;
        if (!scheduled.add(lease)) return;
        store.withLease(lease, () -> {
            try {
                if (!lease.recovering()) {
                    var registered = JobManifest.from(task, recipe, recipe.repository(task));
                    store.register(registered);
                }
                var view = store.view(task.taskId(),lease.attemptId());
                var job = manifest(view);
                if (!job.taskId().equals(task.taskId()) || !job.attemptId().equals(lease.attemptId())
                        || !task.snapshotSha256().equals(job.snapshotSha256()))
                    throw new PreparationFailure("CHECKPOINT_MANIFEST_MISMATCH");
                schedule(lease, () -> {
                    if (lease.recovering()) recover(lease,engine(job),view);
                    else prepare(lease,job);
                });
                initialized.updateAndGet(old -> old==null || old.version()<lease.version() ? lease : old);
            } catch (RuntimeException e) {
                scheduled.remove(lease);
                throw e;
            }
        });
    }
    private static JobManifest manifest(PreparationStore.View view) {
        return JsonMapper.builder().build().treeToValue(view.manifest(),JobManifest.class);
    }
    private void schedule(TaskLeases.Lease lease, Runnable action) {
        worker.execute(() -> {
            try {
                store.withLease(lease, () -> {
                    try {
                        leases.checkWork(lease);
                        action.run();
                    } catch (ApiException failure) {
                        if (!"TASK_CANCELLED".equals(failure.code())) throw failure;
                        cancel(lease);
                    }
                });
            } catch (RuntimeException e) {
                if (e instanceof ApiException api && "LEASE_LOST".equals(api.code())) return;
                String reason;
                if (e instanceof ApiException api && "CHECKPOINT_UNKNOWN".equals(api.code())) reason = "CHECKPOINT_UNKNOWN";
                else if (e instanceof PreparationFailure failure) reason = failure.code();
                else reason = lease.recovering() ? "CHECKPOINT_UNAVAILABLE" : "DISPATCH_FAILED";
                leases.park(lease,reason);
            } finally { scheduled.remove(lease); }
        });
    }
    public void pollCommands(TaskLeases.Lease lease) {
        if (recipe == null || !lease.equals(initialized.get()) || !scheduled.add(lease)) return;
        try {
            if (leases.cancelled(lease)) {
                schedule(lease,() -> cancel(lease));
                return;
            }
            var command = store.claimCommand(lease);
            if (command == null) {
                scheduled.remove(lease);
            } else {
                schedule(lease,() -> runCommand(lease,command));
            }
        } catch (RuntimeException e) {
            scheduled.remove(lease);
            throw e;
        }
    }
    private void runCommand(TaskLeases.Lease lease, PreparationStore.Command command) {
        var view = store.view(lease.taskId(),lease.attemptId());
        var job = manifest(view);
        var engine = live.get(job.attemptId());
        if ("EXECUTE".equals(command.type())) {
            if (engine == null) throw new PreparationFailure("PREPARED_ENVIRONMENT_MISSING");
            execution.execute(engine,command.mode());
        } else {
            cleanup(job,engine == null ? engine(job) : engine,view.failureCode()!=null);
        }
    }
    private PreparationEngine engine(JobManifest job) {
        try { return new PreparationEngine(job,store,workRoot,artifactRoot,cache); }
        catch (Exception failure) { throw new PreparationFailure("ENVIRONMENT_UNAVAILABLE"); }
    }
    void recover(TaskLeases.Lease lease, PreparationEngine engine, PreparationStore.View view) {
        var job = engine.manifest();
        store.setupWrites(job).checkInterrupted();
        for (String id : store.unfinishedChildren(job))
            store.setupWrites(manifest(store.view(job.taskId(),id))).checkInterrupted();
        switch (view.state()) {
            case "RUNNING" -> {
                String phase = store.checkpoints(job).runtime().phase();
                if (!Set.of("READY","FIXTURE_READY").contains(phase)) throw CheckpointSecrets.unknown();
                engine.restore();
                leases.checkWork(lease);
                store.state(job,"READY","PREPARED",null);
                store.event(job,"PREPARATION","READY",Map.of("restoredFrom",phase));
                live.put(job.attemptId(),engine);
                try { engine.archive(); }
                catch (ApiException control) { throw control; }
                catch (Exception failure) { throw new PreparationFailure("ARCHIVE_FAILED"); }
            }
            case "EXECUTING" -> {
                engine.restore();
                String mode = store.resumeExecution(job);
                live.put(job.attemptId(),engine);
                execution.resume(engine,mode);
                leases.verified(lease);
            }
            case "READY" -> {
                if ("NOT_RUN".equals(view.businessResult())) engine.restore();
                live.put(job.attemptId(),engine);
                leases.verified(lease);
            }
            case "CLEANING" -> cleanup(job,engine,view.failureCode()!=null);
            case "FAILED", "CLEANUP_FAILED", "ARCHIVE_FAILED" -> live.put(job.attemptId(),engine);
            default -> throw new ApiException(409,"CHECKPOINT_UNKNOWN","Preparation stopped before a recoverable checkpoint");
        }
    }
    void cancel(TaskLeases.Lease lease) {
        var primary = manifest(store.view(lease.taskId(),lease.attemptId()));
        var environments = new ArrayList<PreparationEngine>();
        for (String id : store.unfinishedChildren(primary))
            environments.add(engine(manifest(store.view(primary.taskId(),id))));
        environments.add(engine(primary));
        // Keep every environment available if any outstanding submission cannot be verified.
        for (var engine : environments) {
            store.setupWrites(engine.manifest()).checkInterrupted();
            engine.verifyOutstandingWrites();
        }
        for (var engine : environments) {
            var job = engine.manifest();
            if (!store.beginCancellation(job) || archiveAndClean(store,job,engine,false)!=null)
                throw new PreparationFailure("CANCELLATION_CLEANUP_INCOMPLETE");
            live.remove(job.attemptId());
        }
    }
    private void prepare(TaskLeases.Lease lease, JobManifest job) {
        if (!store.begin(job.attemptId())) return;
        PreparationEngine engine = null;
        try {
            engine = new PreparationEngine(job, store, workRoot, artifactRoot, cache);
            live.put(job.attemptId(), engine);
            engine.prepare();
            leases.checkWork(lease);
            store.state(job, "READY", "PREPARED", null);
            store.event(job, "PREPARATION", "READY", Map.of("businessResult", "NOT_RUN"));
            engine.archive();
        } catch (Exception failure) {
            propagateControl(failure);
            String code = failure instanceof PreparationFailure p ? p.code() : "PREPARATION_INTERNAL_ERROR";
            store.result(job, "preparationFailure", Map.of("code", code, "stage", engine == null ? "SETUP" : engine.stage()));
            store.state(job, "FAILED", "PREPARATION_FAILED", code);
            store.event(job, engine == null ? "SETUP" : engine.stage(), "FAILED", Map.of("code", code));
            if (engine != null) {
                engine.diagnostics();
                if (store.beginCleanup(job.attemptId())) cleanup(job, engine, true);
            } else store.release(job); // No resource creation occurs before engine construction completes.
        }
    }
    public PreparationStore.View get(String taskId, ApiAccess access) { return store.authorized(taskId, access, "task:read"); }
    public PreparationStore.View attempt(String taskId, String attemptId, ApiAccess access) {
        return store.authorizedAttempt(taskId, attemptId, access);
    }
    public JsonNode evidence(String taskId, String evidenceId, ApiAccess access) {
        return store.evidence(taskId, evidenceId, access);
    }
    public PreparationStore.View execute(String taskId, ApiAccess access, String route) {
        var view = store.authorized(taskId,access,"task:execute");
        String mode = switch (route) {
            case "fixed-rules" -> "FIXED_RULES";
            case "agent" -> "AGENT";
            case "one-shot" -> "ONE_SHOT";
            default -> throw ApiException.invalid("Execution mode must be fixed-rules, agent or one-shot");
        };
        if (!view.businessResult().equals("NOT_RUN")) return existingExecution(view, mode);
        var snapshot = view.manifest().path("snapshot");
        for (var registered : snapshot.path("cases"))
            ExecutionPolicy.validate(registered.get("definition"),snapshot.path("projectVersion").path("openapi"));
        store.request(view,"EXECUTE",mode);
        return store.view(taskId,view.attemptId());
    }
    private PreparationStore.View existingExecution(PreparationStore.View view, String mode) {
        // Earlier attempts only supported fixed rules and may have no stored mode.
        if (!mode.equals(view.result().path("execution").path("mode").asString("FIXED_RULES")))
            throw new ApiException(409,"EXECUTION_MODE_CONFLICT","This attempt already selected a different execution mode");
        return view;
    }
    public PreparationStore.View requestCleanup(String taskId, ApiAccess access) {
        var view = store.authorized(taskId, access, "task:cleanup");
        if ((view.state().equals("CLOSED") || view.state().equals("FAILED") || view.state().equals("CANCELLED"))
                && view.result().path("cleanup").asString("").equals("VERIFIED")) return view;
        store.request(view,"CLEANUP",null);
        return store.view(taskId, view.attemptId());
    }
    private void cleanup(JobManifest job, PreparationEngine engine, boolean failed) {
        try {
            for (String id : store.unfinishedChildren(job)) {
                var childView = store.view(job.taskId(), id);
                var child = JsonMapper.builder().build().treeToValue(childView.manifest(), JobManifest.class);
                boolean cleaning = "CLEANING".equals(childView.state()) || store.beginCleanup(id);
                if (!cleaning || archiveAndClean(store, child,
                        new PreparationEngine(child, store, workRoot, artifactRoot, cache), childView.failureCode() != null) != null)
                    throw new PreparationFailure("CHILD_CLEANUP_INCOMPLETE");
            }
        } catch (Exception e) {
            propagateControl(e);
            store.state(job, "CLEANUP_FAILED", "CLEANUP_FAILED", "CHILD_CLEANUP_INCOMPLETE");
            return;
        }
        if (archiveAndClean(store, job, engine, failed) == null) live.remove(job.attemptId());
    }

    static String archiveAndClean(PreparationStore store, JobManifest job, PreparationEngine engine, boolean failed) {
        try {
            engine.archive(); // Never remove the environment before its preparation evidence is archived.
        } catch (Exception e) {
            propagateControl(e);
            store.result(job,"archiveFailure","ARCHIVE_VERIFICATION_FAILED");
            store.state(job, "ARCHIVE_FAILED", "CLEANUP_FAILED", "ARCHIVE_FAILED");
            return "ARCHIVE_FAILED";
        }
        try {
            engine.cleanup();
            store.result(job, "cleanup", "VERIFIED");
            store.completeCleanup(job, failed, snapshot -> {
                try { engine.archive(snapshot); }
                catch (Exception failure) {
                    propagateControl(failure);
                    throw new PreparationFailure("ARCHIVE_FAILED");
                }
            });
            return null;
        } catch (Exception e) {
            propagateControl(e);
            store.result(job, "cleanupFailure", e instanceof PreparationFailure p ? p.code() : "CLEANUP_FAILED");
            store.state(job, "CLEANUP_FAILED", "CLEANUP_FAILED", e instanceof PreparationFailure p ? p.code() : "CLEANUP_FAILED");
            return e instanceof PreparationFailure p ? p.code() : "CLEANUP_FAILED";
        }
    }
    private static void propagateControl(Exception failure) {
        if (failure instanceof ApiException api && Set.of("TASK_CANCELLED","LEASE_LOST","CHECKPOINT_UNKNOWN").contains(api.code()))
            throw api;
    }
    @PreDestroy void stop() { worker.shutdownNow(); }
}
