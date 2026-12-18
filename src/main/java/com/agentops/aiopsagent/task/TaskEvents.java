package com.agentops.aiopsagent.task;

import com.agentops.aiopsagent.api.JsonSupport;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import java.sql.Statement;
import java.util.Objects;

@Repository
@Profile("api")
public class TaskEvents {
    private final JdbcTemplate jdbc;

    public TaskEvents(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** The event and its state change share the caller's transaction. */
    public long append(String taskId, String attemptId, String stage, String state, Object detail) {
        String json = JsonSupport.canonical(JsonSupport.tree(detail));
        // A later ID for this task must never commit while a lower ID is still invisible.
        jdbc.queryForObject("SELECT id FROM test_task WHERE id=? FOR UPDATE", String.class, taskId);
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var stmt = connection.prepareStatement("""
                    INSERT INTO task_event(task_id,attempt_id,stage,state,detail_json) VALUES (?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            stmt.setString(1, taskId);
            stmt.setString(2, attemptId);
            stmt.setString(3, stage);
            stmt.setString(4, state);
            stmt.setString(5, json);
            return stmt;
        }, key);
        return Objects.requireNonNull(key.getKey()).longValue();
    }
}
