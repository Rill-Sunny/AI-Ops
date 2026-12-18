package com.agentops.aiopsagent.knowledge;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.SemanticSummary;
import org.springframework.ai.embedding.EmbeddingModel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** One verified corpus and one on-disk vector generation for a single task attempt. */
public final class KnowledgeIndex {
    public static final class IndexMismatch extends IOException {
        IndexMismatch(Throwable cause) { super("Index generation mismatch", cause); }
    }
    public enum Kind { SOURCE, API, RULE, DESIGN, HISTORY }
    public record Chunk(String id, Kind kind, String source, int fromLine, int toLine, String text, SemanticSummary summary) {}
    public record Request(LocalVectorIndex.Scope scope, List<Chunk> chunks, String query) {}
    public record Match(String chunkId, double score) {}
    public record Result(String mode, String generation, List<Match> matches) {}
    public static final String CHUNKER = "allowlisted-lines-320-v1";
    public static final String MODEL_REVISION = "2c4055b12046f11709e9df2c122e59ffbdc2f900";
    public static final String MODEL_SHA = "66fc00f5f29afcaff34092e1bdd20008ca3918265a82fb9695a551e510cc4ebc";
    public static final String TOKENIZER_SHA = "b60b6b43406a48bf3638526314f3d232d97058bc93472ff2de930d43686fa441";

    public static String generation(Request request) {
        return JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(List.of(CHUNKER, MODEL_REVISION,
                MODEL_SHA, TOKENIZER_SHA, request.scope(), request.chunks()))));
    }

    public static Result retrieve(Request request, Path snapshot, EmbeddingModel model, int dimensions) throws IOException {
        var scope = request.scope();
        if (scope.taskId() == null || scope.attemptId() == null || scope.project() == null || scope.revision() == null
                || scope.rulesVersion() == null || request.chunks().size() > 1000)
            throw new IllegalArgumentException("Invalid task corpus");
        var chunks = new LinkedHashMap<String,Chunk>();
        var documents = new ArrayList<LocalVectorIndex.Document>();
        for (Chunk chunk : request.chunks()) {
            if (chunks.put(chunk.id(),chunk) != null) throw new IllegalArgumentException("Repeated chunk");
            documents.add(new LocalVectorIndex.Document(chunk.id(), scope, chunk.source(), chunk.text()));
        }
        String generation = generation(request);
        var index = new LocalVectorIndex(model, MODEL_REVISION + "/" + generation, dimensions, CHUNKER);
        boolean restored = Files.exists(snapshot);
        if (restored) {
            try {
                index.load(snapshot);
                if (!index.containsExactly(documents)) throw new IllegalArgumentException("Corpus generation mismatch");
            } catch (IOException | RuntimeException failure) { throw new IndexMismatch(failure); }
        } else {
            index.rebuild(documents);
            index.save(snapshot);
        }
        var matches = new ArrayList<Match>();
        var best = index.bestByKind(scope, request.query(), doc -> chunks.get(doc.id()).kind());
        for (Kind kind : Kind.values()) {
            var hit = best.get(kind);
            if (hit != null) matches.add(new Match(hit.document().id(), hit.score()));
        }
        return new Result(restored ? "RESTORE" : "BUILD", generation, List.copyOf(matches));
    }
    private KnowledgeIndex() {}
}
