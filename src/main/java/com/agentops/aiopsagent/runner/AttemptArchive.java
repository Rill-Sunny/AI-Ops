package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** The immutable receipt is anchored in MySQL before the first destructive cleanup operation. */
final class AttemptArchive {
    static final String INDEX = "archive-manifest.json";
    static final String SNAPSHOT = "archived-preparation.json";
    record FileEntry(String path,long bytes,String sha256) {}

    static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(sha().digest(bytes));
    }
    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static FileEntry fingerprint(Path root,String name) throws IOException {
        if (!name.matches("(?:evidence/|knowledge/)?[a-zA-Z0-9_.-]+") || name.contains(".."))
            throw new IOException("Invalid archive entry");
        Path p=RunnerFiles.regular(root,name);
        if (!p.toRealPath().equals(root.toRealPath().resolve(name))) throw new IOException("Linked archive entry");
        var hash=sha();
        try(var input=new DigestInputStream(Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS),hash)) {
            long size=input.transferTo(java.io.OutputStream.nullOutputStream());
            return new FileEntry(name,size,HexFormat.of().formatHex(hash.digest()));
        }
    }

    static String seal(Path dir,PreparationStore.View view) throws IOException {
        RunnerFiles.json(dir.resolve(SNAPSHOT),view);
        var names=new TreeSet<String>();
        names.add(SNAPSHOT);
        if (Files.exists(dir.resolve("manifest.json")) || !view.buildTests().isEmpty() ||
                view.events().stream().anyMatch(e -> "SOURCE".equals(e.stage()))) {
            requireSameJson(dir,"manifest.json",view.manifest());
            names.add("manifest.json");
        }
        for (var result:view.buildTests()) {
            String kind=result.path("kind").asString("");
            if (!Set.of("unit","integration").contains(kind)) throw new IOException("Unknown build report");
            requireSameJson(dir,"build-"+kind+".json",result);
            names.add("build-"+kind+".json");
            names.add("build-"+kind+".log");
        }
        for (var res:view.resources()) {
            String name=res.name()+".log";
            if ("container".equals(res.kind()) && Files.exists(dir.resolve(name))) names.add(name);
        }
        for (String name:List.of("knowledge/request.json","knowledge/index.json"))
            if (Files.exists(dir.resolve(name))) names.add(name);
        var original=view.result().path("firstExecution").path("report");
        for (JsonNode report:List.of(view.result().path("execution"),original)) {
            for (var evidence:report.path("investigation").path("evidence")) {
                registerEvidence(dir,view,names,evidence.path("sourceReference").asString(""));
            }
            for (var event:report.path("webSearch").path("events"))
                registerEvidence(dir,view,names,event.path("sourceReference").asString(""));
        }
        var entries=new ArrayList<FileEntry>();
        for(String name:names) entries.add(fingerprint(dir,name));
        RunnerFiles.json(dir.resolve(INDEX),Map.of("version",1,"taskId",view.taskId(),"attemptId",view.attemptId(),"files",entries));
        String hash=fingerprint(dir,INDEX).sha256();
        verify(dir,view.taskId(),view.attemptId(),hash);
        return hash;
    }
    private static void requireSameJson(Path root,String name,JsonNode expected) throws IOException {
        var actual=JsonSupport.tree(Files.readString(RunnerFiles.regular(root,name)));
        if (!JsonSupport.canonical(actual).equals(JsonSupport.canonical(expected)))
            throw new IOException("Archive disagrees with stored report");
    }
    private static void registerEvidence(Path dir,PreparationStore.View view,Set<String> names,String ref) throws IOException {
        String[] pieces=ref.split("#",2);
        if (!pieces[0].matches("evidence/[a-zA-Z0-9_-]+\\.json")) throw new IOException("Invalid evidence path");
        var source=JsonSupport.tree(Files.readString(RunnerFiles.regular(dir,pieces[0])));
        if (!view.taskId().equals(source.path("taskId").asString("")) || !view.attemptId().equals(source.path("attemptId").asString(""))
                || (pieces.length==2 && (!pieces[1].startsWith("/") || source.at(pieces[1]).isMissingNode())))
            throw new IOException("Unresolved evidence reference");
        names.add(pieces[0]);
    }

    static JsonNode verify(Path dir,String task,String attempt,String expected) throws IOException {
        var file=RunnerFiles.regular(dir,INDEX);
        byte[] bytes=Files.readAllBytes(file);
        if (!digest(bytes).equals(expected)) throw new IOException("Archive manifest digest mismatch");
        var manifest=JsonSupport.tree(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
        if (!task.equals(manifest.path("taskId").asString(""))
                || !attempt.equals(manifest.path("attemptId").asString("")) || manifest.path("version").asInt()!=1)
            throw new IOException("Archive manifest mismatch");
        var names=new HashSet<String>();
        for(var row:manifest.path("files")) {
            var actual=fingerprint(dir,row.path("path").asString(""));
            if (!names.add(actual.path()) || row.path("bytes").asLong(-1)!=actual.bytes()
                    || !actual.sha256().equals(row.path("sha256").asString(""))) throw new IOException("Archive file mismatch");
        }
        if (!names.contains(SNAPSHOT)) throw new IOException("Missing attempt snapshot");
        return manifest;
    }
}
