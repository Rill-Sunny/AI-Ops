package com.agentops.aiopsagent.runner;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class OwnedDocker {
    private final JobManifest job;
    private final PreparationStore store;
    private final BoundedProcess process;
    OwnedDocker(JobManifest job, PreparationStore store, BoundedProcess process) {
        this.job = job; this.store = store; this.process = process;
    }
    List<String> labels() { return List.of("--label", "aiops.task=" + job.taskId(), "--label", "aiops.attempt=" + job.attemptId()); }
    String container(String suffix, List<String> arguments, Map<String, String> environment) {
        String name = job.owner() + "-" + suffix;
        store.plan(job, "container", name);
        var command = new ArrayList<>(List.of("docker", "create", "--name", name));
        command.addAll(labels()); command.addAll(arguments);
        String output = process.require(command, environment, Duration.ofSeconds(60), "CONTAINER_CREATE_FAILED");
        String id = output.lines().filter(line -> line.matches("[a-f0-9]{64}")).findFirst()
                .orElseThrow(() -> new PreparationFailure("INVALID_CONTAINER_ID"));
        store.created(job, "container", name, id);
        process.require(List.of("docker", "start", id), "CONTAINER_START_FAILED");
        return id;
    }
    String network() {
        String name = job.owner() + "-network";
        store.plan(job, "network", name);
        var command = new ArrayList<>(List.of("docker", "network", "create", "--internal"));
        command.addAll(labels()); command.add(name);
        String id = process.require(command, "NETWORK_CREATE_FAILED");
        store.created(job, "network", name, id);
        return name;
    }
    String volume(String suffix) {
        String name = job.owner() + "-" + suffix;
        store.plan(job, "volume", name);
        var command = new ArrayList<>(List.of("docker", "volume", "create"));
        command.addAll(labels()); command.add(name);
        process.require(command, "VOLUME_CREATE_FAILED");
        store.created(job, "volume", name, name);
        return name;
    }
    int waitFor(String id, int seconds) {
        String code = process.require(List.of("docker", "wait", id), Map.of(), Duration.ofSeconds(seconds), "CONTAINER_WAIT_FAILED");
        return Integer.parseInt(code);
    }
    void healthy(String id, long deadline) throws InterruptedException {
        while (System.nanoTime() < deadline) {
            String health = process.require(List.of("docker", "inspect", "--format", "{{.State.Health.Status}}", id), "HEALTH_INSPECTION_FAILED");
            if (health.equals("healthy")) return;
            if (health.equals("unhealthy")) throw new PreparationFailure("DEPENDENCY_UNHEALTHY");
            Thread.sleep(Duration.ofNanos(Math.max(0, Math.min(500_000_000L, deadline - System.nanoTime()))));
        }
        process.checkTime();
        throw new PreparationFailure("DEPENDENCY_HEALTH_TIMEOUT");
    }
    void cleanup() {
        var order = Map.of("container", 0, "image", 1, "volume", 2, "network", 3);
        for (var resource : store.resources(job.attemptId()).stream().sorted(Comparator.comparingInt(r -> order.get(r.kind()))).toList()) {
            if (resource.state().equals("DELETED")) continue;
            String labels = (resource.kind().equals("container") || resource.kind().equals("image")) ? ".Config.Labels" : ".Labels";
            String identity = resource.kind().equals("volume") ? "{{.Name}}" : "{{.Id}}";
            String format = identity + " {{json " + labels + "}}";
            var inspection = process.run(List.of("docker", resource.kind(), "inspect", "--format", format, resource.name()), Map.of(), Duration.ofSeconds(20));
            if (inspection.exitCode() != 0) {
                process.require(List.of("docker", "info", "--format", "{{.ServerVersion}}"), "CLEANUP_DOCKER_UNAVAILABLE");
                if (!(inspection.output().contains("No such") || inspection.output().contains("not found"))) {
                    throw new PreparationFailure("CLEANUP_INSPECTION_FAILED");
                }
            } else {
                String[] inspected = inspection.output().trim().split(" ",2);
                if (inspected.length != 2 || inspected[0].isEmpty()) throw new PreparationFailure("CLEANUP_INSPECTION_FAILED");
                String actualId = inspected[0];
                var owner = com.agentops.aiopsagent.api.JsonSupport.tree(inspected[1]);
                if (!job.taskId().equals(owner.path("aiops.task").asString(""))
                        || !job.attemptId().equals(owner.path("aiops.attempt").asString(""))) {
                    throw new PreparationFailure("RESOURCE_OWNERSHIP_MISMATCH");
                }
                if (resource.resourceId() != null && !resource.resourceId().equals(actualId)) {
                    throw new PreparationFailure("RESOURCE_ID_MISMATCH");
                }
                var command = new ArrayList<>(List.of("docker", resource.kind(), "rm"));
                if (resource.kind().equals("container")) command.add("--force");
                if (resource.kind().equals("image")) command.add("--no-prune");
                command.add(actualId);
                process.require(command, "RESOURCE_CLEANUP_FAILED");
            }
            store.deleted(job, resource);
        }
    }
}
