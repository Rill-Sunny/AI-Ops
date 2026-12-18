package com.agentops.aiopsagent.task;

import com.agentops.aiopsagent.api.ApiException;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Service
@Profile("api")
public class TaskLeases {
    /** An internal capability. Tokens never enter events, API responses or diagnostic messages. */
    public record Lease(String taskId, String attemptId, String owner, String token, long version, boolean recovering) {
        public Lease(String taskId,String attemptId,String owner,String token,long version) {
            this(taskId,attemptId,owner,token,version,false);
        }
        @Override public String toString() { return "Lease[taskId=" + taskId + ",version=" + version + "]"; }
    }
    private record Slot(String task, String owner, long version, boolean valid) {}
    private record Ticket(String status, Long sequence, long version, boolean cancelled) {}
    private record Primary(String attempt, String taskStatus, long taskVersion, boolean untouched) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TaskEvents events;
    private final String owner;
    private final Duration ttl;
    private final boolean recoverRunning;
    private final AtomicReference<Lease> local = new AtomicReference<>();

    public TaskLeases(JdbcTemplate jdbc, TransactionTemplate tx, TaskEvents events, Environment env) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.events = events;
        recoverRunning = env.getProperty("agent.runner.enabled",Boolean.class,false);
        owner = env.getProperty("agent.scheduler.worker-id", "worker-" + UUID.randomUUID());
        if (!owner.matches("[A-Za-z0-9_.:-]{1,96}")) throw new IllegalArgumentException("Invalid agent.scheduler.worker-id");
        ttl = Duration.parse(env.getProperty("agent.scheduler.lease-ttl", "PT30S"));
        if (ttl.compareTo(Duration.ofSeconds(1)) < 0 || ttl.compareTo(Duration.ofDays(1)) > 0)
            throw new IllegalArgumentException("agent.scheduler.lease-ttl must be between PT1S and P1D");
    }

    Duration ttl() { return ttl; }
    Lease held() { return local.get(); }
    public Lease local(String taskId) {
        var lease = held();
        return lease != null && lease.taskId().equals(taskId) ? lease : null;
    }

    /** Persist admission before claiming. A committed ticket survives a crash between the two transactions. */
    void request(String id, Long expectedVersion) {
        tx.executeWithoutResult(ignored -> {
            lockSlot();
            var task = jdbc.queryForObject("""
                    SELECT status,queue_seq,state_version,cancel_requested FROM test_task WHERE id=? FOR UPDATE
                    """, (r,n) -> new Ticket(r.getString(1),r.getObject(2,Long.class),r.getLong(3),r.getBoolean(4)), id);
            if (expectedVersion != null && expectedVersion != task.version())
                throw conflict("TASK_VERSION_CONFLICT", "Task state version has changed");
            if (task.cancelled() || "CANCELLED".equals(task.status()) || "RECOVERY_REQUIRED".equals(task.status()) || "SUPERSEDED".equals(task.status()))
                throw conflict("INVALID_TASK_STATE", "This task cannot be dispatched");
            if (task.sequence() != null) return;
            if (!"QUEUED".equals(task.status())) {
                if (id.equals(slot().task())) return; // An active task may predate durable tickets.
                throw conflict("INVALID_TASK_STATE", "Only queued tasks can request admission");
            }
            long sequence = events.append(id, null, "QUEUE", "START_REQUESTED", Map.of("stateVersion",task.version()+1));
            int changed = jdbc.update("""
                    UPDATE test_task SET queue_seq=?,state_version=state_version+1
                    WHERE id=? AND status='QUEUED' AND queue_seq IS NULL AND state_version=?
                    """, sequence,id,task.version());
            if (changed != 1) throw conflict("TASK_VERSION_CONFLICT","Task state version has changed");
        });
    }

    /** Returns a handle only to the transaction that acquired the slot. Never resubmits an active lease. */
    Lease claim() {
        return tx.execute(ignored -> {
            lockSlot();
            var slot = slot();
            if (slot.valid()) return null;
            if (slot.task() != null) return recoverExpired(slot);
            var head = jdbc.query("""
                    SELECT id,state_version FROM test_task WHERE status='QUEUED' AND queue_seq IS NOT NULL AND cancel_requested=FALSE
                    ORDER BY queue_seq LIMIT 1 FOR UPDATE
                    """, (r,n) -> Map.entry(r.getString(1),r.getLong(2)));
            if (head.isEmpty()) return null;
            var candidate = head.getFirst();
            String id = candidate.getKey();
            int changed = jdbc.update("""
                    UPDATE test_task SET status='PREPARING',state_version=state_version+1
                    WHERE id=? AND status='QUEUED' AND state_version=?
                    """,id,candidate.getValue());
            if (changed != 1) throw conflict("TASK_VERSION_CONFLICT","Queue head changed");
            String attempt = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO task_attempt(id,task_id) VALUES (?,?)",attempt,id);
            return acquire(slot,id,attempt,"CLAIMED");
        });
    }

    private Lease recoverExpired(Slot slot) {
        var primary = jdbc.queryForObject("""
                SELECT a.id, t.status, t.state_version,
                    (a.id IS NOT NULL AND a.status='PREPARING' AND (p.state IS NULL OR p.state='PENDING')
                    AND NOT EXISTS(SELECT 1 FROM attempt_step s WHERE s.attempt_id=a.id AND s.state<>'PENDING')
                    AND NOT EXISTS(SELECT 1 FROM environment_resource r WHERE r.attempt_id=a.id)
                    AND NOT EXISTS(SELECT 1 FROM preparation_event e WHERE e.attempt_id=a.id)
                    AND NOT EXISTS(SELECT 1 FROM task_attempt c WHERE c.parent_attempt_id=a.id)) AS untouched
                FROM test_task t LEFT JOIN task_attempt a ON a.task_id=t.id AND a.attempt_no=0
                LEFT JOIN task_preparation p ON p.attempt_id=a.id WHERE t.id=? FOR UPDATE
                """,(r,n) -> new Primary(r.getString(1),r.getString(2),r.getLong(3),r.getBoolean(4)),slot.task());
        if (slot.owner()==null && "RECOVERY_REQUIRED".equals(primary.taskStatus())) {
            if (recoverRunning && primary.attempt()!=null && canRevisit(slot.task()))
                return acquire(slot,slot.task(),primary.attempt(),"RECOVERING");
            return null;
        }
        if (slot.owner()!=null && "PREPARING".equals(primary.taskStatus()) && primary.untouched())
            return acquire(slot,slot.task(),primary.attempt(),"RECLAIMED");
        if (recoverRunning && slot.owner()!=null && primary.attempt()!=null)
            return acquire(slot,slot.task(),primary.attempt(),"RECOVERING");
        quarantine(slot,primary.attempt(),primary.taskVersion(),"EXPIRED_OR_LEGACY_LEASE");
        return null;
    }

    private boolean canRevisit(String task) {
        // A Day12 fenced attempt may now have a usable checkpoint. An unresolved Day13 attempt
        // requires a new explicit control request before another read-only reconciliation.
        return !jdbc.queryForList("""
                SELECT e.id FROM task_event e WHERE e.task_id=? AND e.stage='LEASE' AND e.state='RECOVERY_REQUIRED'
                AND e.id=(SELECT MAX(s.id) FROM task_event s WHERE s.task_id=e.task_id AND s.stage='LEASE' AND s.state='RECOVERY_REQUIRED')
                AND CAST(e.detail_json->>'$.leaseVersion' AS UNSIGNED)>0
                AND (e.detail_json->>'$.reason'='EXPIRED_OR_LEGACY_LEASE' OR EXISTS (
                    SELECT 1 FROM task_event c WHERE c.task_id=e.task_id AND c.stage='CONTROL'
                    AND c.state IN ('CANCEL_REQUESTED','RECOVERY_REQUESTED') AND c.id>e.id))
                """,Long.class,task).isEmpty();
    }

    private Lease acquire(Slot slot, String task, String attempt, String state) {
        var lease = new Lease(task,attempt,owner,UUID.randomUUID().toString(),slot.version()+1,"RECOVERING".equals(state));
        int changed = jdbc.update("""
                UPDATE serial_slot SET active_task_id=?,lease_owner=?,lease_token=?,lease_version=?,
                    lease_until=TIMESTAMPADD(MICROSECOND,?,CURRENT_TIMESTAMP(6)) WHERE id=1 AND lease_version=?
                """,task,owner,lease.token(),lease.version(),ttl.toNanos()/1000,slot.version());
        if (changed!=1) throw lost();
        events.append(task,attempt,"LEASE",state, Map.of("owner",owner,"leaseVersion",lease.version()));
        afterCommit(() -> local.updateAndGet(old -> old==null || old.version()<lease.version() ? lease : old));
        return lease;
    }

    private void quarantine(Slot slot, String attempt, long taskVersion, String reason) {
        int changed=jdbc.update("""
                UPDATE test_task SET status='RECOVERY_REQUIRED',state_version=state_version+1
                WHERE id=? AND state_version=?
                """,slot.task(),taskVersion);
        if (changed!=1) throw conflict("TASK_VERSION_CONFLICT","Task state version has changed");
        if (attempt!=null) jdbc.update("UPDATE task_attempt SET status='RECOVERY_REQUIRED',state_version=state_version+1 WHERE id=?",attempt);
        jdbc.update("UPDATE serial_slot SET lease_owner=NULL,lease_token=NULL,lease_until=NULL WHERE id=1");
        events.append(slot.task(),attempt,"LEASE","RECOVERY_REQUIRED",Map.of("owner",slot.owner()==null ? "legacy" : slot.owner(),
                "leaseVersion",slot.version(),"stateVersion",taskVersion+1,"reason",reason));
    }

    public void submissionFailed(Lease lease) {
        park(lease,"DISPATCH_FAILED");
    }

    public void park(Lease lease,String reason) {
        guard(lease,() -> {
            long version=jdbc.queryForObject("SELECT state_version FROM test_task WHERE id=? FOR UPDATE",Long.class,lease.taskId());
            quarantine(slot(),lease.attemptId(),version,reason);
            afterCommit(() -> local.compareAndSet(lease,null));
        });
    }

    boolean renew(Lease lease) {
        if (lease == null || !lease.equals(held())) return false;
        boolean renewed = Boolean.TRUE.equals(tx.execute(ignored -> {
            lockSlot();
            return jdbc.update("""
                    UPDATE serial_slot SET lease_until=TIMESTAMPADD(MICROSECOND,?,CURRENT_TIMESTAMP(6))
                    WHERE id=1 AND active_task_id=? AND lease_owner=? AND lease_token=? AND lease_version=?
                    AND lease_until>CURRENT_TIMESTAMP(6)
                    """,ttl.toNanos()/1000,lease.taskId(),lease.owner(),lease.token(),lease.version())==1;
        }));
        if (!renewed) local.compareAndSet(lease,null);
        return renewed;
    }

    public void check(Lease lease) { guard(lease,() -> {}); }
    public boolean cancelled(Lease lease) {
        return guarded(lease,() -> jdbc.queryForObject("SELECT cancel_requested FROM test_task WHERE id=?",Boolean.class,lease.taskId()));
    }
    public void checkWork(Lease lease) {
        if (cancelled(lease)) throw conflict("TASK_CANCELLED","Cancellation requested at a work boundary");
    }
    public void verified(Lease lease) {
        guard(lease,() -> {
            if (jdbc.update("UPDATE test_task SET status='PREPARED',state_version=state_version+1 WHERE id=? AND status='RECOVERY_REQUIRED'",
                    lease.taskId())==1) {
                jdbc.update("UPDATE task_attempt SET status='PREPARED',state_version=state_version+1 WHERE id=? AND status='RECOVERY_REQUIRED'",lease.attemptId());
                events.append(lease.taskId(),lease.attemptId(),"RECOVERY","VERIFIED",Map.of("leaseVersion",lease.version()));
            }
        });
    }
    public void guard(Lease lease, Runnable work) { guarded(lease,() -> { work.run(); return null; }); }
    public <T> T guarded(Lease lease, Supplier<T> work) {
        if (lease == null || !lease.equals(held())) throw lost();
        return tx.execute(ignored -> {
            lockSlot();
            var current=jdbc.queryForList("""
                    SELECT id FROM serial_slot WHERE id=1 AND active_task_id=? AND lease_owner=? AND lease_token=?
                    AND lease_version=? AND lease_until>CURRENT_TIMESTAMP(6)
                    """,Integer.class,lease.taskId(),lease.owner(),lease.token(),lease.version());
            if (current.isEmpty()) throw lost();
            return work.get();
        });
    }

    public void release(Lease lease) {
        guard(lease,() -> {
            jdbc.update("UPDATE serial_slot SET active_task_id=NULL,lease_owner=NULL,lease_token=NULL,lease_until=NULL WHERE id=1");
            events.append(lease.taskId(),lease.attemptId(),"LEASE","RELEASED",Map.of("owner",lease.owner(),"leaseVersion",lease.version()));
            afterCommit(() -> local.compareAndSet(lease,null));
        });
    }

    private void lockSlot() {
        jdbc.queryForObject("SELECT id FROM serial_slot WHERE id=1 FOR UPDATE",Integer.class);
    }

    private Slot slot() {
        // A fresh statement samples database time after a competing holder has released the row lock.
        return jdbc.queryForObject("""
                SELECT active_task_id,lease_owner,lease_version,lease_until>CURRENT_TIMESTAMP(6) FROM serial_slot WHERE id=1
                """,(r,n)->new Slot(r.getString(1),r.getString(2),r.getLong(3),r.getBoolean(4)));
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { action.run(); }
        });
    }
    private static ApiException conflict(String code,String message) { return new ApiException(409,code,message); }
    private static ApiException lost() { return conflict("LEASE_LOST","This worker no longer owns the live task lease"); }
}
