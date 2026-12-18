package com.agentops.aiopsagent.tools.metrics;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.runner.BoundedProcess;
import com.agentops.aiopsagent.runner.ContainerHttpProbe;
import com.agentops.aiopsagent.runner.JobManifest;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskEvents;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
@Profile("api")
public class TaskMetricAccess {
    public record Binding(String client, String project, String task, String attempt) {}
    private final JdbcTemplate jdbc;
    private final TaskEvents events;
    private final TransactionTemplate tx;
    private final BoundedProcess process = new BoundedProcess();
    private final JsonMapper json = JsonMapper.builder().build();

    public TaskMetricAccess(JdbcTemplate jdbc, TaskEvents events, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.events = events;
        this.tx = tx;
    }

    public Binding binding(ApiAccess access) {
        var rows = jdbc.query("""
                SELECT t.project_id,t.id,b.attempt_id FROM metric_client_binding b
                JOIN test_task t ON t.id=b.task_id AND t.retention_state='LIVE'
                JOIN task_attempt a ON a.task_id=t.id AND a.id=b.attempt_id
                WHERE b.client_id=?
                """, (rs,n) -> new Binding(access.clientId(),rs.getString(1),rs.getString(2),rs.getString(3)),access.clientId());
        if (rows.isEmpty()) throw new ApiException(403,"MCP_UNBOUND","No registered metric scope");
        var scope = rows.getFirst();
        try {
            access.require(scope.project(),"metrics:read");
        } catch (ApiException denied) {
            audit(scope,UUID.randomUUID().toString(),"FORBIDDEN");
            throw denied;
        }
        return scope;
    }

    public String call(Binding scope, String arguments) {
        String audit = UUID.randomUUID().toString();
        var tool = new MetricTool(scope.task(), json, () -> read(scope));
        String result;
        try {
            result = tool.call(arguments, audit);
        } catch (IllegalArgumentException invalid) {
            audit(scope,audit,"INVALID_ARGUMENTS");
            throw invalid;
        } catch (IllegalStateException unavailable) {
            String reason = unavailable.getCause() instanceof ApiException denied ? denied.code() : "SOURCE_UNAVAILABLE";
            audit(scope,audit,reason);
            throw new IllegalStateException(reason);
        }
        audit(scope,audit,"OK");
        return result;
    }

    private JsonNode read(Binding scope) {
        int reserved = jdbc.update("""
                UPDATE metric_client_binding SET remaining=remaining-1
                WHERE client_id=? AND task_id=? AND attempt_id=? AND remaining>0
                """,scope.client(),scope.task(),scope.attempt());
        if (reserved != 1) throw new ApiException(403,"METRIC_BUDGET_OR_SCOPE","Metric allowance unavailable");
        var ids = jdbc.queryForList("""
                SELECT r.resource_id FROM environment_resource r JOIN task_preparation p ON p.attempt_id=r.attempt_id
                JOIN task_attempt a ON a.id=p.attempt_id JOIN test_task t ON t.id=a.task_id
                WHERE t.id=? AND t.project_id=? AND t.retention_state='LIVE' AND a.id=?
                AND p.state='READY' AND r.kind='container' AND r.state='CREATED'
                AND r.resource_name=?
                """,String.class,scope.task(),scope.project(),scope.attempt(),JobManifest.owner(scope.attempt())+"-app");
        if (ids.size()!=1 || !ids.getFirst().matches("[a-f0-9]{64}")) throw new IllegalStateException("Source unavailable");
        var id = ids.getFirst();
        var limit = Duration.ofSeconds(8);
        var labels = JsonSupport.tree(process.require(List.of("docker","inspect","--format","{{json .Config.Labels}}",id),
                Map.of(),limit,"METRIC_SCOPE_UNAVAILABLE"));
        if (!scope.task().equals(labels.path("aiops.task").asString("")) ||
                !scope.attempt().equals(labels.path("aiops.attempt").asString(""))) throw new IllegalStateException("Source scope mismatch");
        String output = process.require(List.of("docker","exec",id,"java","-cp","/runner",ContainerHttpProbe.class.getName(),
                "query-metrics"),Map.of(),limit,"METRIC_QUERY_FAILED");
        String encoded = output.lines().filter(s -> s.startsWith("AIOPS_METRIC=")).findFirst().orElseThrow();
        return JsonSupport.tree(new String(Base64.getDecoder().decode(encoded.substring(13)),StandardCharsets.UTF_8));
    }

    private void audit(Binding scope,String id,String result) {
        tx.executeWithoutResult(status -> {
            var live = jdbc.queryForList("SELECT retention_state FROM test_task WHERE id=? FOR UPDATE",String.class,scope.task());
            if (!live.equals(List.of("LIVE"))) throw new ApiException(403,"MCP_SCOPE_EXPIRED","Metric scope expired");
            events.append(scope.task(),scope.attempt(),"MCP_METRIC",result,
                    Map.of("client",scope.client(),"tool","query_metrics","auditId",id));
        });
    }
}
