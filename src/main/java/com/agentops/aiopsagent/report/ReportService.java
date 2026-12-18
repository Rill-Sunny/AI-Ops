package com.agentops.aiopsagent.report;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskService;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.util.List;

@Service
@Profile("api")
public class ReportService {
    record Attempt(String id, int ordinal, String state, String outcome, String failure, JsonNode execution) {}
    record Timeline(long id, String attemptId, String stage, String state, String at) {}
    record RecordedStep(int caseIndex, int stepIndex, String caseId, String stepId, String state) {}

    private final JdbcTemplate jdbc;
    private final TaskService tasks;
    private final TransactionTemplate snapshot;

    public ReportService(TaskService tasks, JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.tasks = tasks;
        this.jdbc = jdbc;
        snapshot = new TransactionTemplate(transactions.getTransactionManager());
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    JsonNode read(String id, ApiAccess access) {
        return snapshot.execute(tx -> {
            var task = tasks.get(id, access, "task:read");
            // Only public execution results enter reports. Bindings, fixture credentials and manifests stay private.
            List<Attempt> attempts = jdbc.query("""
                    SELECT a.id,a.attempt_no,p.state,p.business_result,p.failure_code,
                           JSON_EXTRACT(p.result_json,'$.execution')
                    FROM task_attempt a LEFT JOIN task_preparation p ON p.attempt_id=a.id
                    WHERE a.task_id=? ORDER BY a.attempt_no
                    """, (r,n) -> new Attempt(r.getString(1), r.getInt(2), r.getString(3), r.getString(4),
                    r.getString(5), JsonSupport.tree(r.getString(6) == null ? "{}" : r.getString(6))), id);
            var timeline = jdbc.query("""
                    SELECT id,attempt_id,stage,state,created_at FROM task_event WHERE task_id=? ORDER BY id
                    """, (r,n) -> new Timeline(r.getLong(1), r.getString(2), r.getString(3), r.getString(4),
                    r.getTimestamp(5).toInstant().toString()), id);
            var report = TaskReport.build(task, attempts, timeline);
            var measurements = TaskReport.object();
            jdbc.query("SELECT profile,report_json FROM task_performance_comparison WHERE task_id=? ORDER BY profile",
                    row -> { measurements.set(row.getString(1),JsonSupport.tree(row.getString(2))); }, id);
            if (!measurements.isEmpty()) report.set("performanceComparison",measurements);
            if ("PARTIAL".equals(report.path("publication").asString()) && task.attemptId()!=null) {
                var steps = jdbc.query("""
                        SELECT case_index,step_index,case_id,step_id,state FROM attempt_step
                        WHERE attempt_id=? ORDER BY case_index,step_index
                        """, (r,n) -> new RecordedStep(r.getInt(1),r.getInt(2),r.getString(3),r.getString(4),r.getString(5)),task.attemptId());
                report.set("recordedSteps",JsonSupport.tree(steps));
            }
            return report;
        });
    }
}
