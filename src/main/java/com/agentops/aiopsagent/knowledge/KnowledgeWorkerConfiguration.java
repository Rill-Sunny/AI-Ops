package com.agentops.aiopsagent.knowledge;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Offline Java 21 process. Its only writable mount is this task attempt's knowledge directory. */
@Configuration(proxyBeanMethods = false)
@Profile("task-knowledge-worker")
class KnowledgeWorkerConfiguration {
    @Bean ApplicationRunner retrieveTaskKnowledge() {
        return args -> {
            Path data = Path.of("/data"), model = Path.of("/models");
            verify(model.resolve("model_quantized.onnx"), KnowledgeIndex.MODEL_SHA);
            verify(model.resolve("tokenizer.json"), KnowledgeIndex.TOKENIZER_SHA);
            var json = JsonMapper.builder().build();
            var request = json.readValue(Files.readString(data.resolve("request.json")), KnowledgeIndex.Request.class);
            try (var embedding = new OnnxCpuEmbedding(model)) {
                var result = KnowledgeIndex.retrieve(request, data.resolve("index.json"), embedding, 384);
                System.out.println("AIOPS_KNOWLEDGE=" + json.writeValueAsString(result));
            } catch (KnowledgeIndex.IndexMismatch mismatch) {
                System.out.println("AIOPS_KNOWLEDGE_STATUS=VERSION_MISMATCH");
            }
        };
    }

    private static void verify(Path file, String expected) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(Files.newInputStream(file),digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) throw new IllegalStateException("CPU model checksum mismatch");
    }
}
