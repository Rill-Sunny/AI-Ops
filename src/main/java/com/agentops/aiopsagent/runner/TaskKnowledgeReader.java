package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.investigation.InvestigationEvidence.Finding;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.Quality;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.Reader;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.Signal;
import com.agentops.aiopsagent.knowledge.KnowledgeIndex;
import com.agentops.aiopsagent.knowledge.KnowledgeIndex.*;
import org.springframework.boot.system.ApplicationHome;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Runs the verified local model without mounting the repository or passing provider credentials. */
final class TaskKnowledgeReader implements Reader {
    private static final String IMAGE = "eclipse-temurin:21-jre@sha256:d77e090ae1f6970c047b443c6f0a6c1358b0426d44432bb5a7753408cd43de0d";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JobManifest job;
    private final Path source, archive;
    private final BoundedProcess process;

    TaskKnowledgeReader(JobManifest job, Path sourceTree, Path archive, BoundedProcess process) {
        this.job = job; this.source = sourceTree; this.archive = archive; this.process = process;
    }

    @Override public synchronized List<Finding> read(String tool, int caseIndex, Duration remaining) {
        if (!"retrieve_knowledge".equals(tool) || caseIndex < 0 || caseIndex >= job.snapshot().path("cases").size())
            throw new IllegalArgumentException("Unregistered knowledge query");
        long deadline = System.nanoTime() + Math.min(remaining.toNanos(), Duration.ofSeconds(180).toNanos());
        Instant start = Instant.now();
        String reference = "evidence/"+caseIndex+"-retrieve_knowledge-"+UUID.randomUUID()+".json";
        var findings = new ArrayList<Finding>();
        var items = new ArrayList<Map<String,Object>>();
        String mode = "UNAVAILABLE";
        try {
            Request request = TaskKnowledgeCorpus.load(job,readPinnedSource(deadline),caseIndex);
            if (request.chunks().isEmpty()) throw new PreparationFailure("NO_REGISTERED_MATERIAL");
            Path data = folder("knowledge");
            localFile(data,"index.json");
            localFile(data,"request.json");
            RunnerFiles.json(data.resolve("request.json"),request);
            Result result = runWorker(data,deadline);
            if (!KnowledgeIndex.generation(request).equals(result.generation())
                    || !Set.of("BUILD","RESTORE").contains(result.mode()) || result.matches().size()>Kind.values().length)
                throw new PreparationFailure("VERSION_MISMATCH");
            var lookup = new HashMap<String,Chunk>();
            request.chunks().forEach(c -> lookup.put(c.id(),c));
            var seen = EnumSet.noneOf(Kind.class);
            for (Match match : result.matches()) {
                Chunk hit = lookup.get(match.chunkId());
                if (hit == null || !seen.add(hit.kind()) || !Double.isFinite(match.score()) || Math.abs(match.score()) > 1.000001)
                    throw new PreparationFailure("INVALID_RETRIEVAL_RESULT");
                Signal signal = Signal.valueOf("KNOWLEDGE_"+hit.kind().name());
                findings.add(Finding.knowledge(signal,reference+"#/items/"+items.size(),start,Instant.now(),hit.summary()));
                items.add(Map.of("signal",signal,"quality",Quality.CONTEXT,"measurement",Map.of(
                        "kind",hit.kind(),"summary",hit.summary(),"source",hit.source(),"text",hit.text(),"chunkId",hit.id(),
                        "score",match.score(),"fromLine",hit.fromLine(),"toLine",hit.toLine(),"scope",request.scope(),
                        "generation",result.generation())));
            }
            if (items.isEmpty()) throw new PreparationFailure("NO_KNOWLEDGE_MATCH");
            mode = result.mode();
        } catch (IOException | RuntimeException failure) {
            findings.clear(); items.clear();
            String reason = failure instanceof PreparationFailure known ? known.code()
                    : failure instanceof IllegalArgumentException ? "VERSION_MISMATCH" : "KNOWLEDGE_UNAVAILABLE";
            findings.add(new Finding(Signal.SOURCE_UNAVAILABLE,Quality.UNAVAILABLE,reference+"#/items/0",start,Instant.now()));
            items.add(Map.of("signal",Signal.SOURCE_UNAVAILABLE,"quality",Quality.UNAVAILABLE,"measurement",Map.of("reason",reason)));
        }
        try {
            folder("evidence");
            RunnerFiles.json(archive.resolve(reference),Map.of("taskId",job.taskId(),"attemptId",job.attemptId(),
                    "projectId",job.projectId(),"revision",job.sourceSha(),"ruleVersion",job.ruleVersion(),
                    "caseIndex",caseIndex,"tool",tool,"mode",mode,"items",items));
        } catch (IOException failure) { throw new PreparationFailure("EVIDENCE_ARCHIVE_FAILED"); }
        return List.copyOf(findings);
    }

    private Result runWorker(Path data, long deadline) throws IOException {
        Path model = Path.of(System.getenv().getOrDefault("EMBEDDING_MODEL_DIR","target/models/multilingual-minilm")).toRealPath();
        RunnerFiles.regular(model,"model_quantized.onnx"); RunnerFiles.regular(model,"tokenizer.json");
        var running = new ApplicationHome(TaskKnowledgeReader.class).getSource();
        String defaultJar = running != null && running.isFile() ? running.getAbsolutePath() : "target/aiops-agent-0.0.1-SNAPSHOT.jar";
        Path jar = Path.of(System.getenv().getOrDefault("AIOPS_KNOWLEDGE_JAR", defaultJar)).toRealPath();
        if (!Files.isRegularFile(jar)) throw new PreparationFailure("KNOWLEDGE_JAR_UNAVAILABLE");
        String worker = UUID.randomUUID().toString();
        String name = "aiops-rag-"+worker;
        String id = null;
        try {
            var command = List.of("docker","create","--pull=never","--name",name,"--label","aiops.task="+job.taskId(),
                    "--label","aiops.attempt="+job.attemptId(),"--label","aiops.rag="+worker,"--network","none",
                    "--cpus","2","--memory","2g","--pids-limit","128","--read-only","--cap-drop","ALL",
                    "--security-opt","no-new-privileges=true","--tmpfs","/tmp:exec,size=384m,mode=1777",
                    "--mount","type=bind,source="+jar+",target=/app.jar,readonly",
                    "--mount","type=bind,source="+model+",target=/models,readonly","--mount","type=bind,source="+data+",target=/data",
                    "-e","DJL_CACHE_DIR=/tmp/djl","-e","HOME=/tmp",IMAGE,"java","-Duser.home=/tmp","-jar","/app.jar",
                    "--spring.profiles.active=task-knowledge-worker");
            String output = process.require(command,Map.of(),left(deadline),"LOCAL_MODEL_CREATE_FAILED");
            id = output.lines().filter(s -> s.matches("[a-f0-9]{64}")).findFirst()
                    .orElseThrow(() -> new PreparationFailure("LOCAL_MODEL_CREATE_FAILED"));
            String reply = process.require(List.of("docker","start","--attach",id),Map.of(),left(deadline),"LOCAL_MODEL_FAILED");
            if (reply.lines().anyMatch("AIOPS_KNOWLEDGE_STATUS=VERSION_MISMATCH"::equals)) throw new PreparationFailure("VERSION_MISMATCH");
            String tag = "AIOPS_KNOWLEDGE=";
            String json = reply.lines().filter(s -> s.startsWith(tag)).findFirst()
                    .orElseThrow(() -> new PreparationFailure("LOCAL_MODEL_FAILED")).substring(tag.length());
            return JSON.readValue(json,Result.class);
        } finally {
            if (id == null) {
                var existing = process.run(List.of("docker","container","inspect","--format","{{.Id}} {{index .Config.Labels \"aiops.rag\"}}",name),
                        Map.of(),Duration.ofSeconds(5));
                String[] parts = existing.output().strip().split(" ");
                if (existing.exitCode()==0 && parts.length==2 && parts[0].matches("[a-f0-9]{64}") && parts[1].equals(worker)) id=parts[0];
            }
            if (id != null) process.require(List.of("docker","rm","--force",id),Map.of(),Duration.ofSeconds(8),"LOCAL_MODEL_CLEANUP_FAILED");
        }
    }

    private Map<String,String> readPinnedSource(long deadline) throws IOException {
        if (!job.projectId().equals("las")) return Map.of();
        var command = new ArrayList<>(List.of("git","-C",job.repository(),"ls-tree","-r",job.sourceSha(),"--"));
        command.addAll(TaskKnowledgeCorpus.files());
        String listing = process.require(command,Map.of(),left(deadline),"SOURCE_VERSION_UNAVAILABLE");
        var expected = new HashMap<String,String>();
        for (String line : listing.lines().toList()) {
            String[] fields = line.split("[ \\t]",4);
            if (fields.length != 4 || !fields[0].matches("100(644|755)") || !fields[1].equals("blob") || !fields[2].matches("[0-9a-f]{40}"))
                throw new PreparationFailure("VERSION_MISMATCH");
            expected.put(fields[3],fields[2]);
        }
        var pinned = new HashMap<String,String>();
        for (String file : TaskKnowledgeCorpus.files()) {
            if (!Files.exists(source.resolve(file)) && !expected.containsKey(file)) continue;
            Path path = RunnerFiles.regular(source,file);
            if (Files.size(path)>256_000) throw new PreparationFailure("MATERIAL_TOO_LARGE");
            byte[] body = Files.readAllBytes(path);
            String material = new String(body,StandardCharsets.UTF_8);
            if (!gitBlob(body).equals(expected.get(file))) {
                byte[] lf = material.replace("\r\n","\n").getBytes(StandardCharsets.UTF_8);
                if (!gitBlob(lf).equals(expected.get(file))) throw new PreparationFailure("VERSION_MISMATCH");
            }
            pinned.put(file, material);
        }
        return pinned;
    }

    private static String gitBlob(byte[] bytes) {
        try {
            var hash = MessageDigest.getInstance("SHA-1");
            hash.update(("blob "+bytes.length+"\0").getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(hash.digest(bytes));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private Path folder(String name) throws IOException {
        Path path = Files.createDirectories(archive.resolve(name));
        if (Files.isSymbolicLink(path) || !path.toRealPath().getParent().equals(archive.toRealPath()))
            throw new PreparationFailure("KNOWLEDGE_PATH_REJECTED");
        return path.toRealPath();
    }
    private static void localFile(Path directory,String name) throws IOException {
        if (Files.exists(directory.resolve(name),LinkOption.NOFOLLOW_LINKS)) RunnerFiles.regular(directory,name);
    }
    private static Duration left(long deadline) {
        long nanos = deadline-System.nanoTime();
        if (nanos<1_000_000L) throw new PreparationFailure("KNOWLEDGE_TIMEOUT");
        return Duration.ofNanos(nanos);
    }
}
