package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.execution.CaseExecutor;
import com.agentops.aiopsagent.task.TaskEvents;
import com.agentops.aiopsagent.task.TaskLeases;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/** The fixture's registration and login happen before the READY checkpoint exists. */
final class SetupWriteJournal {
    record Ticket(String path, String key, String digest, String state) {}
    private final JdbcTemplate db;
    private final TaskEvents events;
    private final TaskLeases leases;
    private final TaskLeases.Lease lease;
    private final JobManifest job;

    SetupWriteJournal(JdbcTemplate db, TaskEvents events, TaskLeases leases, TaskLeases.Lease lease, JobManifest job) {
        this.db=db; this.events=events; this.leases=leases; this.lease=lease; this.job=job;
    }
    static boolean applies(String path) { return "/auth/register".equals(path) || "/auth/login".equals(path); }

    CaseExecutor.Reply send(String path,Object body,Function<String,CaseExecutor.Reply> transport) {
        if (!applies(path)) throw new IllegalArgumentException("Unsupported preparation operation");
        var ticket=plan(path,body);
        if (!"INTENT".equals(ticket.state())) throw CheckpointSecrets.unknown();
        sending(ticket);
        try {
            var reply=transport.apply(ticket.key());
            observed(ticket,reply.status());
            return reply;
        } catch (RuntimeException lostResponse) {
            // A timeout, a killed helper, or a lost commit acknowledgement cannot prove non-submission.
            unknown(ticket);
            throw CheckpointSecrets.unknown();
        }
    }

    Ticket plan(String path,Object body) {
        // The only payloads here use a newly generated 256-bit fixture password. Bind the fingerprint
        // to the specific attempt and operation; persist neither this payload nor the returned token.
        String digest=JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(Map.of(
                "attemptId",job.attemptId(),"method","POST","path",path,"body",body))));
        return leases.guarded(lease,() -> {
            leases.checkWork(lease);
            var prior=db.query("""
                    SELECT idempotency_key,request_sha256,state FROM setup_write_intent
                    WHERE attempt_id=? AND path=? FOR UPDATE
                    """,(r,n)->new Ticket(path,r.getString(1),r.getString(2),r.getString(3)),job.attemptId(),path);
            if (!prior.isEmpty()) {
                if (!digest.equals(prior.getFirst().digest())) throw CheckpointSecrets.unknown();
                return prior.getFirst();
            }
            var ticket=new Ticket(path,UUID.randomUUID().toString(),digest,"INTENT");
            db.update("""
                    INSERT INTO setup_write_intent(attempt_id,path,request_sha256,idempotency_key,state)
                    VALUES(?,?,?,?,'INTENT')
                    """,job.attemptId(),path,digest,ticket.key());
            event(ticket,"INTENT");
            return ticket;
        });
    }

    void sending(Ticket ticket) {
        leases.guard(lease,() -> {
            leases.checkWork(lease);
            if (db.update("UPDATE setup_write_intent SET state='SENDING' WHERE idempotency_key=? AND state='INTENT'",ticket.key())!=1)
                throw CheckpointSecrets.unknown();
            event(ticket,"SENDING");
        });
    }
    void observed(Ticket ticket,int status) {
        leases.guard(lease,() -> {
            if (db.update("UPDATE setup_write_intent SET state='OBSERVED',observed_status=? WHERE idempotency_key=? AND state='SENDING'",
                    status,ticket.key())!=1) throw CheckpointSecrets.unknown();
            events.append(job.taskId(),job.attemptId(),"SETUP_INTENT","OBSERVED",Map.of("path",ticket.path(),
                    "idempotencyKey",ticket.key(),"status",status));
        });
    }
    void unknown(Ticket ticket) {
        leases.guard(lease,() -> markUnknown(ticket));
    }
    private void markUnknown(Ticket ticket) {
        if (db.update("UPDATE setup_write_intent SET state='UNKNOWN' WHERE idempotency_key=? AND state='SENDING'",ticket.key())==1)
            event(ticket,"UNKNOWN");
    }
    void checkInterrupted() {
        boolean unresolved=leases.guarded(lease,() -> {
            var pending=db.query("""
                    SELECT path,idempotency_key,request_sha256,state FROM setup_write_intent
                    WHERE attempt_id=? AND state IN ('SENDING','UNKNOWN') FOR UPDATE
                    """,(r,n)->new Ticket(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),job.attemptId());
            pending.forEach(this::markUnknown);
            return !pending.isEmpty() || !db.queryForList("""
                    SELECT e.id FROM task_event e JOIN task_preparation p ON p.attempt_id=e.attempt_id
                    WHERE e.attempt_id=? AND e.stage='SETUP_CHECKPOINT' AND e.state='UNKNOWN' AND p.state='RUNNING'
                    LIMIT 1
                    """,Long.class,job.attemptId()).isEmpty();
        });
        // Reporting uncertainty inside the transaction would roll back the durable UNKNOWN transition.
        if (unresolved) throw CheckpointSecrets.unknown();
    }
    private void event(Ticket ticket,String state) {
        events.append(job.taskId(),job.attemptId(),"SETUP_INTENT",state,Map.of("path",ticket.path(),"idempotencyKey",ticket.key()));
    }
}
