package com.agentops.aiopsagent.task;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.cases.CaseService;
import com.agentops.aiopsagent.project.ProjectService;
import com.agentops.aiopsagent.rules.RuleService;
import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Profile("api")
public class TaskService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ProjectService projects;
    private final RuleService rules;
    private final CaseService cases;
    private final TaskEvents events;
    public TaskService(JdbcTemplate jdbc, TransactionTemplate transactions, ProjectService projects,
                       RuleService rules, CaseService cases, TaskEvents events) {
        this.jdbc = jdbc; this.transactions = transactions; this.projects = projects; this.rules = rules; this.cases = cases;
        this.events = events;
    }
    public record CaseRef(@NotBlank String caseId, @NotBlank String version) {}
    public record Replay(@NotNull UUID dataSeed, @Min(1) @Max(253402041599L) long fixtureEpochSeconds,
                         @NotBlank @Pattern(regexp="[a-f0-9]{64}") String inputsSha256,
                         @NotBlank @Pattern(regexp="[a-f0-9]{64}") String runtimeSha256) {}
    public record Creation(@NotBlank String projectId, @NotBlank String projectVersion,
                           @NotBlank String ruleVersion, @NotEmpty @Size(max = 50) List<@NotNull @Valid CaseRef> cases,
                           Boolean searchEnabled, String branch, @Valid Replay replay) {
        public Creation(String projectId, String projectVersion, String ruleVersion, List<CaseRef> cases, Boolean searchEnabled, String branch) {
            this(projectId,projectVersion,ruleVersion,cases,searchEnabled,branch,null);
        }
        public Creation(String projectId, String projectVersion, String ruleVersion, List<CaseRef> cases, Boolean searchEnabled) {
            this(projectId, projectVersion, ruleVersion, cases, searchEnabled, null);
        }
        public Creation(String projectId, String projectVersion, String ruleVersion, List<CaseRef> cases) {
            this(projectId, projectVersion, ruleVersion, cases, false);
        }
    }
    public record Task(String taskId, String projectId, String status, String snapshotSha256,
                       JsonNode snapshot, String createdAt, String attemptId, String branch, String supersededBy, long stateVersion,
                       String parentTaskId, boolean cancelRequested) {
        public Task(String taskId, String projectId, String status, String snapshotSha256, JsonNode snapshot,
                    String createdAt, String attemptId, String branch, String supersededBy, long stateVersion) {
            this(taskId,projectId,status,snapshotSha256,snapshot,createdAt,attemptId,branch,supersededBy,stateVersion,null,false);
        }
        public Task(String taskId, String projectId, String status, String snapshotSha256,
                    JsonNode snapshot, String createdAt, String attemptId) {
            this(taskId, projectId, status, snapshotSha256, snapshot, createdAt, attemptId, null, null, 0, null, false);
        }
    }
    public record Event(long id, String taskId, String attemptId, String stage, String state, JsonNode detail, String createdAt) {}
    private record Previous(String id, long stateVersion) {}

    static void validateBranch(String name) {
        if (name == null) return;
        if (name.isEmpty() || name.codePointCount(0,name.length()) > 255 || name.equals("@") || name.startsWith("-")
                || name.endsWith(".") || name.contains("..") || name.contains("@{")
                || name.chars().anyMatch(c -> c <= 32 || c == 127 || "~^:?*[\\".indexOf(c) >= 0))
            throw ApiException.invalid("Invalid branch name");
        for (String part : name.split("/", -1))
            if (part.isEmpty() || part.startsWith(".") || part.endsWith(".lock")) throw ApiException.invalid("Invalid branch name");
    }

    static String requestHash(Creation input) {
        var request = (tools.jackson.databind.node.ObjectNode) JsonSupport.tree(input);
        if (!Boolean.TRUE.equals(input.searchEnabled())) request.remove("searchEnabled");
        if (input.branch() == null) request.remove("branch");
        if (input.replay() == null) request.remove("replay");
        return JsonSupport.hash(JsonSupport.canonical(request));
    }

    private static void validateKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw ApiException.invalid("Idempotency-Key must contain 1-128 letters, digits, underscores, dots, colons or hyphens");
        }
    }

    public Task create(Creation input, String idempotencyKey, ApiAccess access) {
        access.require(input.projectId(), "task:write");
        validateKey(idempotencyKey);
        if (input.cases().stream().distinct().count() != input.cases().size()) {
            throw ApiException.invalid("Duplicate case version references");
        }
        validateBranch(input.branch());
        String hash = requestHash(input);
        String existing = existingId(access.clientId(), idempotencyKey, hash);
        if (existing != null) return get(existing, access, "task:write");

        // Versions are append-only. Build and hash the fixed input before taking the admission lock.
        String snapshot = freeze(input);
        String snapshotHash = JsonSupport.hash(snapshot);
        String id = transactions.execute(tx -> {
            jdbc.queryForObject("SELECT id FROM serial_slot WHERE id = 1 FOR UPDATE", Integer.class);
            String duplicate = existingId(access.clientId(), idempotencyKey, hash);
            if (duplicate != null) return duplicate;
            String created = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO test_task (id, project_id, client_id, idempotency_key, request_sha256, snapshot_json, snapshot_sha256, branch_name)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, created, input.projectId(), access.clientId(), idempotencyKey, hash, snapshot, snapshotHash, input.branch());
            events.append(created, null, "QUEUE", "QUEUED", Map.of("stateVersion", 0));
            if (input.branch() != null) supersedeWaiting(input, created);
            return created;
        });
        return get(id, access, "task:write");
    }

    private String existingId(String clientId, String key, String hash) {
        var rows = jdbc.queryForList("SELECT id, request_sha256 FROM test_task WHERE client_id = ? AND idempotency_key = ?", clientId, key);
        if (rows.isEmpty()) return null;
        if (!hash.equals(rows.getFirst().get("request_sha256")))
            throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "This key already identifies a different creation request");
        return (String) rows.getFirst().get("id");
    }

    public Task rerun(String parentId, String key, ApiAccess access) {
        get(parentId, access, "task:write");
        validateKey(key);
        String hash = JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(Map.of("operation","rerun","parentTaskId",parentId))));
        String id = transactions.execute(tx -> {
            jdbc.queryForObject("SELECT id FROM serial_slot WHERE id=1 FOR UPDATE", Integer.class);
            String existing = existingId(access.clientId(), key, hash);
            if (existing != null) return existing;
            String child = UUID.randomUUID().toString();
            // Copy the original snapshot without resolving its version names again or replacing unrelated waiting work.
            int inserted = jdbc.update("""
                    INSERT INTO test_task(id,project_id,client_id,idempotency_key,request_sha256,snapshot_json,
                                          snapshot_sha256,branch_name,parent_task_id)
                    SELECT ?,project_id,?,?,?,snapshot_json,snapshot_sha256,branch_name,id FROM test_task WHERE id=? AND retention_state='LIVE'
                    """, child,access.clientId(),key,hash,parentId);
            if (inserted != 1) throw ApiException.missing("Parent task");
            events.append(child,null,"QUEUE","QUEUED",Map.of("stateVersion",0,"parentTaskId",parentId));
            events.append(parentId,null,"CONTROL","RERUN_CREATED",Map.of("newTaskId",child));
            return child;
        });
        return get(id,access,"task:write");
    }

    record Cancellation(String status, boolean requested, long version, String attemptId) {
        String nextEvent(boolean active, boolean alreadyWoken) {
            if (requested && !(active && status.equals("RECOVERY_REQUIRED") && !alreadyWoken)) return null;
            if (active) return "CANCEL_REQUESTED";
            if (status.equals("QUEUED") && attemptId==null) return "CANCELLED";
            throw new ApiException(409,"INVALID_TASK_STATE","Only waiting or active tasks can be cancelled");
        }
    }
    public Task cancel(String id, ApiAccess access) {
        get(id,access,"task:cancel");
        transactions.executeWithoutResult(tx -> {
            String active = jdbc.queryForObject("SELECT active_task_id FROM serial_slot WHERE id=1 FOR UPDATE",String.class);
            var task = jdbc.queryForObject("""
                    SELECT t.status,t.cancel_requested,t.state_version,a.id FROM test_task t
                    LEFT JOIN task_attempt a ON a.task_id=t.id AND a.attempt_no=0
                    WHERE t.id=? FOR UPDATE
                    """,(r,n) -> new Cancellation(r.getString(1),r.getBoolean(2),r.getLong(3),r.getString(4)),id);
            boolean quarantined = task.status().equals("RECOVERY_REQUIRED");
            boolean alreadyWoken = false;
            if (task.requested() && quarantined && id.equals(active)) {
                // A cancellation that preceded a quarantine may wake reconciliation once after an explicit retry.
                alreadyWoken = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM task_event WHERE task_id=? AND stage='CONTROL' AND state='CANCEL_REQUESTED'
                            AND detail_json->>'$.afterQuarantine'='true'
                        """, Integer.class,id) != 0;
            }
            String event = task.nextEvent(id.equals(active),alreadyWoken);
            if (event == null) return;
            String state = event.equals("CANCELLED") ? "CANCELLED" : task.status();
            int changed = jdbc.update("""
                    UPDATE test_task SET cancel_requested=TRUE,status=?,state_version=state_version+1,
                        retention_due_at=IF(?='CANCELLED',TIMESTAMPADD(DAY,90,CURRENT_TIMESTAMP(6)),retention_due_at)
                    WHERE id=? AND state_version=?
                    """,state,state,id,task.version());
            if (changed != 1) throw new ApiException(409,"TASK_VERSION_CONFLICT","Task state version has changed");
            events.append(id,task.attemptId(),"CONTROL",event,
                    Map.of("stateVersion",task.version()+1,"afterQuarantine",quarantined));
        });
        return get(id,access,"task:cancel");
    }

    private record Quarantine(long id, long leaseGeneration) {}
    public Task recover(String id, String key, ApiAccess access) {
        get(id,access,"task:start");
        validateKey(key);
        String keyHash=JsonSupport.hash(key);
        transactions.executeWithoutResult(tx -> {
            String active=jdbc.queryForObject("SELECT active_task_id FROM serial_slot WHERE id=1 FOR UPDATE",String.class);
            var duplicate=jdbc.queryForList("""
                    SELECT id FROM task_event WHERE task_id=? AND stage='CONTROL' AND state='RECOVERY_REQUESTED'
                      AND detail_json->>'$.idempotencyKeySha256'=? LIMIT 1
                    """,Long.class,id,keyHash);
            if (!duplicate.isEmpty()) return;
            var task=jdbc.queryForObject("""
                    SELECT t.status,t.cancel_requested,t.state_version,a.id FROM test_task t
                    LEFT JOIN task_attempt a ON a.task_id=t.id AND a.attempt_no=0 WHERE t.id=? FOR UPDATE
                    """,(r,n) -> new Cancellation(r.getString(1),r.getBoolean(2),r.getLong(3),r.getString(4)),id);
            if (!id.equals(active) || !"RECOVERY_REQUIRED".equals(task.status()))
                throw new ApiException(409,"INVALID_TASK_STATE","Only the quarantined task in the execution slot can request recovery");
            var markers=jdbc.query("""
                    SELECT id,CAST(detail_json->>'$.leaseVersion' AS UNSIGNED) FROM task_event
                    WHERE task_id=? AND stage='LEASE' AND state='RECOVERY_REQUIRED' ORDER BY id DESC LIMIT 1
                    """,(r,n) -> new Quarantine(r.getLong(1),r.getLong(2)),id);
            if (markers.isEmpty() || markers.getFirst().leaseGeneration()<=0)
                throw new ApiException(409,"RECOVERY_UNAVAILABLE","No fenced execution checkpoint is available for reconciliation");
            var marker=markers.getFirst();
            boolean pending=!jdbc.queryForList("""
                    SELECT id FROM task_event WHERE task_id=? AND id>? AND (
                        (stage='CONTROL' AND state IN ('RECOVERY_REQUESTED','CANCEL_REQUESTED'))
                        OR (stage='LEASE' AND state='RECOVERING')) LIMIT 1
                    """,Long.class,id,marker.id()).isEmpty();
            if (pending)
                throw new ApiException(409,"RECOVERY_ALREADY_REQUESTED","This quarantine already has a pending verification");
            int changed=jdbc.update("UPDATE test_task SET state_version=state_version+1 WHERE id=? AND state_version=?",id,task.version());
            if (changed!=1) throw new ApiException(409,"TASK_VERSION_CONFLICT","Task state version has changed");
            events.append(id,task.attemptId(),"CONTROL","RECOVERY_REQUESTED",Map.of("quarantineEventId",marker.id(),
                    "stateVersion",task.version()+1,"idempotencyKeySha256",keyHash));
        });
        return get(id,access,"task:start");
    }

    private void supersedeWaiting(Creation input, String created) {
        var waiting = jdbc.query("""
                SELECT t.id, t.state_version FROM test_task t
                WHERE t.project_id = ? AND t.branch_name = ? AND t.status = 'QUEUED' AND t.id <> ?
                  AND NOT EXISTS (SELECT 1 FROM task_attempt a WHERE a.task_id = t.id)
                ORDER BY t.created_at, t.id FOR UPDATE
                """, (rs,n) -> new Previous(rs.getString(1),rs.getLong(2)),input.projectId(),input.branch(),created);
        for (Previous old : waiting) {
            int changed = jdbc.update("""
                    UPDATE test_task SET status='SUPERSEDED', superseded_by=?, state_version=state_version+1,
                        retention_due_at=TIMESTAMPADD(DAY,90,CURRENT_TIMESTAMP(6))
                    WHERE id=? AND state_version=? AND status='QUEUED'
                    """,created,old.id(),old.stateVersion());
            if (changed != 1) throw new IllegalStateException("Queue state changed under admission lock");
            events.append(old.id(), null, "QUEUE", "SUPERSEDED", Map.of("supersededBy",created,"stateVersion",old.stateVersion()+1));
        }
    }

    private String freeze(Creation input) {
        var project = projects.get(input.projectId());
        var version = projects.version(input.projectId(), input.projectVersion());
        var rule = rules.get(input.projectId(), input.ruleVersion());
        var selectedCases = input.cases().stream().map(ref -> {
            var selected = cases.get(input.projectId(), ref.caseId(), ref.version());
            if (!selected.projectVersion().equals(input.projectVersion()) || !selected.ruleVersion().equals(input.ruleVersion())) {
                throw ApiException.invalid("Case version is bound to a different project/rule version");
            }
            return selected;
        }).toList();
        var frozen = (tools.jackson.databind.node.ObjectNode) JsonSupport.tree(Map.of("schemaVersion", 1, "project", project,
                "projectVersion", version, "ruleVersion", rule, "cases", selectedCases));
        if (Boolean.TRUE.equals(input.searchEnabled())) frozen.put("searchEnabled", true);
        if (input.replay()!=null) {
            if (!input.replay().inputsSha256().equals(portableInputHash(frozen)))
                throw new ApiException(409,"REPLAY_INPUT_MISMATCH","Registered versions differ from the package");
            frozen.set("replay",JsonSupport.tree(input.replay()));
        }
        return JsonSupport.canonical(frozen);
    }
    public static String portableInputHash(JsonNode snapshot) {
        var version = snapshot.path("projectVersion");
        var rule = snapshot.path("ruleVersion");
        var selected = snapshot.path("cases").valueStream().map(c ->
                List.of(c.path("caseId"),c.path("version"),c.path("contentSha256"))).toList();
        var pins = List.of(snapshot.path("project").path("projectId"),version.path("version"),version.path("sourceSha"),
                version.path("openapiSha256"),rule.path("version"),rule.path("contentSha256"),selected);
        return JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(pins)));
    }

    public Task get(String id, ApiAccess access, String operation) {
        Task task = internal(id);
        access.require(task.projectId(), operation);
        return task;
    }
    public List<Event> events(String id, ApiAccess access) {
        get(id, access, "task:read");
        return eventsAfter(id, 0, Integer.MAX_VALUE);
    }
    List<Event> eventsAfter(String id, long after, int limit) {
        return jdbc.query("""
                SELECT id,task_id,attempt_id,stage,state,detail_json,created_at FROM task_event
                WHERE task_id=? AND id>? ORDER BY id LIMIT ?
                """,(rs,n) -> new Event(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getString(5),JsonSupport.tree(rs.getString(6)),rs.getTimestamp(7).toInstant().toString()),id,after,limit);
    }
    Task internal(String id) {
        if (id == null || !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) {
            throw ApiException.invalid("Invalid task ID");
        }
        var rows = jdbc.query("""
                SELECT t.id, t.project_id, t.status, t.snapshot_sha256, t.snapshot_json, t.created_at, a.id,
                       t.branch_name,t.superseded_by,t.state_version,t.parent_task_id,t.cancel_requested
                FROM test_task t LEFT JOIN task_attempt a ON a.task_id = t.id AND a.attempt_no = 0 WHERE t.id = ? AND t.retention_state='LIVE'
                """, (rs, n) -> new Task(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                JsonSupport.tree(rs.getString(5)), rs.getTimestamp(6).toInstant().toString(), rs.getString(7),
                rs.getString(8),rs.getString(9),rs.getLong(10),rs.getString(11),rs.getBoolean(12)), id);
        if (rows.isEmpty()) throw ApiException.missing("Task");
        return rows.getFirst();
    }
}
