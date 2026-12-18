package com.agentops.aiopsagent.runner;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Only trusted Java call sites construct argument arrays. No host shell is used. */
public final class BoundedProcess {
    public record Result(int exitCode, String output) {}
    private final long deadline;
    private final Runnable fence;
    public BoundedProcess() { this(null, () -> {}); }
    BoundedProcess(Instant cutoff) { this(cutoff, () -> {}); }
    BoundedProcess(Instant cutoff, Runnable fence) {
        this.fence = fence;
        deadline = cutoff == null ? Long.MAX_VALUE :
                System.nanoTime() + Math.max(0, Duration.between(Instant.now(), cutoff).toNanos());
    }
    BoundedProcess withoutDeadline() { return new BoundedProcess(null, fence); }
    void checkLease() { fence.run(); }
    long deadlineFor(Duration duration) {
        return Math.min(deadline, System.nanoTime() + duration.toNanos());
    }
    boolean expired() { return deadline != Long.MAX_VALUE && System.nanoTime() >= deadline; }
    void checkTime() {
        if (expired()) throw new PreparationFailure("REPRODUCTION_DEADLINE");
    }
    public Result run(List<String> command, Map<String, String> environment, Duration timeout) {
        if (!Set.of("docker", "git").contains(command.getFirst())) throw new IllegalArgumentException("Unsupported executable");
        checkTime();
        Process process = null;
        try {
            var builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().clear();
            System.getenv().forEach((key, value) -> {
                if (Set.of("PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "USERPROFILE", "LOCALAPPDATA", "PROGRAMDATA")
                        .contains(key.toUpperCase(java.util.Locale.ROOT))) builder.environment().put(key, value);
            });
            builder.environment().putAll(environment);
            checkLease();
            process = builder.start();
            var captured = new ByteArrayOutputStream();
            var input = process.getInputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (input) {
                    byte[] buffer = new byte[8192];
                    for (int count; (count = input.read(buffer)) >= 0;) {
                        int retained = Math.min(count, Math.max(0, 2_000_000 - captured.size()));
                        captured.write(buffer, 0, retained);
                    }
                } catch (java.io.IOException ignored) { }
            });
            long end = deadlineFor(timeout);
            // A worker may lose ownership during a long build or wait.
            while (!process.waitFor(Math.clamp(end - System.nanoTime(), 0L, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS)) {
                checkLease();
                checkTime();
                if (System.nanoTime() >= end) throw new PreparationFailure("COMMAND_TIMEOUT");
            }
            reader.join(Duration.ofNanos(Math.max(1, deadlineFor(Duration.ofSeconds(5)) - System.nanoTime())));
            checkTime();
            checkLease();
            if (reader.isAlive()) throw new PreparationFailure("COMMAND_OUTPUT_TIMEOUT");
            return new Result(process.exitValue(), captured.toString(StandardCharsets.UTF_8));
        } catch (RuntimeException e) { throw e; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new PreparationFailure("WORKER_INTERRUPTED"); }
        catch (Exception e) { throw new PreparationFailure("COMMAND_FAILED"); }
        finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
    public String require(List<String> command, Map<String, String> environment, Duration timeout, String failure) {
        var result = run(command, environment, timeout);
        if (result.exitCode() != 0) throw new PreparationFailure(failure);
        return result.output().trim();
    }
    public String require(List<String> command, String failure) {
        return require(command, Map.of(), Duration.ofSeconds(60), failure);
    }
}
