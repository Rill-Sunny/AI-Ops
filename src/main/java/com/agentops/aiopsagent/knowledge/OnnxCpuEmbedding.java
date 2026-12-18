package com.agentops.aiopsagent.knowledge;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.AbstractEmbeddingModel;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/** Masked mean pooling in Java, without a second tensor runtime. */
public final class OnnxCpuEmbedding extends AbstractEmbeddingModel implements AutoCloseable {
    private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final HuggingFaceTokenizer tokenizer;

    public OnnxCpuEmbedding(Path directory) throws Exception {
        tokenizer = HuggingFaceTokenizer.newInstance(directory.resolve("tokenizer.json"),
                Map.of("truncation", "true", "maxLength", "128", "padding", "false"));
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(2);
            options.setInterOpNumThreads(1);
            session = environment.createSession(directory.resolve("model_quantized.onnx").toString(), options);
        } catch (Exception failure) {
            tokenizer.close();
            throw failure;
        }
    }

    @Override
    public float[] embed(Document document) {
        return embed(document.getText());
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        var results = new ArrayList<Embedding>();
        for (String text : request.getInstructions()) {
            results.add(new Embedding(vector(text), results.size()));
        }
        return new EmbeddingResponse(results);
    }

    private float[] vector(String text) {
        var encoding = tokenizer.encode(text);
        long[] mask = encoding.getAttentionMask();
        var inputs = new LinkedHashMap<String, OnnxTensor>();
        try {
            inputs.put("input_ids", OnnxTensor.createTensor(environment, new long[][]{encoding.getIds()}));
            inputs.put("attention_mask", OnnxTensor.createTensor(environment, new long[][]{mask}));
            if (session.getInputNames().contains("token_type_ids")) {
                inputs.put("token_type_ids", OnnxTensor.createTensor(environment, new long[][]{encoding.getTypeIds()}));
            }
            try (var output = session.run(inputs)) {
                var tokens = ((float[][][]) output.get("last_hidden_state").orElseThrow().getValue())[0];
                float[] pooled = new float[tokens[0].length];
                long count = 0;
                for (int i = 0; i < tokens.length; i++) {
                    count += mask[i];
                    for (int dimension = 0; dimension < pooled.length; dimension++) {
                        pooled[dimension] += tokens[i][dimension] * mask[i];
                    }
                }
                if (count == 0) throw new IllegalStateException("Empty token sequence");
                for (int i = 0; i < pooled.length; i++) pooled[i] /= count;
                return pooled;
            }
        } catch (ai.onnxruntime.OrtException failure) {
            throw new IllegalStateException("CPU embedding failed", failure);
        } finally {
            inputs.values().forEach(OnnxTensor::close);
        }
    }

    @Override
    public void close() throws Exception {
        try { session.close(); }
        finally { tokenizer.close(); }
    }
}
