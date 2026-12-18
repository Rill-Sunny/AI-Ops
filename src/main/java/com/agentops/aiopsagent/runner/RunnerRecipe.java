package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.task.TaskService;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public record RunnerRecipe(int version, String id, Map<String, String> repositories,
        String builderImage, String runtimeImage, String mysqlImage, String redisImage, String rabbitImage,
        int buildTimeoutSeconds, int healthTimeoutSeconds, int integrationTimeoutSeconds) {
    public static RunnerRecipe load(Path path) throws IOException {
        var mapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        String json = Files.readString(path);
        var recipe = mapper.readValue(json.startsWith("\uFEFF") ? json.substring(1) : json, RunnerRecipe.class);
        if (recipe.version != 1 || !"las-maven-java23-v1".equals(recipe.id) || recipe.repositories == null
                || recipe.repositories.isEmpty()) throw new IllegalArgumentException("Unsupported runner recipe");
        for (String image : List.of(recipe.builderImage, recipe.runtimeImage, recipe.mysqlImage, recipe.redisImage, recipe.rabbitImage)) {
            if (!image.matches("(?:[A-Za-z0-9./:_-]+@)?sha256:[a-f0-9]{64}")) throw new IllegalArgumentException("Images must be pinned by digest");
        }
        for (int seconds : new int[]{recipe.buildTimeoutSeconds, recipe.healthTimeoutSeconds, recipe.integrationTimeoutSeconds}) {
            if (seconds < 1 || seconds > 900) throw new IllegalArgumentException("Recipe time limit out of range");
        }
        return recipe;
    }
    public Path repository(TaskService.Task task) {
        String allowed = repositories.get(task.projectId());
        if (allowed == null) throw new ApiException(422, "RECIPE_NOT_REGISTERED", "No runner recipe registered for this project");
        try {
            Path expected = Path.of(allowed).toRealPath();
            var registered = URI.create(task.snapshot().path("project").path("repositoryUri").asString());
            if (!"file".equals(registered.getScheme()) || !expected.equals(Path.of(registered).toRealPath())) {
                throw new ApiException(422, "REPOSITORY_NOT_ALLOWED", "Repository does not match the operator-owned recipe");
            }
            return expected;
        } catch (IOException | IllegalArgumentException e) {
            throw new ApiException(422, "REPOSITORY_NOT_ALLOWED", "Registered repository is unavailable");
        }
    }
    public String digest() { return JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(this))); }
}
