package com.agentops.aiopsagent.cases;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.project.ProjectService;
import com.agentops.aiopsagent.rules.RuleService;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
@Profile("api")
public class CaseService {
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final RuleService rules;
    private final CaseSchema schema;
    public CaseService(JdbcTemplate jdbc, ProjectService projects, RuleService rules, CaseSchema schema) {
        this.jdbc = jdbc; this.projects = projects; this.rules = rules; this.schema = schema;
    }
    public record Registration(@NotBlank String version, @NotBlank String projectVersion,
                               @NotBlank String ruleVersion, @NotNull JsonNode definition) {}
    public record Version(String projectId, String caseId, String version, String projectVersion,
                          String ruleVersion, String contentSha256, JsonNode definition) {}

    public Version register(String projectId, Registration input) {
        JsonSupport.id(input.version());
        var project = projects.version(projectId, input.projectVersion());
        var rule = rules.get(projectId, input.ruleVersion());
        JsonNode definition = input.definition();
        schema.validate(definition);
        com.agentops.aiopsagent.execution.ExecutionPolicy.validateCredentials(definition);
        if (definition.path("schemaVersion").asInt() == 2) {
            com.agentops.aiopsagent.execution.ExecutionPolicy.validate(definition, project.openapi());
        }
        if (!projectId.equals(definition.get("projectId").asString())
                || !project.sourceSha().equals(definition.get("revision").asString())) {
            throw ApiException.invalid("Case project/revision must match the registered project version");
        }
        var validRules = RuleService.ruleIds(rule);
        for (var ref : definition.get("ruleRefs")) {
            if (!validRules.contains(ref.asString())) throw ApiException.invalid("Case references an unregistered rule");
        }
        String id = definition.get("caseId").asString();
        String json = JsonSupport.canonical(definition);
        if (json.length() > 100_000) throw ApiException.invalid("Case document is too large");
        jdbc.update("""
                INSERT INTO test_case_version
                (project_id, case_id, version, project_version, rule_version, definition_json, content_sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, projectId, id, input.version(), input.projectVersion(), input.ruleVersion(), json, JsonSupport.hash(json));
        return get(projectId, id, input.version());
    }

    public Version get(String projectId, String caseId, String version) {
        var rows = jdbc.query("""
                SELECT project_id, case_id, version, project_version, rule_version, content_sha256, definition_json
                FROM test_case_version WHERE project_id = ? AND case_id = ? AND version = ?
                """, (rs, n) -> new Version(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), JsonSupport.tree(rs.getString(7))),
                JsonSupport.id(projectId), JsonSupport.id(caseId), JsonSupport.id(version));
        if (rows.isEmpty()) throw ApiException.missing("Case version");
        return rows.getFirst();
    }
}
