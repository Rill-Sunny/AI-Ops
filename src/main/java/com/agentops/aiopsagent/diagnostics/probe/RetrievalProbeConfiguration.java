package com.agentops.aiopsagent.diagnostics.probe;

import com.agentops.aiopsagent.knowledge.LocalVectorIndex;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import com.agentops.aiopsagent.knowledge.OnnxCpuEmbedding;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile("p0-retrieval")
class RetrievalProbeConfiguration {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Bean(destroyMethod = "close")
    OnnxCpuEmbedding cpuEmbedding(Environment env) throws Exception {
        Path folder = Path.of(env.getRequiredProperty("EMBEDDING_MODEL_DIR"));
        var manifest = JSON.readTree(Files.readString(folder.resolve("manifest.json")).replace("\uFEFF", ""));
        for (var file : Map.of("model_quantized.onnx", "model", "tokenizer.json", "tokenizer").entrySet()) {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(folder.resolve(file.getKey()))));
            if (!hash.equalsIgnoreCase(manifest.path(file.getValue()).asString())) {
                throw new IllegalStateException("Embedding file checksum mismatch");
            }
        }
        return new OnnxCpuEmbedding(folder);
    }

    @Bean
    ApplicationRunner retrievalProbe(OnnxCpuEmbedding model, Environment env) {
        return args -> {
            long start = System.nanoTime();
            var input = JSON.readTree(Files.readString(Path.of(env.getRequiredProperty("RETRIEVAL_INPUT"))));
            String modelId = Files.readString(Path.of(env.getRequiredProperty("EMBEDDING_MODEL_DIR"), "manifest.json"));
            var index = new LocalVectorIndex(model, modelId, 384);
            Path path = Path.of(env.getRequiredProperty("RETRIEVAL_INDEX"));
            String mode = env.getProperty("RETRIEVAL_MODE", "build");
            if ("build".equals(mode)) {
                var documents = JSON.treeToValue(input.path("documents"), LocalVectorIndex.Document[].class);
                index.rebuild(java.util.List.of(documents));
                index.save(path);
            } else if ("restore".equals(mode)) {
                index.load(path);
            } else {
                throw new IllegalArgumentException("Unknown retrieval mode");
            }
            var outcomes = new java.util.ArrayList<Object>();
            for (var test : input.path("queries")) {
                var scope = JSON.treeToValue(test.path("scope"), LocalVectorIndex.Scope.class);
                long queryStart = System.nanoTime();
                var hits = index.search(scope, test.path("query").asString(), 3);
                String expected = test.path("expected").asString();
                boolean matched = expected.isEmpty() ? hits.isEmpty()
                        : hits.stream().anyMatch(hit -> expected.equals(hit.document().id()));
                outcomes.add(Map.of("query", test.path("query").asString(), "expected", expected, "passed", matched,
                        "hits", hits, "elapsedMs", (System.nanoTime() - queryStart) / 1_000_000.0));
                if (!matched) {
                    throw new IllegalStateException("Retrieval assertion failed: " + JSON.writeValueAsString(outcomes));
                }
            }
            System.out.println("P0_RETRIEVAL_RESULT=" + JSON.writeValueAsString(Map.of("mode", mode,
                    "dimensions", 384, "elapsedMs", (System.nanoTime() - start) / 1_000_000.0, "queries", outcomes)));
        };
    }
}
