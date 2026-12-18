package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.execution.ExecutionPolicy;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskService;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

@Service
@Profile("api")
public class ReproductionPackage {
    private final TaskService tasks;
    private final PreparationStore store;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Path root;
    ReproductionPackage(TaskService tasks,PreparationStore store,JdbcTemplate jdbc,TransactionTemplate tx,Environment env) {
        this.tasks=tasks; this.store=store; this.jdbc=jdbc; this.tx=tx;
        this.root=Path.of(env.getRequiredProperty("agent.runner.artifact-root"));
    }
    byte[] download(String id, ApiAccess access) {
        tasks.get(id,access,"task:read");
        return tx.execute(ignored -> {
            var visible=jdbc.queryForList("SELECT id FROM test_task WHERE id=? AND retention_state='LIVE' FOR UPDATE",String.class,id);
            if(visible.isEmpty()) throw ApiException.missing("Task");
            var task=tasks.get(id,access,"task:read");
            if (!Set.of("STOPPED","CANCELLED","PREPARATION_FAILED").contains(task.status()) || task.attemptId()==null)
                throw unavailable("ARCHIVE_NOT_READY");
            var parts=new TreeMap<String,byte[]>();
            var ids=jdbc.queryForList("SELECT id FROM task_attempt WHERE task_id=? ORDER BY attempt_no",String.class,id);
            try {
                for(String attempt:ids) {
                    var view=store.view(id,attempt);
                    if (!"VERIFIED".equals(view.result().path("cleanup").asString("")) ||
                            !Set.of("CLOSED","FAILED","CANCELLED").contains(view.state())) throw unavailable("ARCHIVE_NOT_READY");
                    Path directory=RunnerFiles.location(root,id,attempt);
                    String seal=store.sealHash(attempt);
                    if (seal==null) {
                        // Adopt an old, already-closed archive only after comparing it with the durable record.
                        var previous=JsonSupport.tree(Files.readString(RunnerFiles.regular(directory,"preparation.json")));
                        if (!id.equals(previous.path("taskId").asString("")) || !attempt.equals(previous.path("attemptId").asString(""))
                                || !previous.path("manifest").equals(view.manifest()) || !previous.path("result").equals(view.result())
                                || !view.state().equals(previous.path("state").asString(""))) throw unavailable("LEGACY_ARCHIVE_MISMATCH");
                        seal=AttemptArchive.seal(directory,view);
                        jdbc.update("INSERT INTO attempt_archive(attempt_id,manifest_sha256) VALUES(?,?)",attempt,seal);
                    }
                    var manifest=AttemptArchive.verify(directory,id,attempt,seal);
                    byte[] snapshot=Files.readAllBytes(RunnerFiles.regular(directory,AttemptArchive.SNAPSHOT));
                    var receipt=manifest.path("files").valueStream().filter(f -> AttemptArchive.SNAPSHOT.equals(f.path("path").asString("")))
                            .findFirst().orElseThrow();
                    if (!AttemptArchive.digest(snapshot).equals(receipt.path("sha256").asString(""))) throw unavailable("ARCHIVE_DIGEST_MISMATCH");
                    var archived=JsonSupport.tree(new String(snapshot,StandardCharsets.UTF_8));
                    add(parts,"attempts/"+attempt+"/observations.json",observations(archived,seal));
                    for (var row:manifest.path("files")) {
                        String name=row.path("path").asString();
                        if (!name.startsWith("evidence/")) continue;
                        var raw=Files.readAllBytes(RunnerFiles.regular(directory,name));
                        if (!AttemptArchive.digest(raw).equals(row.path("sha256").asString())) throw unavailable("ARCHIVE_DIGEST_MISMATCH");
                        add(parts,"attempts/"+attempt+"/"+name,portableEvidence(JsonSupport.tree(new String(raw,StandardCharsets.UTF_8))));
                    }
                    if (attempt.equals(task.attemptId())) inputs(parts,archived,task);
                }
                parts.put("README.md",instructions().getBytes(StandardCharsets.UTF_8));
                return zip(id,task.attemptId(),parts);
            } catch (IOException | PreparationFailure failure) { throw unavailable("ARCHIVE_VERIFICATION_FAILED"); }
        });
    }

    private static void inputs(Map<String,byte[]> parts,JsonNode archive,TaskService.Task task) {
        var job=archive.path("manifest");
        var source=job.path("snapshot");
        if (!task.snapshotSha256().equals(job.path("snapshotSha256").asString(""))
                || !JsonSupport.hash(JsonSupport.canonical(source)).equals(task.snapshotSha256()))
            throw unavailable("ARCHIVE_INPUT_MISMATCH");
        if (!job.path("dataSeed").isString() || !job.path("fixtureEpochSeconds").isIntegralNumber())
            throw unavailable("LEGACY_REPLAY_INPUTS_MISSING");
        var recipe=job.path("recipe").deepCopy();
        ((ObjectNode)recipe).remove("repositories");
        var runtime=Map.of("recipe",recipe,"files",job.path("recipeArtifacts"));
        add(parts,"runtime.json",runtime);
        var pins=Map.of("dataSeed",job.path("dataSeed"),"fixtureEpochSeconds",job.path("fixtureEpochSeconds"),
                "inputsSha256",TaskService.portableInputHash(source),"runtimeSha256",JsonSupport.hash(JsonSupport.canonical(JsonSupport.tree(runtime))));
        var cases=new ArrayList<JsonNode>();
        var refs=new ArrayList<JsonNode>();
        for(var entry:source.path("cases")) {
            var definition=entry.path("definition");
            ExecutionPolicy.validate(definition,source.path("projectVersion").path("openapi"));
            rejectSecrets(definition);
            cases.add(select(entry,"version","projectVersion","ruleVersion","caseId","contentSha256","definition"));
            refs.add(select(entry,"caseId","version"));
        }
        add(parts,"cases.json",cases);
        add(parts,"request.json",Map.of("projectId",task.projectId(),"projectVersion",source.path("projectVersion").path("version"),
                "ruleVersion",source.path("ruleVersion").path("version"),"cases",refs,"replay",pins));
        add(parts,"versions.json",Map.of("sourceSha",job.path("sourceSha"),"openapiSha256",job.path("openapiSha256"),
                "ruleSha256",source.path("ruleVersion").path("contentSha256"),"originalMode",
                archive.path("result").path("execution").path("mode").asString("NOT_RUN"),"setup",JobManifest.needsPaidFixture(source)
                        ? "las-free-and-paid-v1" : "las-register-login-and-free-session-v1"));
    }
    static void rejectSecrets(JsonNode value) {
        if (value.isContainer()) { value.forEach(ReproductionPackage::rejectSecrets); return; }
        if (value.isString() && java.util.regex.Pattern.compile("(?i)(bearer\\s+\\S+|eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+|sk-[a-z0-9_-]{12,}|-----BEGIN [A-Z ]*PRIVATE KEY|(?:password|api[_-]?key|secret)\\s*[=:]\\s*[^{}\\s]+)")
                .matcher(value.asString()).find())
            throw new ApiException(422,"SENSITIVE_PACKAGE_INPUT","Case contains a credential literal");
    }
    private static JsonNode observations(JsonNode archived,String seal) {
        var result=select(archived,"taskId","attemptId","businessResult","failureCode");
        result.put("archiveSha256",seal);
        var execution=archived.path("result").path("execution");
        var cases=result.putArray("cases");
        for (var c:execution.path("cases")) {
            var row=select(c,"caseId","outcome");
            var steps=row.putArray("steps");
            for(var step:c.path("steps")) steps.add(stepObservation(step));
            cases.add(row);
        }
        var entries=result.putArray("evidence");
        for(var e:execution.path("investigation").path("evidence"))
            entries.add(select(e,"evidenceId","caseIndex","tool","sourceCategory","quality","signal","windowStart","windowEnd","sourceReference"));
        result.put("stopReason",execution.path("investigation").path("stopReason").asString(""));
        return result;
    }
    private static ObjectNode stepObservation(JsonNode step) {
        var row=select(step,"id","operation","outcome","reason","httpStatus","attempts");
        row.set("observations",select(step.path("observations"),"assertionIndex","$.active","$.mine","$.remaining","$.capacity",
                "$.availableSeats","$.validTickets","$.buyerCount","$.status","$.role","$.code"));
        var participants=row.putArray("participants");
        for(var child:step.path("participants")) participants.add(stepObservation(child));
        return row;
    }
    private static ObjectNode select(JsonNode node,String... keys) {
        var result=(ObjectNode)JsonSupport.tree(Map.of());
        for(String key:keys) if(node.has(key)) result.set(key,node.get(key));
        return result;
    }
    // Preserve referenced array positions while omitting free text, credentials, URLs and raw system output.
    static JsonNode portableEvidence(JsonNode source) {
        var result=select(source,"taskId","attemptId","caseIndex","tool","reason");
        if (source.has("items")) {
            var items=result.putArray("items");
            for (var item:source.path("items")) {
                var row=select(item,"signal","quality");
                var values=item.path("measurement");
                var facts=row.putObject("measurement");
                for (String key:List.of("active","cancelled","line","fromLine","toLine","serverDurationMs","exitCode","status"))
                    if (values.path(key).isIntegralNumber()) facts.set(key,values.get(key));
                if (Set.of("ACTIVE","DISABLED","OTHER").contains(values.path("status").asString("")))
                    facts.set("status",values.get("status"));
                if (values.path("containerRunning").isBoolean()) facts.set("containerRunning",values.get("containerRunning"));
                if (values.path("span").path("status").isIntegralNumber()) facts.set("httpStatus",values.get("span").get("status"));
                items.add(row);
            }
        }
        if (source.has("references")) {
            var refs=result.putArray("references");
            for (var ref:source.path("references")) refs.add(select(ref,"versionStatus"));
        }
        return result;
    }
    private static void add(Map<String,byte[]> parts,String path,Object obj) {
        parts.put(path,JsonSupport.canonical(JsonSupport.tree(obj)).getBytes(StandardCharsets.UTF_8));
    }
    private static byte[] zip(String task,String primary,Map<String,byte[]> entries) throws IOException {
        var manifest=entries.entrySet().stream().map(e -> new AttemptArchive.FileEntry(e.getKey(),e.getValue().length,AttemptArchive.digest(e.getValue()))).toList();
        add(entries,"manifest.json",Map.of("version",1,"taskId",task,"primaryAttemptId",primary,"files",manifest));
        var bytes=new ByteArrayOutputStream();
        try(var zip=new ZipOutputStream(bytes,StandardCharsets.UTF_8)) {
            for(var item:entries.entrySet()) {
                var entry=new ZipEntry(item.getKey()); entry.setTime(315532800000L);
                zip.putNextEntry(entry); zip.write(item.getValue()); zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
    private static String instructions() {
        return """
                # Reproduce the business assertions
                Use the Agent API with the registered project, immutable source/OpenAPI and confirmed rule version in versions.json.
                The approved local repository, Docker images and offline Maven cache must be available to the Runner.
                Set AGENT_API_KEY in the calling process. The runner generates fresh LAS passwords, tokens and database credentials.
                Setup: register the seeded user, log in and verify the profile. For reservation cases the runner creates
                a one-place free session. Ticket cases use a two-seat paid zone at 100 per seat, 20 days after fixtureEpochSeconds.
                Use initial-user for authentication and runtime bindings for IDs.
                From the Agent checkout run: python scripts/p3/replay_package.py package.zip --api http://127.0.0.1:8080
                The tool checks every entry, registers missing versioned cases and runs the pinned cases in fixed-rules mode.
                A new isolated LAS starts at the original seed and fixture epoch. Environment faults imposed outside the runner
                must be recreated separately. A changed business result is reported as a difference.
                """;
    }
    static ApiException unavailable(String code) { return new ApiException(409,code,"A verified reproduction package is unavailable"); }
}
