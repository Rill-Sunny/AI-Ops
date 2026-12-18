package com.agentops.aiopsagent.task;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.runner.PreparationService;
import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Service
@Profile("api")
public class SerialTaskDispatcher {
    private static final Logger log = LoggerFactory.getLogger(SerialTaskDispatcher.class);
    private final TaskLeases leases;
    private final TaskService tasks;
    private final PreparationService preparation;
    private final boolean canClaim;
    private final boolean automatic;
    private final Duration interval;
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2,
            Thread.ofPlatform().daemon().name("task-scheduler-",0).factory());

    public SerialTaskDispatcher(TaskLeases leases, TaskService tasks, PreparationService preparation, Environment env) {
        this.leases = leases;
        this.tasks = tasks;
        this.preparation = preparation;
        boolean runnerEnabled = env.getProperty("agent.runner.enabled",Boolean.class,false);
        this.canClaim = runnerEnabled || env.getProperty("agent.scheduler.admission-only",Boolean.class,false);
        this.automatic = runnerEnabled && env.getProperty("agent.scheduler.enabled",Boolean.class,true);
        this.interval = Duration.parse(env.getProperty("agent.scheduler.poll-interval","PT1S"));
        if (interval.compareTo(Duration.ofMillis(50))<0 || interval.compareTo(Duration.ofMinutes(5))>0)
            throw new IllegalArgumentException("agent.scheduler.poll-interval must be between PT0.05S and PT5M");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startPolling() {
        long heartbeatMs = leases.ttl().toMillis()/3;
        timer.scheduleWithFixedDelay(() -> safely(this::heartbeat),heartbeatMs,heartbeatMs,TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(() -> safely(this::poll),0,interval.toMillis(),TimeUnit.MILLISECONDS);
    }

    public TaskService.Task start(String id, ApiAccess access) { return start(id,access,null); }
    public TaskService.Task start(String id, ApiAccess access, Long expectedVersion) {
        var task = tasks.get(id,access,"task:start");
        if ("QUEUED".equals(task.status())) preparation.validate(task);
        leases.request(id,expectedVersion);
        if (canClaim) dispatch(leases.claim());
        return tasks.get(id,access,"task:start");
    }

    private void poll() {
        if (automatic) dispatch(leases.claim());
        var current = leases.held();
        if (current!=null) preparation.pollCommands(current);
    }

    private void heartbeat() {
        var current = leases.held();
        if (current!=null) leases.renew(current);
    }

    private void dispatch(TaskLeases.Lease lease) {
        if (lease==null) return;
        try {
            leases.check(lease);
            var task = tasks.internal(lease.taskId());
            if (!lease.recovering()) preparation.validate(task);
            preparation.submit(task,lease);
        } catch (RuntimeException failure) {
            if (failure instanceof ApiException api && "LEASE_LOST".equals(api.code())) return;
            // Submission may already have written a manifest. Keep the attempt for reconciliation.
            leases.submissionFailed(lease);
            log.warn("Task {} requires recovery after preparation submission failed ({})",lease.taskId(),
                    failure.getClass().getSimpleName());
        }
    }

    private void safely(Runnable work) {
        try { work.run(); }
        catch (RuntimeException failure) {
            // A transient DB outage must not kill subsequent poll/heartbeat ticks.
            log.warn("Task scheduler tick failed ({})",failure.getClass().getSimpleName());
        }
    }
    @PreDestroy public void stop() { timer.shutdownNow(); }
}
