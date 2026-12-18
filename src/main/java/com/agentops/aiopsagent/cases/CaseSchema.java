package com.agentops.aiopsagent.cases;

import com.agentops.aiopsagent.api.ApiException;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import java.io.IOException;

@Component
@Profile("api")
public class CaseSchema {
    private final Schema v1;
    private final Schema v2;
    public CaseSchema() throws IOException {
        v1 = load(1);
        v2 = load(2);
    }
    private static Schema load(int version) throws IOException {
        try (var input = CaseSchema.class.getResourceAsStream("/schemas/test-case-v" + version + ".schema.json")) {
            if (input == null) throw new IOException("Bundled case schema is missing");
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(input);
        }
    }
    public void validate(JsonNode definition) {
        var errors = (definition.path("schemaVersion").asInt() == 2 ? v2 : v1).validate(definition);
        if (!errors.isEmpty()) {
            throw new ApiException(400, "INVALID_CASE", "Invalid case schema (" + errors.size() + " errors)");
        }
    }
}
