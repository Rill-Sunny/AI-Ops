package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskService;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

@Service
@Profile("api")
public class ArchiveRetention {
    record Policy(boolean important,String dueAt,String state) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TaskService tasks;
    private final Path artifacts, work;
    private final boolean runner;
    private final long interval;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("archive-retention").factory());
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(ArchiveRetention.class);
    ArchiveRetention(TaskService tasks,JdbcTemplate jdbc,TransactionTemplate tx,Environment env) {
        this.jdbc=jdbc; this.tx=tx; this.tasks=tasks;
        artifacts=Path.of(env.getRequiredProperty("agent.runner.artifact-root"));
        work=Path.of(env.getRequiredProperty("agent.runner.work-root"));
        runner=env.getProperty("agent.runner.enabled",Boolean.class,false);
        interval=Duration.parse(env.getProperty("agent.retention.interval","PT1H")).toMillis();
        if(interval<1000) throw new IllegalArgumentException("Retention interval must be at least one second");
    }
    Policy read(String id, ApiAccess access) {
        tasks.get(id,access,"task:read");
        return policy(id);
    }
    Policy protect(String id,boolean important,ApiAccess access) {
        tasks.get(id,access,"task:retention");
        return tx.execute(txStatus -> {
            var rows=jdbc.queryForList("SELECT retention_state FROM test_task WHERE id=? FOR UPDATE",String.class,id);
            if(rows.isEmpty() || !"LIVE".equals(rows.getFirst())) throw ApiException.missing("Task");
            jdbc.update("UPDATE test_task SET important=? WHERE id=?",important,id);
            return policy(id);
        });
    }
    private Policy policy(String id) {
        return jdbc.queryForObject("SELECT important,retention_due_at,retention_state FROM test_task WHERE id=?",(rs,n) -> {
            var due=rs.getTimestamp(2);
            return new Policy(rs.getBoolean(1),due==null ? null : due.toInstant().toString(),rs.getString(3));
        },id);
    }
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if(runner) timer.scheduleWithFixedDelay(this::sweep,0,interval,TimeUnit.MILLISECONDS);
    }
    private void sweep() {
        try {
            var ids=jdbc.queryForList("""
                    SELECT id FROM test_task WHERE retention_state='PURGING'
                      OR (retention_state='LIVE' AND important=FALSE AND retention_due_at<=CURRENT_TIMESTAMP(6))
                    ORDER BY retention_due_at,id
                    """,String.class);
            for(String id:ids) {
                try { expire(id); }
                catch(RuntimeException failure) { LOG.warn("Archive deletion will retry for task {} ({})",id,failure.getClass().getSimpleName()); }
            }
        } catch(RuntimeException failure) { LOG.warn("Retention scan will retry ({})",failure.getClass().getSimpleName()); }
    }
    void expire(String id) {
        // Hide the entire task before deleting its files. A restart retries PURGING from the same attempt IDs.
        jdbc.update("""
                UPDATE test_task t SET retention_state='PURGING' WHERE id=? AND retention_state='LIVE' AND important=FALSE
                AND retention_due_at<=CURRENT_TIMESTAMP(6) AND status IN ('STOPPED','PREPARATION_FAILED','CANCELLED','SUPERSEDED')
                AND NOT EXISTS(SELECT 1 FROM serial_slot s WHERE s.active_task_id=t.id)
                AND NOT EXISTS(SELECT 1 FROM task_attempt a JOIN environment_resource r ON r.attempt_id=a.id
                               WHERE a.task_id=t.id AND r.state<>'DELETED')
                """,id);
        tx.executeWithoutResult(ignored -> {
            var state=jdbc.queryForList("SELECT retention_state FROM test_task WHERE id=? FOR UPDATE",String.class,id);
            if(state.isEmpty() || !"PURGING".equals(state.getFirst())) return;
            for(String attempt:jdbc.queryForList("SELECT id FROM task_attempt WHERE task_id=?",String.class,id)) {
                try {
                    RunnerFiles.removeAttempt(artifacts,id,attempt);
                    RunnerFiles.removeAttempt(work,id,attempt);
                } catch(IOException failure) { throw new PreparationFailure("RETENTION_FILE_FAILED"); }
                for(String table:List.of("step_intent","attempt_step","setup_write_intent","attempt_checkpoint","runner_command",
                        "build_test_report","preparation_event","environment_resource","attempt_archive","task_preparation"))
                    jdbc.update("DELETE FROM "+table+" WHERE attempt_id=?",attempt);
            }
            var metricClients=jdbc.queryForList("SELECT client_id FROM metric_client_binding WHERE task_id=?",String.class,id);
            jdbc.update("DELETE FROM metric_client_binding WHERE task_id=?",id);
            for (String client : metricClients) {
                jdbc.update("DELETE FROM api_client WHERE id=? AND operations_json=JSON_ARRAY('metrics:read')",client);
            }
            jdbc.update("DELETE FROM task_performance_comparison WHERE task_id=?",id);
            jdbc.update("DELETE FROM task_event WHERE task_id=?",id);
            // Keep only the identity and charge relationships needed for idempotency, lineage and budget accounting.
            jdbc.update("UPDATE test_task SET snapshot_json=JSON_OBJECT(),branch_name=NULL,retention_state='EXPIRED' WHERE id=?",id);
        });
    }
    @PreDestroy public void stop() { timer.shutdownNow(); }
}
