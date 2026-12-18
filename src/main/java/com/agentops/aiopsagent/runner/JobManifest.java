package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.task.TaskService;
import com.agentops.aiopsagent.api.JsonSupport;
import tools.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

public record JobManifest(int version, String taskId, String attemptId, String projectId,
        String repository, String sourceSha, String openapiSha256, String ruleVersion,
        String snapshotSha256, String recipeSha256, RunnerRecipe recipe, JsonNode snapshot, Map<String, String> recipeArtifacts,
        String dataSeed, Long fixtureEpochSeconds) {
    public JobManifest(int version, String taskId, String attemptId, String projectId, String repository,
                       String sourceSha, String openapiSha256, String ruleVersion, String snapshotSha256,
                       String recipeSha256, RunnerRecipe recipe, JsonNode snapshot, Map<String,String> recipeArtifacts) {
        this(version,taskId,attemptId,projectId,repository,sourceSha,openapiSha256,ruleVersion,snapshotSha256,
                recipeSha256,recipe,snapshot,recipeArtifacts,attemptId,Instant.now().getEpochSecond());
    }

    public static JobManifest from(TaskService.Task task, RunnerRecipe recipe, Path repository) {
        var pins = task.snapshot().path("replay");
        checkRuntime(pins, recipe);
        return new JobManifest(2, task.taskId(), task.attemptId(), task.projectId(), repository.toString(),
                task.snapshot().path("projectVersion").path("sourceSha").asString(),
                task.snapshot().path("projectVersion").path("openapiSha256").asString(),
                task.snapshot().path("ruleVersion").path("version").asString(), task.snapshotSha256(),
                recipe.digest(), recipe, task.snapshot(), runtimeArtifacts(),pins.path("dataSeed").asString(task.attemptId()),
                pins.path("fixtureEpochSeconds").asLong(Instant.now().getEpochSecond()));
    }
    static JsonNode portableRecipe(RunnerRecipe recipe) {
        var json = (tools.jackson.databind.node.ObjectNode) JsonSupport.tree(recipe);
        json.remove("repositories");
        return json;
    }
    static String runtimeHash(RunnerRecipe recipe,Map<String,String> artifacts) {
        return JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(Map.of("recipe",portableRecipe(recipe),"files",artifacts))));
    }
    static void checkRuntime(JsonNode pins, RunnerRecipe recipe) {
        if (!pins.isMissingNode() && !runtimeHash(recipe,runtimeArtifacts()).equals(pins.path("runtimeSha256").asString("")))
            throw new com.agentops.aiopsagent.api.ApiException(409,"REPLAY_RUNTIME_MISMATCH","The runner images, limits or tools differ from the package");
    }

    public JobManifest forAttempt(String childId) {
        if (!UUID.fromString(childId).toString().equals(childId) || childId.equals(attemptId)
                || !snapshot.path("replay").path("dataSeed").asString(attemptId).equals(dataSeed) || fixtureEpochSeconds == null)
            throw new IllegalArgumentException("Invalid reproduction parent, seed or child ID");
        return new JobManifest(version,taskId,childId,projectId,repository,sourceSha,openapiSha256,ruleVersion,
                snapshotSha256,recipeSha256,recipe,snapshot,recipeArtifacts,dataSeed,fixtureEpochSeconds);
    }

    static boolean needsPaidFixture(JsonNode snapshot) {
        if (snapshot == null) return false;
        for (var entry : snapshot.path("cases"))
            for (var step : entry.path("definition").path("steps"))
                if (com.agentops.aiopsagent.execution.TicketCase.needsFixture(step.has("step") ? step.path("step") : step)) return true;
        return false;
    }

    public String seedSha256() {
        if (needsPaidFixture(snapshot)) return JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(Map.of(
                "seed",dataSeed,"fixtureEpochSeconds",fixtureEpochSeconds,"setup","las-free-and-paid-v1",
                "paidSql",resourceHash("/runner/paid-session.sql")))));
        return JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(Map.of("seed", dataSeed,
                "fixtureEpochSeconds",fixtureEpochSeconds,"fixture","las-register-login-and-free-session-v1",
                "capacity",1,"activityOpenDays",-1,"activityCloseDays",1,"sessionStartDays",2,"sessionEndDays",3))));
    }

    static Map<String,String> runtimeArtifacts() {
        return Map.of("build.sh",resourceHash("/runner/build.sh"), "Dockerfile",resourceHash("/runner/Dockerfile"),
                "las-operations.txt",resourceHash("/runner/las-operations.txt"),"paid-session.sql",resourceHash("/runner/paid-session.sql"),
                "ReservationFixture.class",resourceHash("/com/agentops/aiopsagent/runner/ReservationFixture.class"),
                "ContainerHttpProbe.class",resourceHash("/com/agentops/aiopsagent/runner/ContainerHttpProbe.class"));
    }
    private static String resourceHash(String resource) {
        try (var input = JobManifest.class.getResourceAsStream(resource)) {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()));
        } catch (java.io.IOException | java.security.GeneralSecurityException e) { throw new IllegalStateException("Runner recipe resource unavailable", e); }
    }
    public String owner() { return owner(attemptId); }
    public static String owner(String attemptId) { return "aiops-p1-" + attemptId.replace("-", ""); }
}
