package com.agentops.aiopsagent.task;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
public class CiEventController {
    public record Event(@NotNull @Pattern(regexp="[A-Za-z0-9_.:-]{1,128}") String eventId,
                        @NotNull @Pattern(regexp="[0-9a-f]{40}") String sourceSha,
                        @NotNull @Valid TaskService.Creation task) {}
    private final TaskService tasks;
    private final JdbcTemplate jdbc;

    private final TransactionTemplate tx;

    public CiEventController(TaskService tasks, JdbcTemplate jdbc, TransactionTemplate tx) {
        this.tasks=tasks; this.jdbc=jdbc; this.tx=tx;
    }


    @PostMapping("/api/ci/events")
    public Map<String,String> receive(@Valid @RequestBody Event event,HttpServletRequest request) {
        var access=ApiAccess.from(request);
        return tx.execute(status -> register(event,access));
    }

    private Map<String,String> register(Event event,ApiAccess access) {
        var input=event.task();
        access.require(input.projectId(),"ci:submit");
        access.require(input.projectId(),"task:write");
        if (input.branch()==null || Boolean.TRUE.equals(input.searchEnabled()) || input.replay()!=null)
            throw ApiException.invalid("CI requires a branch and fixed-rule inputs");
        String digest=JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(event)));
        jdbc.queryForObject("SELECT id FROM serial_slot WHERE id=1 FOR UPDATE",Integer.class);
        var existing=jdbc.queryForList("SELECT client_id,task_id,payload_sha FROM ci_event WHERE project_id=? AND event_id=?",
                input.projectId(),event.eventId());
        if(!existing.isEmpty()) {
            var row=existing.getFirst();
            if(!access.clientId().equals(row.get("client_id")) || !digest.equals(row.get("payload_sha")))
                throw new ApiException(409,"CI_EVENT_CONFLICT","Event identity is already bound");
            return Map.of("taskId",(String)row.get("task_id"),"eventId",event.eventId());
        }
        var task=tasks.create(input,"ci:"+JsonSupport.hash(input.projectId()+"/"+event.eventId()),access);
        if(!task.snapshot().path("projectVersion").path("sourceSha").asString("").equals(event.sourceSha()))
            throw new ApiException(409,"CI_REVISION_MISMATCH","Registered version differs from the CI event");
        jdbc.update("INSERT INTO ci_event(project_id,event_id,client_id,payload_sha,task_id) VALUES(?,?,?,?,?)",
                input.projectId(),event.eventId(),access.clientId(),digest,task.taskId());
        return Map.of("taskId",task.taskId(),"eventId",event.eventId());
    }
}
