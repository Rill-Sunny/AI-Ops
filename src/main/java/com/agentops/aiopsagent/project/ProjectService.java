package com.agentops.aiopsagent.project;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import java.net.URI;

@Service
@Profile("api")
public class ProjectService {
    private final JdbcTemplate jdbc;
    public ProjectService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Registration(@NotBlank String projectId, @NotBlank @Size(max = 120) String name,
                               @NotBlank @Size(max = 1024) String repositoryUri) {}
    public record VersionRegistration(@NotBlank String version,
                                      @NotNull @Pattern(regexp = "[a-f0-9]{40}") String sourceSha,
                                      @NotNull JsonNode openapi) {}
    public record Project(String projectId, String name, String repositoryUri) {}
    public record Version(String projectId, String version, String sourceSha, String openapiSha256, JsonNode openapi) {}

    public Project register(Registration input) {
        JsonSupport.id(input.projectId());
        validateRepository(input.repositoryUri());
        jdbc.update("INSERT INTO project (id, name, repository_uri) VALUES (?, ?, ?)",
                input.projectId(), input.name(), input.repositoryUri());
        return get(input.projectId());
    }

    public static void validateRepository(String value) {
        try {
            URI uri = URI.create(value);
            boolean https = "https".equals(uri.getScheme()) && uri.getHost() != null;
            boolean file = "file".equals(uri.getScheme()) && uri.getHost() == null
                    && uri.getPath() != null && uri.getPath().startsWith("/");
            if (!(https || file) || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                throw ApiException.invalid("repositoryUri must be an absolute local file URI or credential-free HTTPS URI");
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("Invalid repositoryUri");
        }
    }

    public Project get(String id) {
        var rows = jdbc.query("SELECT id, name, repository_uri FROM project WHERE id = ?",
                (rs, n) -> new Project(rs.getString(1), rs.getString(2), rs.getString(3)), JsonSupport.id(id));
        if (rows.isEmpty()) throw ApiException.missing("Project");
        return rows.getFirst();
    }

    public Version registerVersion(String projectId, VersionRegistration input) {
        get(projectId);
        JsonSupport.id(input.version());
        JsonNode api = input.openapi();
        if (!api.isObject() || !api.path("openapi").isString()
                || !api.path("openapi").asString().matches("3\\.[01]\\.[0-9]+")
                || !api.path("info").isObject() || !api.path("paths").isObject()
                || !api.path("info").path("title").isString() || !api.path("info").path("version").isString()) {
            throw ApiException.invalid("openapi must contain an OpenAPI 3.0/3.1 version, info.title, info.version and paths");
        }
        String json = JsonSupport.canonical(api);
        if (json.length() > 1_000_000) throw ApiException.invalid("OpenAPI document is too large");
        jdbc.update("""
                INSERT INTO project_version (project_id, version, source_sha, openapi_sha256, openapi_json)
                VALUES (?, ?, ?, ?, ?)
                """, projectId, input.version(), input.sourceSha(), JsonSupport.hash(json), json);
        return version(projectId, input.version());
    }

    public Version version(String projectId, String version) {
        var rows = jdbc.query("""
                SELECT project_id, version, source_sha, openapi_sha256, openapi_json
                FROM project_version WHERE project_id = ? AND version = ?
                """, (rs, n) -> new Version(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                JsonSupport.tree(rs.getString(5))), JsonSupport.id(projectId), JsonSupport.id(version));
        if (rows.isEmpty()) throw ApiException.missing("Project version");
        return rows.getFirst();
    }
}
