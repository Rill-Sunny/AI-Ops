package com.agentops.aiopsagent.task;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@Profile("api")
@RequestMapping("/api/tasks")
public class TaskEventStream {
    private final TaskService tasks;
    private final Semaphore subscriptions = new Semaphore(64);

    public TaskEventStream(TaskService tasks) { this.tasks = tasks; }

    @GetMapping(value="/{id}/events", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter subscribe(@PathVariable String id, @RequestParam(required=false) String after,
                         @RequestHeader(value="Last-Event-ID", required=false) String lastId,
                         HttpServletRequest request, HttpServletResponse response) {
        tasks.get(id, ApiAccess.from(request), "task:read");
        long cursor = cursor(lastId == null || lastId.isEmpty() ? after : lastId);
        if (!subscriptions.tryAcquire()) throw new ApiException(429, "STREAM_LIMIT", "Retry this subscription later");
        var stream = new SseEmitter(65_000L);
        var closed = new AtomicBoolean();
        stream.onCompletion(() -> closed.set(true));
        stream.onError(error -> closed.set(true));
        stream.onTimeout(() -> closed.set(true));
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        Thread.startVirtualThread(() -> deliver(id, cursor, stream, closed));
        return stream;
    }

    static long cursor(String value) {
        if (value == null) return 0;
        if (value.matches("[0-9]{1,19}")) {
            try { return Long.parseLong(value); }
            catch (NumberFormatException tooLarge) { /* report the same invalid cursor */ }
        }
        throw ApiException.invalid("Event cursor must be a nonnegative 64-bit integer");
    }

    private void deliver(String id, long cursor, SseEmitter stream, AtomicBoolean closed) {
        long end = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        long nextHeartbeat = System.nanoTime();
        try {
            while (!closed.get() && System.nanoTime() < end) {
                var page = tasks.eventsAfter(id, cursor, 100);
                for (var event : page) {
                    if (closed.get()) return;
                    stream.send(SseEmitter.event().id(Long.toString(event.id())).name("progress")
                            .data(event, MediaType.APPLICATION_JSON));
                    cursor = event.id();
                }
                if (page.size() == 100) continue;
                if (System.nanoTime() >= nextHeartbeat) {
                    stream.send(SseEmitter.event().comment("heartbeat"));
                    nextHeartbeat = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                }
                Thread.sleep(500);
            }
            if (!closed.get()) stream.complete();
        } catch (IOException disconnected) {
            // The servlet container owns disconnect notification. This reader owns no task or lease.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            stream.complete();
        } catch (RuntimeException failure) {
            stream.completeWithError(failure);
        } finally {
            subscriptions.release();
        }
    }
}
