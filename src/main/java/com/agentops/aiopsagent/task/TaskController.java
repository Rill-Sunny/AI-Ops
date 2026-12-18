package com.agentops.aiopsagent.task;

import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.util.List;
import com.agentops.aiopsagent.api.ApiException;

@RestController
@Profile("api")
@RequestMapping("/api/tasks")
public class TaskController {
    private final TaskService tasks;
    private final SerialTaskDispatcher dispatcher;
    public TaskController(TaskService tasks, SerialTaskDispatcher dispatcher) { this.tasks = tasks; this.dispatcher = dispatcher; }

    @PostMapping
    ResponseEntity<TaskService.Task> create(@Valid @RequestBody TaskService.Creation input,
            @RequestHeader("Idempotency-Key") String idempotencyKey, HttpServletRequest request) {
        var task = tasks.create(input, idempotencyKey, ApiAccess.from(request));
        return ResponseEntity.accepted().location(URI.create("/api/tasks/" + task.taskId())).body(task);
    }
    @GetMapping("/{id}")
    TaskService.Task get(@PathVariable String id, HttpServletRequest request) {
        return tasks.get(id, ApiAccess.from(request), "task:read");
    }
    @GetMapping(value="/{id}/events", produces="application/json")
    List<TaskService.Event> events(@PathVariable String id, @RequestParam(required=false) String after,
                                   @RequestParam(required=false) Integer limit, HttpServletRequest request) {
        var access = ApiAccess.from(request);
        if (after == null && limit == null) return tasks.events(id, access);
        tasks.get(id, access, "task:read");
        int size = limit == null ? 100 : limit;
        if (size < 1 || size > 500) throw ApiException.invalid("limit must be between 1 and 500");
        return tasks.eventsAfter(id, TaskEventStream.cursor(after), size);
    }
    @PostMapping("/{id}/cancel")
    ResponseEntity<TaskService.Task> cancel(@PathVariable String id, HttpServletRequest request) {
        return ResponseEntity.accepted().location(URI.create("/api/tasks/" + id)).body(tasks.cancel(id,ApiAccess.from(request)));
    }
    @PostMapping("/{id}/rerun")
    ResponseEntity<TaskService.Task> rerun(@PathVariable String id, @RequestHeader("Idempotency-Key") String key,
                                           HttpServletRequest request) {
        var task = tasks.rerun(id,key,ApiAccess.from(request));
        return ResponseEntity.accepted().location(URI.create("/api/tasks/" + task.taskId())).body(task);
    }
    @PostMapping("/{id}/recover")
    ResponseEntity<TaskService.Task> recover(@PathVariable String id, @RequestHeader("Idempotency-Key") String key,
                                             HttpServletRequest request) {
        return ResponseEntity.accepted().location(URI.create("/api/tasks/" + id)).body(tasks.recover(id,key,ApiAccess.from(request)));
    }
    @PostMapping("/{id}/start")
    ResponseEntity<TaskService.Task> start(@PathVariable String id,
            @RequestHeader(value="If-Match",required=false) String expectedVersion, HttpServletRequest request) {
        return ResponseEntity.accepted().body(dispatcher.start(id, ApiAccess.from(request), parseVersion(expectedVersion)));
    }
    static Long parseVersion(String header) {
        if (header == null) return null;
        String value = header.strip();
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
            value = value.substring(1, value.length() - 1);
        if (!value.matches("[0-9]{1,19}")) throw ApiException.invalid("If-Match must contain a state version");
        try { return Long.parseLong(value); }
        catch (NumberFormatException e) { throw ApiException.invalid("If-Match state version is out of range"); }
    }
}
