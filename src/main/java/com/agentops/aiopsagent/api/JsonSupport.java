package com.agentops.aiopsagent.api;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;

public final class JsonSupport {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private JsonSupport() {}

    public static JsonNode tree(String value) { return MAPPER.readTree(value); }
    public static JsonNode tree(Object value) { return MAPPER.valueToTree(value); }

    // Object key order is immaterial; array order is part of the registered contract.
    public static String canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            value.properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
            var result = MAPPER.createObjectNode();
            sorted.forEach((key, node) -> result.set(key, tree(canonical(node))));
            return result.toString();
        }
        if (value.isArray()) {
            var result = MAPPER.createArrayNode();
            value.forEach(node -> result.add(tree(canonical(node))));
            return result.toString();
        }
        return value.toString();
    }

    public static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiException.invalid("Identifiers must contain 1-64 letters, digits, underscores or hyphens");
        }
        return value;
    }
}
