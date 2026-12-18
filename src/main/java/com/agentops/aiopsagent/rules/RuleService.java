package com.agentops.aiopsagent.rules;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.project.ProjectService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
@Profile("api")
public class RuleService {
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    public RuleService(JdbcTemplate jdbc, ProjectService projects) { this.jdbc = jdbc; this.projects = projects; }
    public record Rule(@NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String id,
                       @NotBlank @Size(max = 4000) String statement) {}
    public record Registration(@NotBlank String version, @NotNull @AssertTrue Boolean confirmed,
                               @NotEmpty @Size(max = 200) List<@NotNull @Valid Rule> rules) {}
    public record Version(String projectId, String version, String contentSha256, String confirmedBy, JsonNode rules) {}

    public Version register(String projectId, Registration input, String clientId) {
        projects.get(projectId);
        JsonSupport.id(input.version());
        if (input.rules().stream().map(Rule::id).distinct().count() != input.rules().size()) {
            throw ApiException.invalid("Rule IDs must be unique within a version");
        }
        String json = JsonSupport.canonical(JsonSupport.tree(input.rules()));
        jdbc.update("INSERT INTO rule_version (project_id, version, rules_json, content_sha256, confirmed_by) VALUES (?, ?, ?, ?, ?)",
                projectId, input.version(), json, JsonSupport.hash(json), clientId);
        return get(projectId, input.version());
    }

    public Version get(String projectId, String version) {
        var rows = jdbc.query("""
                SELECT project_id, version, content_sha256, confirmed_by, rules_json
                FROM rule_version WHERE project_id = ? AND version = ?
                """, (rs, n) -> new Version(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                JsonSupport.tree(rs.getString(5))), JsonSupport.id(projectId), JsonSupport.id(version));
        if (rows.isEmpty()) throw ApiException.missing("Confirmed rule version");
        return rows.getFirst();
    }

    public static Set<String> ruleIds(Version version) {
        var ids = new HashSet<String>();
        version.rules().forEach(rule -> ids.add(rule.get("id").asString()));
        return ids;
    }
}
