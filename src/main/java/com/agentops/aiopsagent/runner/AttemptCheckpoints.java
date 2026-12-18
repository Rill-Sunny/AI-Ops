package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.execution.CaseExecutor;
import com.agentops.aiopsagent.task.TaskEvents;
import com.agentops.aiopsagent.task.TaskLeases;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import java.util.*;
import java.util.function.Supplier;

/** Immutable attempt and fence also apply to individual concurrent-case participants. */
final class AttemptCheckpoints {
    record Position(int ci,int si,int participant) {
        String field() { return "reply/"+ci+"/"+si+"/"+participant; }
    }
    record Intent(Position position,String path,String digest,String key,String state,JsonNode baseline,String reply,JsonNode verification) {}
    record Runtime(String phase,String cipher) {}
    private final JdbcTemplate db;
    private final TaskEvents events;
    private final TaskLeases leases;
    private final TaskLeases.Lease lease;
    private final JobManifest job;
    AttemptCheckpoints(JdbcTemplate db,TaskEvents events,TaskLeases leases,TaskLeases.Lease lease,JobManifest job) {
        this.db=db;this.events=events;this.leases=leases;this.lease=lease;this.job=job;
    }
    void checkWork() { leases.checkWork(lease); }
    private void checkOpen(Position p) {
        checkWork();
        int count=db.queryForObject("""
                SELECT COUNT(*) FROM attempt_step s JOIN task_preparation r ON r.attempt_id=s.attempt_id
                WHERE s.attempt_id=? AND case_index=? AND step_index=? AND s.state='RUNNING' AND r.state='EXECUTING'
                """,Integer.class,job.attemptId(),p.ci(),p.si());
        if(count!=1) throw CheckpointSecrets.unknown();
    }
    Runtime runtime() {
        var rows=db.query("SELECT phase,runtime_cipher FROM attempt_checkpoint WHERE attempt_id=?",
                (r,n)->new Runtime(r.getString(1),r.getString(2)),job.attemptId());
        if(rows.isEmpty()) throw CheckpointSecrets.unknown();
        return rows.getFirst();
    }
    long elapsedBusinessMillis() {
        return db.queryForObject("""
                SELECT GREATEST(0,TIMESTAMPDIFF(MICROSECOND,updated_at,CURRENT_TIMESTAMP(6)) DIV 1000)
                FROM attempt_checkpoint WHERE attempt_id=? AND phase='FIXTURE_READY'
                """,Long.class,job.attemptId());
    }
    void runtime(String previous,String phase,String cipher) {
        leases.guard(lease,()-> {
            int changed=previous==null ? db.update("INSERT INTO attempt_checkpoint(attempt_id,phase,runtime_cipher) VALUES(?,?,?)",job.attemptId(),phase,cipher)
                    : db.update("UPDATE attempt_checkpoint SET phase=?,runtime_cipher=? WHERE attempt_id=? AND phase=?",phase,cipher,job.attemptId(),previous);
            if(changed!=1) throw CheckpointSecrets.unknown();
            events.append(job.taskId(),job.attemptId(),"CHECKPOINT",phase,Map.of());
        });
    }
    Intent find(Position p) {
        var rows=db.query("""
                SELECT path,request_sha256,idempotency_key,state,baseline_json,response_cipher,verification_json FROM step_intent
                WHERE attempt_id=? AND case_index=? AND step_index=? AND participant=?
                """,(r,n)->new Intent(p,r.getString(1),r.getString(2),r.getString(3),r.getString(4),JsonSupport.tree(r.getString(5)),
                r.getString(6),r.getString(7)==null?null:JsonSupport.tree(r.getString(7))),
                job.attemptId(),p.ci(),p.si(),p.participant());
        return rows.isEmpty()?null:rows.getFirst();
    }
    List<Position> unresolved() {
        return db.query("""
                SELECT case_index,step_index,participant FROM step_intent WHERE attempt_id=? AND state IN ('SENDING','UNKNOWN')
                ORDER BY case_index,step_index,participant
                """,(r,n)->new Position(r.getInt(1),r.getInt(2),r.getInt(3)),job.attemptId());
    }
    Intent plan(Position p,String method,String path,String digest,Supplier<JsonNode> baseline) {
        var prior=find(p);
        if(prior!=null) {
            if(!prior.digest().equals(digest) || !prior.path().equals(path)) throw CheckpointSecrets.unknown();
            return prior;
        }
        JsonNode before=baseline.get(); // The LAS read runs outside the queue transaction.
        return leases.guarded(lease,()-> {
            checkOpen(p);
            String key=UUID.randomUUID().toString();
            db.update("""
                    INSERT INTO step_intent(attempt_id,case_index,step_index,participant,method,path,
                    request_sha256,idempotency_key,state,baseline_json) VALUES(?,?,?,?,?,?,?,?,'INTENT',?)
                    """,job.attemptId(),p.ci(),p.si(),p.participant(),method,path,digest,key,JsonSupport.canonical(before));
            event(p,"INTENT",key);
            return new Intent(p,path,digest,key,"INTENT",before,null,null);
        });
    }
    void sending(Intent intent) {
        leases.guard(lease,()-> {
            checkOpen(intent.position());
            if(db.update("UPDATE step_intent SET state='SENDING' WHERE idempotency_key=? AND state='INTENT'",intent.key())!=1)
                throw CheckpointSecrets.unknown();
            event(intent.position(),"SENDING",intent.key());
        });
    }
    void observed(Intent intent,String reply) {
        leases.guard(lease,()-> {
            if(db.update("UPDATE step_intent SET state='OBSERVED',response_cipher=? WHERE idempotency_key=? AND state='SENDING'",
                    reply,intent.key())!=1) throw CheckpointSecrets.unknown();
            event(intent.position(),"OBSERVED",intent.key());
        });
    }
    void verified(Intent intent,JsonNode evidence) {
        leases.guard(lease,()-> {
            if(db.update("UPDATE step_intent SET state='VERIFIED',verification_json=? WHERE idempotency_key=? AND state IN ('SENDING','UNKNOWN')",
                    JsonSupport.canonical(evidence),intent.key())!=1) throw CheckpointSecrets.unknown();
            event(intent.position(),"VERIFIED",intent.key());
        });
    }
    void unknown(Intent intent) {
        unknown(intent, JsonSupport.tree(Map.of("reason","CHECKPOINT_UNAVAILABLE")));
    }
    void unknown(Intent intent,JsonNode evidence) {
        leases.guard(lease,()-> {
            var current=find(intent.position());
            if(current==null || !Set.of("UNKNOWN","SENDING").contains(current.state())) return;
            db.update("UPDATE step_intent SET state='UNKNOWN',verification_json=? WHERE idempotency_key=?",
                    JsonSupport.canonical(evidence),intent.key());
            if("SENDING".equals(current.state())) event(intent.position(),"UNKNOWN",intent.key());
            events.append(job.taskId(),job.attemptId(),"STEP_VERIFICATION","UNKNOWN",
                    Map.of("idempotencyKey",intent.key(),"verification",evidence));
            var p=intent.position();
            db.update("UPDATE attempt_step SET state='UNKNOWN' WHERE attempt_id=? AND case_index=? AND step_index=? AND state='RUNNING'",
                    job.attemptId(),p.ci(),p.si());
        });
    }
    private void event(Position p,String state,String key) {
        events.append(job.taskId(),job.attemptId(),"STEP_INTENT",state,Map.of("caseIndex",p.ci(),"stepIndex",p.si(),
                "participant",p.participant(),"idempotencyKey",key));
    }
    CaseExecutor.Saved saved(int ci,int si,CheckpointSecrets secrets) {
        var rows=db.query("""
                SELECT detail_json,binding_cipher FROM attempt_step WHERE attempt_id=? AND case_index=? AND step_index=? AND completed_at IS NOT NULL
                """,(r,n)->{
                    if(r.getString(2)==null) throw CheckpointSecrets.unknown();
                    var step=tools.jackson.databind.json.JsonMapper.builder().build().treeToValue(JsonSupport.tree(r.getString(1)),CaseExecutor.Step.class);
                    var bindings=new HashMap<String,JsonNode>();
                    secrets.read("bindings/"+ci+"/"+si,r.getString(2)).properties().forEach(e->bindings.put(e.getKey(),e.getValue()));
                    return new CaseExecutor.Saved(step,bindings);
                },job.attemptId(),ci,si);
        return rows.isEmpty()?null:rows.getFirst();
    }
}
