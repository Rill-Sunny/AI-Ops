package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.investigation.InvestigationEvidence;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskService;
import com.agentops.aiopsagent.task.TaskLeases;
import com.agentops.aiopsagent.task.TaskEvents;
import com.agentops.aiopsagent.execution.CaseExecutor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

@Repository
@Profile("api")
public class PreparationStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TaskService tasks;
    private final TaskLeases leases;
    private final TaskEvents timeline;
    private final ThreadLocal<TaskLeases.Lease> context = new ThreadLocal<>();
    public PreparationStore(JdbcTemplate jdbc, TransactionTemplate tx, TaskService tasks, TaskLeases leases, TaskEvents timeline) {
        this.jdbc = jdbc; this.tx = tx; this.tasks = tasks;
        this.leases = leases; this.timeline = timeline;
    }
    void withLease(TaskLeases.Lease lease, Runnable work) {
        context.set(lease);
        try { work.run(); } finally { context.remove(); }
    }
    private TaskLeases.Lease lease(String task) {
        var current = context.get();
        if (current == null || !current.taskId().equals(task))
            throw new ApiException(409, "LEASE_LOST", "No lease for this task");
        return current;
    }
    Runnable commandFence(JobManifest job) {
        var current = lease(job.taskId());
        return () -> leases.check(current);
    }
    void checkLease(JobManifest job) { leases.check(lease(job.taskId())); }
    void checkWork(JobManifest job) { leases.checkWork(lease(job.taskId())); }
    AttemptCheckpoints checkpoints(JobManifest job) {
        return new AttemptCheckpoints(jdbc,timeline,leases,lease(job.taskId()),job);
    }
    SetupWriteJournal setupWrites(JobManifest job) {
        return new SetupWriteJournal(jdbc,timeline,leases,lease(job.taskId()),job);
    }
    private void write(JobManifest job, Runnable mutation) {
        leases.guard(lease(job.taskId()), mutation);
    }
    String sealHash(String attempt) {
        return jdbc.queryForList("SELECT manifest_sha256 FROM attempt_archive WHERE attempt_id=?",String.class,attempt)
                .stream().findFirst().orElse(null);
    }
    void recordSeal(JobManifest job,String hash) {
        write(job,() -> {
            String saved=sealHash(job.attemptId());
            if (saved==null) {
                jdbc.update("INSERT INTO attempt_archive(attempt_id,manifest_sha256) VALUES(?,?)",job.attemptId(),hash);
                append(job,"ARCHIVE","VERIFIED",Map.of("sha256",hash));
            } else if (!saved.equals(hash)) throw new PreparationFailure("ARCHIVE_DIGEST_MISMATCH");
        });
    }
    public record Resource(String kind, String name, String resourceId, String state) {}
    public record Event(long id, String stage, String state, JsonNode detail, String createdAt) {}
    public record Step(int caseIndex, int stepIndex, String caseId, String stepId, String state, JsonNode detail) {}
    public record Intent(int caseIndex,int stepIndex,int participant,String method,String path,String requestSha256,
                         String idempotencyKey,String state,JsonNode verification) {}
    public record View(String taskId, String attemptId, String state, String failureCode, String businessResult,
                       JsonNode manifest, JsonNode result, List<Event> events, List<JsonNode> buildTests, List<Resource> resources,
                       long stateVersion, List<Step> steps,List<Intent> intents) {}

    public boolean register(JobManifest manifest) {
        return leases.guarded(lease(manifest.taskId()), () -> jdbc.update("""
                INSERT IGNORE INTO task_preparation (attempt_id, manifest_json, result_json)
                VALUES (?, ?, '{"cleanup":"NOT_REQUESTED"}')
                """, manifest.attemptId(), JsonSupport.canonical(JsonSupport.tree(manifest))) == 1);
    }
    public boolean begin(String attempt) {
        return leases.guarded(context.get(), () -> jdbc.update("""
                UPDATE task_preparation SET state='RUNNING',state_version=state_version+1
                WHERE attempt_id=? AND state='PENDING'
                """,attempt) == 1);
    }
    long elapsedPreparationMillis(String attempt) {
        return jdbc.queryForObject("""
                SELECT GREATEST(0, TIMESTAMPDIFF(MICROSECOND,created_at,CURRENT_TIMESTAMP(6)) DIV 1000)
                FROM task_preparation WHERE attempt_id=?
                """, Long.class, attempt);
    }
    void registerChild(JobManifest parent, JobManifest child, int ordinal) {
        write(parent, () -> {
            int count = jdbc.update("""
                    INSERT INTO task_attempt(id, task_id, attempt_no, parent_attempt_id)
                    SELECT ?, a.task_id, ?, a.id FROM task_attempt a JOIN task_preparation p ON p.attempt_id=a.id
                    WHERE a.id=? AND a.task_id=? AND a.attempt_no=0 AND p.state='EXECUTING'
                    """, child.attemptId(), ordinal, parent.attemptId(), child.taskId());
            if (count != 1 || !register(child)) throw new PreparationFailure("REPRODUCTION_REGISTRATION_FAILED");
            event(child, "REPRODUCTION", "REGISTERED", Map.of("firstAttemptId", parent.attemptId(), "number", ordinal));
        });
    }
    List<String> unfinishedChildren(JobManifest parent) {
        return jdbc.queryForList("""
                SELECT a.id FROM task_attempt a JOIN task_preparation p ON p.attempt_id=a.id
                WHERE a.task_id=? AND a.parent_attempt_id=?
                  AND NOT (p.state IN ('CLOSED','FAILED','CANCELLED') AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.result_json,'$.cleanup')),'')='VERIFIED')
                ORDER BY a.attempt_no
                """, String.class, parent.taskId(), parent.attemptId());
    }
    List<String> children(JobManifest parent) {
        return jdbc.queryForList("SELECT id FROM task_attempt WHERE task_id=? AND parent_attempt_id=? ORDER BY attempt_no",
                String.class,parent.taskId(),parent.attemptId());
    }
    View authorizedAttempt(String taskId, String attemptId, ApiAccess access) {
        tasks.get(taskId, access, "task:read");
        return view(taskId, attemptId);
    }
    public View authorized(String taskId, ApiAccess access, String permission) {
        var task = tasks.get(taskId, access, permission);
        if (task.attemptId() == null) throw ApiException.missing("Task preparation");
        return view(task.taskId(), task.attemptId());
    }
    public JsonNode evidence(String taskId, String evidenceId, ApiAccess access) {
        var task = tasks.get(taskId, access, "task:read");
        if (task.attemptId() != null && InvestigationEvidence.isEvidenceId(evidenceId)) {
            var lists = jdbc.queryForList("""
                    SELECT JSON_EXTRACT(result_json,'$.execution.investigation.evidence')
                    FROM task_preparation WHERE attempt_id=?
                    """, String.class, task.attemptId());
            for (String list : lists) {
                if (list == null) continue;
                for (JsonNode entry : JsonSupport.tree(list)) {
                    if (evidenceId.equals(entry.path("evidenceId").asString(""))) return entry;
                }
            }
        }
        throw ApiException.missing("Task evidence");
    }
    public View view(String taskId, String attempt) {
        return tx.execute(ignored -> readView(taskId, attempt));
    }
    private View readView(String taskId, String attempt) {
        var records = jdbc.query("""
                SELECT p.state, p.failure_code, p.business_result, p.manifest_json, p.result_json,p.state_version
                FROM task_preparation p JOIN task_attempt a ON p.attempt_id=a.id
                WHERE p.attempt_id=? AND a.task_id=?
                """, (rs, n) -> new View(taskId, attempt, rs.getString(1), rs.getString(2), rs.getString(3),
                  JsonSupport.tree(rs.getString(4)), JsonSupport.tree(rs.getString(5)), events(attempt), reports(attempt), resources(attempt),
                  rs.getLong(6), steps(attempt),intents(attempt)), attempt, taskId);
        if (records.isEmpty()) throw ApiException.missing("Task preparation");
        return records.getFirst();
    }
    public List<Event> events(String attempt) {
        return jdbc.query("SELECT id, stage, state, detail_json, created_at FROM preparation_event WHERE attempt_id=? ORDER BY id",
                (rs, n) -> new Event(rs.getLong(1), rs.getString(2), rs.getString(3), JsonSupport.tree(rs.getString(4)),
                        rs.getTimestamp(5).toInstant().toString()), attempt);
    }
    public List<JsonNode> reports(String attempt) {
        return jdbc.query("SELECT report_json FROM build_test_report WHERE attempt_id=? ORDER BY kind",
                (rs, n) -> JsonSupport.tree(rs.getString(1)), attempt);
    }
    public List<Resource> resources(String attempt) {
        return jdbc.query("SELECT kind, resource_name, resource_id, state FROM environment_resource WHERE attempt_id=? ORDER BY id",
                (rs, n) -> new Resource(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), attempt);
    }
    private List<Step> steps(String attempt) {
        return jdbc.query("""
                SELECT case_index,step_index,case_id,step_id,state,detail_json FROM attempt_step
                WHERE attempt_id=? ORDER BY case_index,step_index
                """,(rs,n) -> new Step(rs.getInt(1),rs.getInt(2),rs.getString(3),rs.getString(4),
                rs.getString(5),rs.getString(6)==null ? null : JsonSupport.tree(rs.getString(6))),attempt);
    }
    private List<Intent> intents(String attempt) {
        return jdbc.query("""
                SELECT case_index,step_index,participant,method,path,request_sha256,idempotency_key,state,verification_json
                FROM step_intent WHERE attempt_id=? ORDER BY case_index,step_index,participant
                """,(r,n)->new Intent(r.getInt(1),r.getInt(2),r.getInt(3),r.getString(4),r.getString(5),r.getString(6),
                r.getString(7),r.getString(8),r.getString(9)==null?null:JsonSupport.tree(r.getString(9))),attempt);
    }
    void startStep(JobManifest job, int ci, int si) {
        write(job, () -> {
            checkWork(job);
            if (jdbc.update("""
                    UPDATE attempt_step SET state='RUNNING',started_at=CURRENT_TIMESTAMP(6)
                    WHERE attempt_id=? AND case_index=? AND step_index=? AND state='PENDING'
                    """,job.attemptId(),ci,si)!=1) {
                String state=jdbc.queryForObject("SELECT state FROM attempt_step WHERE attempt_id=? AND case_index=? AND step_index=?",
                        String.class,job.attemptId(),ci,si);
                if ("RUNNING".equals(state) || "UNKNOWN".equals(state)) return;
                throw conflict();
            }
            timeline.append(job.taskId(),job.attemptId(),"BUSINESS_STEP","RUNNING",Map.of("caseIndex",ci,"stepIndex",si));
        });
    }
    void finishStep(JobManifest job, int ci, int si, String caseId, JsonNode ruleRefs, CaseExecutor.Step step,String bindings) {
        boolean committed=leases.guarded(lease(job.taskId()), () -> {
            var checkpoints=checkpoints(job);
            var outstanding=checkpoints.unresolved().stream().filter(p->p.ci()==ci && p.si()==si).toList();
            if(!outstanding.isEmpty()) {
                for(var p:outstanding) checkpoints.unknown(checkpoints.find(p));
                return false;
            }
            if (jdbc.update("""
                    UPDATE attempt_step SET state=?,detail_json=?,binding_cipher=?,completed_at=CURRENT_TIMESTAMP(6)
                    WHERE attempt_id=? AND case_index=? AND step_index=? AND case_id=? AND step_id=?
                      AND state IN ('PENDING','RUNNING','UNKNOWN')
                    """,step.outcome(),JsonSupport.canonical(JsonSupport.tree(step)),bindings,job.attemptId(),ci,si,caseId,step.id())!=1)
                throw conflict();
            append(job,"BUSINESS_STEP",step.outcome(),Map.of("caseIndex",ci,"stepIndex",si,
                    "caseId",caseId,"ruleRefs",ruleRefs,"step",step));
            return true;
        });
        if(!committed) throw CheckpointSecrets.unknown();
    }
    record Command(String type, String mode) {}
    void request(View view, String type, String mode) {
        tx.executeWithoutResult(ignored -> {
            jdbc.queryForObject("SELECT id FROM serial_slot WHERE id=1 FOR UPDATE",Integer.class);
            if(!"CLEANUP".equals(type) && Boolean.TRUE.equals(jdbc.queryForObject("SELECT cancel_requested FROM test_task WHERE id=?",Boolean.class,view.taskId())))
                throw new ApiException(409,"TASK_CANCELLED","Cancellation already requested");
            var versions = jdbc.query("""
                    SELECT state_version FROM task_preparation WHERE attempt_id=? FOR UPDATE
                    """,(r,n) -> r.getLong(1),view.attemptId());
            var existing = jdbc.query("""
                    SELECT mode,state FROM runner_command WHERE attempt_id=? AND command_type=?
                    """,(r,n) -> new String[]{r.getString(1),r.getString(2)}, view.attemptId(),type);
            if (!existing.isEmpty() && !"FAILED".equals(existing.getFirst()[1])) {
                if (!java.util.Objects.equals(mode,existing.getFirst()[0]))
                    throw new ApiException(409,"EXECUTION_MODE_CONFLICT","This attempt already selected a different mode");
                return;
            }
            var active = jdbc.queryForList("""
                    SELECT id FROM serial_slot WHERE id=1 AND active_task_id=?
                    AND lease_token IS NOT NULL AND lease_until>CURRENT_TIMESTAMP(6)
                    """,Integer.class,view.taskId());
            if (active.isEmpty()) throw new ApiException(409,"LEASE_UNAVAILABLE","Task has no live worker lease");
            if (versions.isEmpty() || versions.getFirst()!=view.stateVersion()) throw conflict();
            boolean started = "EXECUTE".equals(type) ? startExecution(view.attemptId(),mode) : startCleanup(view.attemptId());
            if (!started) throw conflict();
            if (existing.isEmpty()) {
                jdbc.update("INSERT INTO runner_command(attempt_id,command_type,mode) VALUES(?,?,?)",view.attemptId(),type,mode);
            } else {
                jdbc.update("""
                        UPDATE runner_command SET state='PENDING',requested_at=CURRENT_TIMESTAMP(6),claimed_at=NULL,completed_at=NULL
                        WHERE attempt_id=? AND command_type=?
                        """,view.attemptId(),type);
            }
            timeline.append(view.taskId(),view.attemptId(),type,"REQUESTED",Map.of("stateVersion",view.stateVersion()+1));
        });
    }
    Command claimCommand(TaskLeases.Lease lease) {
        return leases.guarded(lease, () -> {
            var commands = jdbc.query("""
                    SELECT command_type,mode FROM runner_command WHERE attempt_id=? AND state='PENDING'
                    ORDER BY requested_at LIMIT 1 FOR UPDATE
                    """,(r,n) -> new Command(r.getString(1),r.getString(2)),lease.attemptId());
            if (commands.isEmpty()) return automaticCleanup(lease);
            var command = commands.getFirst();
            jdbc.update("UPDATE runner_command SET state='CLAIMED',claimed_at=CURRENT_TIMESTAMP(6) WHERE attempt_id=? AND command_type=?",
                    lease.attemptId(),command.type());
            timeline.append(lease.taskId(),lease.attemptId(),command.type(),"CLAIMED",Map.of("owner",lease.owner()));
            return command;
        });
    }
    private void finishCommand(JobManifest job, String type, String state) {
        jdbc.update("""
                UPDATE runner_command SET state=?,completed_at=CURRENT_TIMESTAMP(6)
                WHERE attempt_id=? AND command_type=? AND state IN ('PENDING','CLAIMED')
                """,state,job.attemptId(),type);
    }
    private Command automaticCleanup(TaskLeases.Lease lease) {
        // Keep the existing explicit cleanup endpoint usable. Both paths claim the same state transition.
        var due=jdbc.queryForList("""
                SELECT p.attempt_id FROM task_preparation p WHERE p.attempt_id=? AND (
                  (p.state='READY' AND p.business_result NOT IN ('NOT_RUN','RUNNING') AND EXISTS (
                    SELECT 1 FROM preparation_event e WHERE e.attempt_id=p.attempt_id AND e.stage='BUSINESS_EXECUTION'
                      AND e.created_at<=TIMESTAMPADD(SECOND,-30,CURRENT_TIMESTAMP(6))))
                  OR (p.state IN ('ARCHIVE_FAILED','CLEANUP_FAILED') AND
                    (SELECT COUNT(*) FROM task_event e WHERE e.attempt_id=p.attempt_id AND e.stage='CLEANUP' AND e.state='AUTO_RETRY')<2
                    AND (SELECT MAX(e.created_at) FROM task_event e WHERE e.attempt_id=p.attempt_id AND e.stage='PREPARATION_STATE')
                        <=TIMESTAMPADD(SECOND,-5,CURRENT_TIMESTAMP(6))))
                """,String.class,lease.attemptId());
        if (due.isEmpty() || !startCleanup(lease.attemptId())) return null;
        jdbc.update("""
                INSERT INTO runner_command(attempt_id,command_type,state,claimed_at) VALUES(?,'CLEANUP','CLAIMED',CURRENT_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE state='CLAIMED',claimed_at=CURRENT_TIMESTAMP(6),completed_at=NULL
                """,lease.attemptId());
        boolean retry=jdbc.queryForObject("""
                SELECT COUNT(*) FROM task_event WHERE attempt_id=? AND stage='PREPARATION_STATE' AND state IN ('ARCHIVE_FAILED','CLEANUP_FAILED')
                """,Integer.class,lease.attemptId())>0;
        timeline.append(lease.taskId(),lease.attemptId(),"CLEANUP",retry ? "AUTO_RETRY" : "AUTO_REQUESTED",Map.of());
        return new Command("CLEANUP",null);
    }
    private static ApiException conflict() {
        return new ApiException(409,"PREPARATION_STATE_CONFLICT","Preparation state has changed or disallows this operation");
    }
    public void event(JobManifest job, String stage, String state, Object detail) {
        write(job, () -> append(job,stage,state,detail));
    }
    private void append(JobManifest job, String stage, String state, Object detail) {
        jdbc.update("INSERT INTO preparation_event (attempt_id, stage, state, detail_json) VALUES (?, ?, ?, ?)",
                job.attemptId(), stage, state, JsonSupport.canonical(JsonSupport.tree(detail)));
        timeline.append(job.taskId(), job.attemptId(), stage, state, detail);
    }
    public void report(JobManifest job, String kind, Object report) {
        write(job, () -> jdbc.update("INSERT INTO build_test_report (attempt_id, kind, report_json) VALUES (?, ?, ?)",
                job.attemptId(), kind, JsonSupport.canonical(JsonSupport.tree(report))));
    }
    public void result(JobManifest job, String key, Object value) {
        write(job, () -> jdbc.update("UPDATE task_preparation SET result_json=JSON_SET(result_json, ?, CAST(? AS JSON)) WHERE attempt_id=?",
                "$." + key, JsonSupport.canonical(JsonSupport.tree(value)), job.attemptId()));
    }
    public void state(JobManifest job, String state, String taskStatus, String failure) {
        write(job, () -> {
            int updated = jdbc.update("""
                    UPDATE task_preparation SET state=?, state_version=state_version+1,
                        failure_code=IF(? IN ('ARCHIVE_FAILED','CLEANUP_FAILED'),failure_code,COALESCE(failure_code,?))
                    WHERE attempt_id=? AND ((?='READY' AND state='RUNNING')
                      OR (?='FAILED' AND state IN ('PENDING','RUNNING','EXECUTING','READY','CLEANING'))
                      OR (? IN ('CLOSED','CANCELLED','CLEANUP_FAILED','ARCHIVE_FAILED') AND state='CLEANING'))
                    """,state,state,failure,job.attemptId(),state,state,state);
            if (updated != 1) throw conflict();
            jdbc.update("UPDATE task_attempt SET status=?,state_version=state_version+1 WHERE id=?", taskStatus, job.attemptId());
            jdbc.update("""
                    UPDATE test_task t JOIN task_attempt a ON a.task_id=t.id SET t.status=?, t.state_version=t.state_version+1
                    WHERE t.id=? AND a.id=? AND a.attempt_no=0
                    """, taskStatus, job.taskId(), job.attemptId());
            timeline.append(job.taskId(),job.attemptId(),"PREPARATION_STATE",state,Map.of("taskStatus",taskStatus));
            if (state.equals("CLEANUP_FAILED") || state.equals("ARCHIVE_FAILED")) finishCommand(job,"CLEANUP","FAILED");
        });
    }
    public boolean beginExecution(String attempt, String mode) {
        return leases.guarded(context.get(), () -> startExecution(attempt,mode));
    }
    private boolean startExecution(String attempt, String mode) {
        int changed = jdbc.update("""
                UPDATE task_preparation SET state='EXECUTING', state_version=state_version+1,business_result='RUNNING',
                    result_json=JSON_SET(result_json,'$.execution',JSON_OBJECT('mode',?))
                WHERE attempt_id=? AND state='READY' AND business_result='NOT_RUN'
                """, mode, attempt);
        if (changed == 0) return false;
        jdbc.update("""
                INSERT INTO attempt_step(attempt_id,case_index,step_index,case_id,step_id)
                SELECT p.attempt_id,s.ci-1,s.si-1,s.case_id,s.step_id FROM task_preparation p
                JOIN JSON_TABLE(p.manifest_json,'$.snapshot.cases[*]' COLUMNS(ci FOR ORDINALITY,
                    case_id VARCHAR(128) PATH '$.definition.caseId',
                    NESTED PATH '$.definition.steps[*]' COLUMNS(si FOR ORDINALITY, step_id VARCHAR(128) PATH '$.id'))) s ON TRUE
                WHERE p.attempt_id=? AND s.step_id IS NOT NULL
                """, attempt);
        return true;
    }
    public void finishExecution(JobManifest job, String outcome, Map<String,Object> report) {
        String execution = JsonSupport.canonical(JsonSupport.tree(report));
        write(job, () -> {
            checkWork(job);
            if(!checkpoints(job).unresolved().isEmpty()) throw CheckpointSecrets.unknown();
            int completed = jdbc.update("""
                    UPDATE task_preparation SET state='READY',state_version=state_version+1,business_result=?,
                        result_json=JSON_SET(result_json,'$.execution',CAST(? AS JSON))
                    WHERE attempt_id=? AND state='EXECUTING' AND business_result='RUNNING'
                    """, outcome, execution, job.attemptId());
            if (completed == 1) {
                append(job,"BUSINESS_EXECUTION",outcome,Map.of("mode",report.get("mode")));
                finishCommand(job,"EXECUTE","DONE");
            }
        });
    }
    String resumeExecution(JobManifest job) {
        return leases.guarded(lease(job.taskId()),()-> {
            checkWork(job);
            var modes=jdbc.queryForList("""
                    SELECT c.mode FROM runner_command c JOIN task_preparation p ON p.attempt_id=c.attempt_id
                    WHERE p.attempt_id=? AND p.state='EXECUTING' AND c.command_type='EXECUTE'
                    AND c.state IN ('PENDING','CLAIMED') FOR UPDATE
                    """,String.class,job.attemptId());
            if(modes.size()!=1) throw CheckpointSecrets.unknown();
            jdbc.update("UPDATE runner_command SET state='CLAIMED',claimed_at=CURRENT_TIMESTAMP(6) WHERE attempt_id=? AND command_type='EXECUTE'",job.attemptId());
            return modes.getFirst();
        });
    }
    boolean beginCancellation(JobManifest job) {
        return leases.guarded(lease(job.taskId()),()-> {
            if(!leases.cancelled(lease(job.taskId()))) return false;
            if(!checkpoints(job).unresolved().isEmpty()) throw CheckpointSecrets.unknown();
            // A V7 attempt already dispatching work has no write-ahead ledger to establish its outcome.
            if(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM task_preparation p WHERE p.attempt_id=? AND p.state='EXECUTING'
                    AND NOT EXISTS(SELECT 1 FROM attempt_checkpoint c WHERE c.attempt_id=p.attempt_id)
                    """,Integer.class,job.attemptId())>0) throw CheckpointSecrets.unknown();
            String state=jdbc.queryForObject("SELECT state FROM task_preparation WHERE attempt_id=?",String.class,job.attemptId());
            if("CANCELLED".equals(state) || "CLOSED".equals(state)) return false;
            if(!"CLEANING".equals(state)) jdbc.update("UPDATE task_preparation SET state='CLEANING',state_version=state_version+1 WHERE attempt_id=?",job.attemptId());
            jdbc.update("""
                    UPDATE attempt_step s SET s.state=COALESCE((SELECT MAX(i.state) FROM step_intent i
                    WHERE i.attempt_id=s.attempt_id AND i.case_index=s.case_index AND i.step_index=s.step_index
                    AND i.state IN ('OBSERVED','VERIFIED')),'CANCELLED')
                    WHERE s.attempt_id=? AND s.state IN ('RUNNING','PENDING','UNKNOWN')
                    """,job.attemptId());
            jdbc.update("UPDATE task_preparation SET business_result='CANCELLED' WHERE attempt_id=? AND business_result='RUNNING'",job.attemptId());
            finishCommand(job,"EXECUTE","CANCELLED");
            return true;
        });
    }
    public boolean beginCleanup(String attempt) {
        return leases.guarded(context.get(), () -> startCleanup(attempt));
    }
    private boolean startCleanup(String attempt) {
        return jdbc.update("""
                UPDATE task_preparation SET state='CLEANING',state_version=state_version+1
                WHERE attempt_id=? AND state IN ('READY','FAILED','CLEANUP_FAILED','ARCHIVE_FAILED')
                """, attempt) == 1;
    }
    public void release(JobManifest job) {
        var current = lease(job.taskId());
        if (current.attemptId().equals(job.attemptId())) leases.guard(current, () -> {
            // A failure constructing the runner has no Docker environment or cleanup callback.
            jdbc.update("""
                    UPDATE test_task SET retention_due_at=TIMESTAMPADD(DAY,90,CURRENT_TIMESTAMP(6))
                    WHERE id=? AND status='PREPARATION_FAILED' AND retention_due_at IS NULL
                    """,job.taskId());
            leases.release(current);
        });
    }
    public void completeCleanup(JobManifest job, boolean failed, java.util.function.Consumer<View> archive) {
        boolean cancelled=leases.cancelled(lease(job.taskId()));
        String terminal = cancelled ? "CANCELLED" : failed ? "FAILED" : "CLOSED";
        event(job, "CLEANUP", "PASSED", Map.of("ownershipChecked", true));
        var current = view(job.taskId(),job.attemptId());
        if (!current.state().equals("CLEANING")) throw conflict();
        // Archive the exact terminal projection outside the slot transaction. MySQL publishes it only after verification.
        archive.accept(new View(current.taskId(),current.attemptId(),terminal,current.failureCode(),current.businessResult(),
                current.manifest(),current.result(),current.events(),current.buildTests(),current.resources(),current.stateVersion()+1,current.steps(),current.intents()));
        write(job, () -> {
            if(cancelled!=leases.cancelled(lease(job.taskId()))) throw new ApiException(409,"TASK_CANCELLED","Cancellation arrived during archive");
            state(job,terminal,cancelled ? "CANCELLED" : failed ? "PREPARATION_FAILED" : "STOPPED",null);
            jdbc.update("""
                    UPDATE test_task t JOIN task_attempt a ON a.task_id=t.id
                    SET t.retention_due_at=TIMESTAMPADD(DAY,?,CURRENT_TIMESTAMP(6))
                    WHERE a.id=? AND a.attempt_no=0
                    """,!failed && !cancelled && "PASS".equals(current.businessResult()) ? 30 : 90,job.attemptId());
            finishCommand(job,"CLEANUP","DONE");
            release(job);
        });
    }
    public void plan(JobManifest job, String kind, String name) {
        write(job, () -> {
            checkWork(job);
            jdbc.update("INSERT INTO environment_resource (attempt_id, kind, resource_name) VALUES (?, ?, ?)", job.attemptId(), kind, name);
        });
    }
    public void created(JobManifest job, String kind, String name, String id) {
        write(job, () -> jdbc.update("UPDATE environment_resource SET state='CREATED', resource_id=? WHERE attempt_id=? AND kind=? AND resource_name=?",
                id, job.attemptId(), kind, name));
    }
    public void deleted(JobManifest job, Resource resource) {
        write(job, () -> jdbc.update("UPDATE environment_resource SET state='DELETED' WHERE attempt_id=? AND kind=? AND resource_name=?",
                job.attemptId(), resource.kind(), resource.name()));
    }
}
