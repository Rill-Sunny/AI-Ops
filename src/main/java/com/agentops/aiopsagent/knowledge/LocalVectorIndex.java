package com.agentops.aiopsagent.knowledge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.ai.embedding.EmbeddingModel;
import tools.jackson.databind.json.JsonMapper;

/** Versioned local snapshots. Each query filters the eligible documents before scoring. */
public final class LocalVectorIndex {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public record Scope(String project, String revision, String rulesVersion, String taskId, String attemptId) {
        public Scope(String project, String revision, String rulesVersion) { this(project, revision, rulesVersion, null, null); }
    }
    public record Document(String id, Scope scope, String source, String text) {}
    public record Entry(Document document, float[] vector) {}
    public record Hit(Document document, double score) {}
    public record Snapshot(int format, String model, int dimensions, String chunker, List<Entry> entries) {}
    private final EmbeddingModel embedding;
    private final String model;
    private final int dimensions;
    private final String chunker;
    private List<Entry> entries = List.of();

    public LocalVectorIndex(EmbeddingModel embedding, String model, int dimensions) {
        this(embedding, model, dimensions, "explicit-excerpts-v1");
    }

    public LocalVectorIndex(EmbeddingModel embedding, String model, int dimensions, String chunker) {
        this.embedding = embedding;
        this.model = model;
        this.dimensions = dimensions;
        this.chunker = chunker;
    }

    public void rebuild(List<Document> documents) {
        var next = new ArrayList<Entry>();
        var ids = new java.util.HashSet<String>();
        for (var document : documents) {
            if (document.id() == null || !ids.add(document.id()) || document.scope() == null
                    || document.source() == null || document.text() == null || document.text().isBlank()) {
                throw new IllegalArgumentException("Invalid or duplicate document");
            }
            float[] vector = embedding.embed(document.text());
            validate(vector);
            next.add(new Entry(document, vector));
        }
        entries = List.copyOf(next);
    }

    public List<Hit> search(Scope scope, String query, int limit) {
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Invalid result limit");
        return ranked(scope,query).limit(limit).toList();
    }

    /** Use the same query vector and tie-breaker for every material kind. */
    public <K> Map<K,Hit> bestByKind(Scope scope, String query, Function<Document,K> kind) {
        var best = new LinkedHashMap<K,Hit>();
        ranked(scope,query).forEach(hit -> best.putIfAbsent(kind.apply(hit.document()),hit));
        return best;
    }

    private Stream<Hit> ranked(Scope scope, String query) {
        if (scope == null || query == null || query.isBlank() || query.length() > 1000) {
            throw new IllegalArgumentException("Invalid query");
        }
        float[] vector = embedding.embed(query);
        validate(vector);
        return entries.stream().filter(entry -> scope.equals(entry.document().scope()))
                .map(entry -> new Hit(entry.document(), cosine(vector, entry.vector())))
                .sorted(Comparator.comparingDouble(Hit::score).reversed().thenComparing(hit -> hit.document().id()));
    }

    public boolean containsExactly(List<Document> documents) {
        return entries.stream().map(Entry::document).toList().equals(documents);
    }

    public void save(Path destination) throws IOException {
        Path absolute = destination.toAbsolutePath();
        Files.createDirectories(absolute.getParent());
        Path temp = Files.createTempFile(absolute.getParent(), "index-", ".tmp");
        try {
            Files.writeString(temp, JSON.writeValueAsString(new Snapshot(1, model, dimensions, chunker, entries)));
            Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public void load(Path path) throws IOException {
        if (Files.size(path) > 20_000_000) {
            throw new IOException("Index exceeds P0 size limit");
        }
        var snapshot = JSON.readValue(Files.readString(path), Snapshot.class);
        if (snapshot.format() != 1 || !model.equals(snapshot.model()) || snapshot.dimensions() != dimensions
                || !chunker.equals(snapshot.chunker()) || snapshot.entries() == null) {
            throw new IllegalArgumentException("Index version mismatch; rebuild required");
        }
        var ids = new java.util.HashSet<String>();
        for (var entry : snapshot.entries()) {
            if (entry.document() == null || entry.document().scope() == null
                    || entry.document().text() == null || entry.document().text().isBlank()
                    || entry.document().source() == null || entry.document().id() == null
                    || !ids.add(entry.document().id())) {
                throw new IllegalArgumentException("Invalid index document");
            }
            validate(entry.vector());
        }
        entries = List.copyOf(snapshot.entries());
    }

    private void validate(float[] vector) {
        if (vector == null || vector.length != dimensions) {
            throw new IllegalArgumentException("Embedding dimension mismatch");
        }
        double norm = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("Nonfinite embedding");
            }
            norm += value * (double) value;
        }
        if (norm == 0) {
            throw new IllegalArgumentException("Empty embedding");
        }
    }

    private static double cosine(float[] left, float[] right) {
        double dot = 0, a = 0, b = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * (double) right[i];
            a += left[i] * (double) left[i];
            b += right[i] * (double) right[i];
        }
        return dot / Math.sqrt(a * b);
    }
}
