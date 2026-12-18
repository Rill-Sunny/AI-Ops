package com.agentops.aiopsagent.tools.metrics;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
public class MetricGrantController {
    public record Grant(@Min(1) @Max(1000) int calls) {}
    private final TaskService tasks;
    private final JdbcTemplate jdbc;

    private final TransactionTemplate tx;
    public MetricGrantController(TaskService tasks, JdbcTemplate jdbc, TransactionTemplate tx) {
        this.tasks=tasks; this.jdbc=jdbc; this.tx=tx;
    }


    @PostMapping("/api/tasks/{id}/metric-clients")
    public ResponseEntity<?> grant(@PathVariable String id,@Valid @RequestBody Grant grant,HttpServletRequest request) {
        return tx.execute(status -> create(id,grant,ApiAccess.from(request)));
    }

    private ResponseEntity<?> create(String id,Grant grant,ApiAccess access) {
        var task=tasks.get(id,access,"metrics:bind");
        if(task.attemptId()==null || !List.of("PREPARED","PREPARING").contains(task.status()))
            throw new ApiException(409,"NO_ACTIVE_ATTEMPT","Start the task before creating its metric client");
        byte[] secret=new byte[32];
        new SecureRandom().nextBytes(secret);
        String key=Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        String client="metric-"+UUID.randomUUID();
        jdbc.update("INSERT INTO api_client(id,key_sha256,projects_json,operations_json) VALUES(?,?,?,?)",
                client,JsonSupport.hash(key),JsonSupport.tree(List.of(task.projectId())).toString(),"[\"metrics:read\"]");
        jdbc.update("INSERT INTO metric_client_binding(client_id,task_id,attempt_id,remaining) VALUES(?,?,?,?)",
                client,id,task.attemptId(),grant.calls());
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(Map.of("clientId",client,"apiKey",key,
                "taskId",id,"attemptId",task.attemptId(),"calls",grant.calls()));
    }
}
