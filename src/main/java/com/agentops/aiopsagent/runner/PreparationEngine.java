package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.execution.CaseExecutor;
import com.agentops.aiopsagent.execution.ExecutionPolicy;
import com.agentops.aiopsagent.investigation.InvestigationEvidence;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

final class PreparationEngine {
    private final JobManifest job;
    private final PreparationStore store;
    private final Path work;
    private final Path archive;
    private final Path cache;
    private final BoundedProcess process;
    private final OwnedDocker docker;
    private final Map<String, String> secrets = new HashMap<>();
    private String stage = "SOURCE";
    private String bearer;
    private String app;
    private String mysql;
    private String redis;
    private String rabbit;
    private TaskEvidenceReader evidence;
    private TaskKnowledgeReader knowledge;
    private boolean investigationEvidence;
    private String username;
    private long userId;
    private long sessionId;
    private long paidSessionId, paidZoneId;
    private String imageId;
    private AttemptCheckpoints checkpoints;
    private CheckpointSecrets vault;
    private String checkpointPhase;
    private String readerPassword;
    private PreparationEngine parent;
    PreparationEngine(JobManifest job, PreparationStore store, Path workRoot, Path archiveRoot, Path cache) throws Exception {
        this(job, store, workRoot, archiveRoot, cache, new BoundedProcess(null, store.commandFence(job)));
    }
    private PreparationEngine(JobManifest job, PreparationStore store, Path workRoot, Path archiveRoot, Path cache,
                              BoundedProcess process) throws Exception {
        this.job = job; this.store = store; this.cache = cache.toRealPath();
        this.work = RunnerFiles.attempt(workRoot, job); this.archive = RunnerFiles.attempt(archiveRoot, job);
        if (work.startsWith(archive) || archive.startsWith(work)
                || workRoot.toRealPath().startsWith(archiveRoot.toRealPath()) || archiveRoot.toRealPath().startsWith(workRoot.toRealPath()))
            throw new PreparationFailure("OVERLAPPING_RUNNER_ROOTS");
        this.process = process;
        this.docker = new OwnedDocker(job, store, process);
    }
    PreparationEngine childEngine(JobManifest child, Instant deadline) throws Exception {
        if (!job.forAttempt(child.attemptId()).equals(child)) throw new PreparationFailure("REPRODUCTION_INPUT_MISMATCH");
        var engine = new PreparationEngine(child, store, work.getParent().getParent(), archive.getParent().getParent(),
                cache, new BoundedProcess(deadline, store.commandFence(child)));
        engine.parent = this;
        engine.investigationEvidence = investigationEvidence;
        return engine;
    }
    PreparationEngine existingChild(JobManifest child) {
        try { return childEngine(child,null); }
        catch(Exception unavailable) { throw CheckpointSecrets.unknown(); }
    }
    String stage() { return stage; }
    private void stage(String next) { store.checkWork(job); stage = next; store.event(job, stage, "STARTED", Map.of()); }
    private void done(Object detail) { store.event(job, stage, "PASSED", detail); }

    private Path prepareSource() throws Exception {
        RunnerFiles.json(archive.resolve("manifest.json"), job);
        stage("SOURCE");
        if (!job.sourceSha().matches("[a-f0-9]{40}")
                || !JsonSupport.hash(JsonSupport.canonical(job.snapshot())).equals(job.snapshotSha256())) {
            throw new PreparationFailure("INPUT_SNAPSHOT_MISMATCH");
        }
        String revision = process.require(List.of("git", "-C", job.repository(), "rev-parse", "--verify", job.sourceSha() + "^{commit}"), "SOURCE_REVISION_MISSING");
        if (!revision.equals(job.sourceSha())) throw new PreparationFailure("SOURCE_REVISION_MISMATCH");
        String tree = process.require(List.of("git", "-C", job.repository(), "ls-tree", "-r", job.sourceSha()), "SOURCE_TREE_FAILED");
        if (tree.lines().anyMatch(line -> line.startsWith("120000") || line.startsWith("160000"))) throw new PreparationFailure("SOURCE_LINK_REJECTED");
        Path sourceZip = work.resolve("source.zip");
        process.require(List.of("git", "-C", job.repository(), "archive", "--format=zip", "--output=" + sourceZip, job.sourceSha()), "SOURCE_EXPORT_FAILED");
        Path source = work.resolve("source");
        RunnerFiles.unzip(sourceZip, source);
        String openapi = JsonSupport.canonical(JsonSupport.tree(Files.readString(RunnerFiles.regular(source, "docs/api/openapi.yaml"))));
        if (!JsonSupport.hash(openapi).equals(job.openapiSha256())) throw new PreparationFailure("SOURCE_OPENAPI_MISMATCH");
        try (var input = getClass().getResourceAsStream("/runner/build.sh")) {
            Files.copy(input, work.resolve("build.sh"), StandardCopyOption.REPLACE_EXISTING);
        }
        done(Map.of("sourceSha", revision, "openapiSha256", job.openapiSha256(), "recipeSha256", job.recipeSha256()));
        return source;
    }

    void prepareFrom(PreparationEngine primary) throws Exception {
        if (parent != primary || primary == null || !primary.job.forAttempt(job.attemptId()).equals(job)
                || !job.recipeSha256().equals(job.recipe().digest()) || !JobManifest.runtimeArtifacts().equals(job.recipeArtifacts()))
            throw new PreparationFailure("REPRODUCTION_INPUT_MISMATCH");
        Path source = prepareSource();
        stage("IMAGE_REUSE");
        imageId = primary.imageId;
        if (imageId == null || !imageId.matches("sha256:[a-f0-9]{64}")) throw new PreparationFailure("REPRODUCTION_IMAGE_MISSING");
        String actual = process.require(List.of("docker", "image", "inspect", "--format", "{{.Id}}", imageId), "REPRODUCTION_IMAGE_MISSING");
        var labels = JsonSupport.tree(process.require(List.of("docker", "image", "inspect", "--format", "{{json .Config.Labels}}", imageId),
                "REPRODUCTION_IMAGE_MISSING"));
        if (!imageId.equals(actual) || !job.sourceSha().equals(labels.path("org.opencontainers.image.revision").asString(""))
                || !job.taskId().equals(labels.path("aiops.task").asString(""))
                || !primary.job.attemptId().equals(labels.path("aiops.attempt").asString("")))
            throw new PreparationFailure("REPRODUCTION_IMAGE_MISMATCH");
        store.result(job, "imageId", imageId);
        done(Map.of("imageId",imageId,"sourceSha",job.sourceSha(),"fromAttempt",primary.job.attemptId()));
        prepareRuntime(source);
    }

    void prepare() throws Exception {
        if (parent != null) throw new PreparationFailure("REPRODUCTION_INPUT_MISMATCH");
        Path source = prepareSource();
        stage("BUILD_UNIT");
        Path build = build(source, "unit", "none", Map.of(), job.recipe().buildTimeoutSeconds());
        stage("IMAGE");
        Path imageContext = work.resolve("image"); Files.createDirectories(imageContext);
        Path jar = RunnerFiles.regular(build, "limited-activities-system-1.0.0.jar");
        if (Files.size(jar) > 150_000_000) throw new PreparationFailure("BUILD_ARTIFACT_TOO_LARGE");
        Files.copy(jar, imageContext.resolve("app.jar"));
        try (var input = getClass().getResourceAsStream("/runner/Dockerfile")) { Files.copy(input, imageContext.resolve("Dockerfile")); }
        try (var input = getClass().getResourceAsStream("/runner/las-operations.txt")) {
            Files.copy(input, imageContext.resolve("las-operations.txt"));
        }
        try (var input = ContainerHttpProbe.class.getResourceAsStream("ContainerHttpProbe.class")) {
            Files.copy(input, imageContext.resolve("ContainerHttpProbe.class"));
        }
        String image = "aiops-runner:" + job.attemptId();
        store.plan(job, "image", image);
        var buildImage = List.of("docker", "build", "--network=none", "--pull=false", "--tag", image,
                "--build-arg", "RUNTIME_IMAGE=" + job.recipe().runtimeImage(), "--build-arg", "TASK_ID=" + job.taskId(),
                "--build-arg", "ATTEMPT_ID=" + job.attemptId(), "--build-arg", "SOURCE_SHA=" + job.sourceSha(), imageContext.toString());
        process.require(buildImage, Map.of(), Duration.ofSeconds(120), "IMAGE_BUILD_FAILED");
        imageId = process.require(List.of("docker", "image", "inspect", "--format", "{{.Id}}", image), "IMAGE_INSPECTION_FAILED");
        store.created(job, "image", image, imageId);
        store.result(job, "imageId", imageId);
        done(Map.of("imageId", imageId, "sourceSha", job.sourceSha()));
        prepareRuntime(source);
    }
    private void prepareRuntime(Path source) throws Exception {
        store.result(job, "replayInputs", Map.of("sourceSha",job.sourceSha(),"ruleVersion",job.ruleVersion(),
                "snapshotSha256", job.snapshotSha256(),"recipeSha256",job.recipeSha256(),
                "seedSha256",job.seedSha256(),"imageId",imageId,"caseCount",job.snapshot().path("cases").size()));
        stage("DEPENDENCIES");
        String network = docker.network();
        secrets.put("MYSQL_PASSWORD", secret()); secrets.put("MYSQL_ROOT_PASSWORD", secret());
        secrets.put("RABBITMQ_PASSWORD", secret()); secrets.put("JWT_SECRET_BASE64", secret()); secrets.put("METRICS_PASSWORD", secret());
        mysql = dependency("mysql", network, job.recipe().mysqlImage(), docker.volume("mysql-data"), "/var/lib/mysql",
                "MYSQL_PWD=\"$MYSQL_PASSWORD\" mysql -h127.0.0.1 -ulas las -e 'SELECT 1'",
                List.of("-e", "MYSQL_DATABASE=las", "-e", "MYSQL_USER=las", "-e", "MYSQL_PASSWORD", "-e", "MYSQL_ROOT_PASSWORD"), List.of());
        redis = dependency("redis", network, job.recipe().redisImage(), docker.volume("redis-data"), "/data",
                "redis-cli ping", List.of(), List.of("redis-server", "--appendonly", "yes", "--maxmemory", "128mb"));
        rabbit = dependency("rabbitmq", network, job.recipe().rabbitImage(), docker.volume("rabbit-data"), "/var/lib/rabbitmq",
                "rabbitmq-diagnostics -q ping", List.of("-e", "RABBITMQ_DEFAULT_USER=las", "-e", "RABBITMQ_DEFAULT_PASS"), List.of());
        long deadline = process.deadlineFor(Duration.ofSeconds(job.recipe().healthTimeoutSeconds()));
        for (String id : List.of(mysql, redis, rabbit)) docker.healthy(id, deadline);
        done(Map.of("mysql", "healthy", "redis", "healthy", "rabbitmq", "healthy", "network", network));
        Map<String, String> appEnvironment = appEnvironment();
        stage("MIGRATION");
        var migration = appArguments(network, imageId, appEnvironment);
        migration.add("migrate");
        String migrate = docker.container("migrate", migration, appEnvironment);
        if (docker.waitFor(migrate, 90) != 0) throw new PreparationFailure("MIGRATION_FAILED");
        done(Map.of("exitCode", 0));
        stage("BUILD_INTEGRATION");
        var integrationEnv = new HashMap<>(appEnvironment);
        integrationEnv.remove("SPRING_PROFILES_ACTIVE");
        integrationEnv.put("DB_PASSWORD", secrets.get("MYSQL_PASSWORD"));
        integrationEnv.put("SPRING_RABBITMQ_HOST", "rabbitmq");
        integrationEnv.put("SPRING_RABBITMQ_USERNAME", "las");
        integrationEnv.put("REDIS_HOST", "redis");
        build(source, "integration", network, integrationEnv, job.recipe().integrationTimeoutSeconds());
        stage("APP_HEALTH");
        app = docker.container("app", appArguments(network, imageId, appEnvironment), appEnvironment);
        {
            boolean healthy = false;
            deadline = process.deadlineFor(Duration.ofSeconds(job.recipe().healthTimeoutSeconds()));
            while (System.nanoTime() < deadline) {
                try {
                    var health = request(app, "/actuator/health", null, null, 200);
                    healthy = "UP".equals(health.path("status").asString(""));
                    if (healthy) break;
                } catch (PreparationFailure ignored) { }
                Thread.sleep(Duration.ofNanos(Math.max(0, Math.min(500_000_000L, deadline - System.nanoTime()))));
            }
            process.checkTime();
            if (!healthy) throw new PreparationFailure("APPLICATION_HEALTH_TIMEOUT");
            store.result(job, "environment", Map.of("baseUrl", "http://app:8080", "network", network, "appContainer", app, "access", "CONTAINER_NETWORK_ONLY"));
            done(Map.of("status", "UP"));
            stage("INITIALIZATION");
            username = "aiops_" + job.dataSeed().replace("-", "");
            String password = secret(); secrets.put("FIXTURE_PASSWORD", password);
            var account = Map.of("username", username, "password", password);
            JsonNode registered = request(app, "/auth/register", account, null, 201);
            JsonNode login = request(app, "/auth/login", account, null, 200);
            bearer = login.path("accessToken").asString("");
            if (bearer.isBlank() || !"bearer".equalsIgnoreCase(login.path("tokenType").asString(""))) throw new PreparationFailure("INITIALIZATION_LOGIN_FAILED");
            JsonNode current = request(app, "/users/me", null, bearer, 200);
            if (!username.equals(current.path("username").asString("")) || !registered.path("id").equals(current.path("id"))
                    || !"ACTIVE".equals(current.path("status").asString("")) || !"USER".equals(current.path("role").asString(""))) {
                throw new PreparationFailure("INITIALIZATION_IDENTITY_MISMATCH");
            }
            var fixture = Map.of("recipe", "las-register-login-v1", "username", username, "userId", current.path("id"), "credentialRef", "initial-user");
            userId = current.path("id").asLong();
            if (parent != null && userId != parent.userId) throw new PreparationFailure("REPRODUCTION_SEED_MISMATCH");
            store.result(job, "initialization", fixture);
            checkpoints=store.checkpoints(job);
            vault=CheckpointSecrets.open(work,job,true);
            saveRuntime("READY");
            done(fixture);
        }
    }
    private void saveRuntime(String phase) {
        var context=new HashMap<String,Object>();
        context.put("secrets",secrets); context.put("bearer",bearer); context.put("username",username);
        context.put("paidSessionId",paidSessionId); context.put("paidZoneId",paidZoneId);
        context.put("userId",userId); context.put("sessionId",sessionId); context.put("readerPassword",readerPassword);
        context.put("app",app); context.put("mysql",mysql); context.put("redis",redis); context.put("rabbit",rabbit); context.put("image",imageId);
        checkpoints.runtime(checkpointPhase,phase,vault.seal("runtime/"+phase,context));
        checkpointPhase=phase;
    }
    void restore() {
        checkpoints=store.checkpoints(job);
        try { restorePrivateRuntime(); }
        catch(RuntimeException unavailable) {
            markUnresolvedUnknown();
            throw CheckpointSecrets.unknown();
        }
    }
    private void markUnresolvedUnknown() {
        for(var p:checkpoints.unresolved()) checkpoints.unknown(checkpoints.find(p));
    }
    private void restorePrivateRuntime() {
        var saved=checkpoints.runtime();
        if(!job.snapshotSha256().equals(JsonSupport.hash(JsonSupport.canonical(job.snapshot())))
                || !job.recipe().digest().equals(job.recipeSha256()) || !JobManifest.runtimeArtifacts().equals(job.recipeArtifacts()))
            throw CheckpointSecrets.unknown();
        vault=CheckpointSecrets.open(work,job,false);
        var data=vault.read("runtime/"+saved.phase(),saved.cipher());
        checkpointPhase=saved.phase();
        data.path("secrets").properties().forEach(e->secrets.put(e.getKey(),e.getValue().asString()));
        username=data.path("username").asString(); userId=data.path("userId").asLong(); bearer=data.path("bearer").asString();
        sessionId=data.path("sessionId").asLong(); readerPassword=data.path("readerPassword").asString(null);
        paidSessionId=data.path("paidSessionId").asLong(0); paidZoneId=data.path("paidZoneId").asLong(0);
        app=data.path("app").asString(); mysql=data.path("mysql").asString(); redis=data.path("redis").asString(); rabbit=data.path("rabbit").asString();
        imageId=data.path("image").asString();
        for(var id:List.of(app,mysql,redis,rabbit)) {
            String observed=process.require(List.of("docker","container","inspect","--format","{{.Id}} {{json .Config.Labels}}",id),
                    "CHECKPOINT_CONTAINER_UNAVAILABLE");
            int separator=observed.indexOf(' ');
            if(separator<1 || !id.equals(observed.substring(0,separator))) throw CheckpointSecrets.unknown();
            var labels=JsonSupport.tree(observed.substring(separator+1));
            if(!job.taskId().equals(labels.path("aiops.task").asString("")) ||
                    !job.attemptId().equals(labels.path("aiops.attempt").asString(""))) throw CheckpointSecrets.unknown();
        }
    }
    void verifyOutstandingWrites() {
        var ledger=store.checkpoints(job);
        var positions=ledger.unresolved();
        if(positions.isEmpty()) return;
        if(vault==null) {
            try { restore(); }
            catch(RuntimeException unavailable) {
                for(var p:positions) ledger.unknown(ledger.find(p));
                throw CheckpointSecrets.unknown();
            }
        }
        var fixture=new ReservationFixture(process,mysql,userId,job.fixtureEpochSeconds());
        fixture.restore(readerPassword,sessionId);
        var requests=new StepRequests(ledger,vault,fixture);
        for(var p:positions) requests.reconcile(ledger.find(p),concurrentGroup(p.ci(),p.si()));
    }
    private boolean concurrentGroup(int ci,int si) {
        return "concurrent".equals(job.snapshot().path("cases").get(ci).path("definition").path("steps").get(si).path("type").asString());
    }

    private Path build(Path source, String kind, String network, Map<String, String> env, int timeout) throws Exception {
        var arguments = new ArrayList<>(List.of("--network", network, "--cpus", "2", "--memory", "3g", "--pids-limit", "512",
                "--cap-drop", "ALL", "--security-opt", "no-new-privileges=true", "--user", "10001:10001",
                "--mount", "type=bind,source=" + source + ",target=/source,readonly",
                "--mount", "type=bind,source=" + cache + ",target=/cache,readonly",
                "--mount", "type=bind,source=" + work.resolve("build.sh") + ",target=/recipe/build.sh,readonly"));
        env.keySet().stream().sorted().forEach(key -> { arguments.add("-e"); arguments.add(key); });
        arguments.addAll(List.of("--entrypoint", "/bin/sh", job.recipe().builderImage(), "/recipe/build.sh", kind));
        String id = docker.container("build-" + kind, arguments, env);
        int exit = docker.waitFor(id, timeout);
        Path destination = work.resolve("build-" + kind); Files.createDirectories(destination);
        var copied = process.run(List.of("docker", "cp", id + ":/tmp/job/target/.", destination.toString()), Map.of(), Duration.ofSeconds(60));
        String log = process.require(List.of("docker", "logs", id), "BUILD_LOG_FAILED");
        Files.writeString(archive.resolve("build-" + kind + ".log"), redact(log));
        var report = BuildTestReports.read(destination.resolve("surefire-reports"), kind, exit);
        store.report(job, kind, report); RunnerFiles.json(archive.resolve("build-" + kind + ".json"), report);
        if (copied.exitCode() != 0 || !report.passed()) throw new PreparationFailure(kind.equals("unit") ? "BUILD_FAILED" : "BUILD_INTEGRATION_FAILED");
        done(report);
        return destination;
    }
    private String dependency(String name, String network, String image, String volume, String mount, String health,
                              List<String> env, List<String> command) {
        var args = new ArrayList<>(List.of("--network", network, "--network-alias", name, "--hostname", name,
                "--cpus", "1", "--memory", "1g", "--pids-limit", "256", "--security-opt", "no-new-privileges=true",
                "--mount", "type=volume,source=" + volume + ",target=" + mount,
                "--health-cmd", health, "--health-interval", "2s", "--health-timeout", "5s", "--health-retries", "60", "--health-start-period", "20s"));
        args.addAll(env); args.add(image); args.addAll(command);
        var environment = new HashMap<>(secrets);
        environment.put("RABBITMQ_DEFAULT_PASS", secrets.get("RABBITMQ_PASSWORD"));
        return docker.container(name, args, environment);
    }
    private Map<String, String> appEnvironment() {
        return Map.ofEntries(Map.entry("SPRING_PROFILES_ACTIVE", "docker"), Map.entry("SPRING_DATASOURCE_URL", "jdbc:mysql://mysql:3306/las?connectionTimeZone=Asia/Shanghai&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&useSSL=false"),
                Map.entry("SPRING_DATASOURCE_USERNAME", "las"), Map.entry("SPRING_DATASOURCE_PASSWORD", secrets.get("MYSQL_PASSWORD")),
                Map.entry("RABBITMQ_USERNAME", "las"), Map.entry("RABBITMQ_PASSWORD", secrets.get("RABBITMQ_PASSWORD")),
                Map.entry("JWT_SECRET_BASE64", secrets.get("JWT_SECRET_BASE64")), Map.entry("METRICS_PASSWORD", secrets.get("METRICS_PASSWORD")),
                Map.entry("INSTANCE_ID", job.owner()), Map.entry("TRACING_ENABLED", "false"), Map.entry("JAVA_TOOL_OPTIONS", "-XX:MaxRAMPercentage=60 -Duser.timezone=Asia/Shanghai"));
    }
    private ArrayList<String> appArguments(String network, String image, Map<String, String> env) {
        var args = new ArrayList<>(List.of("--network", network, "--network-alias", "app", "--cpus", "1.5", "--memory", "1g", "--pids-limit", "256",
                "--read-only", "--tmpfs", "/tmp:size=128m,mode=1777", "--cap-drop", "ALL", "--security-opt", "no-new-privileges=true"));
        env.keySet().stream().sorted().forEach(key -> { args.add("-e"); args.add(key); });
        args.add(image);
        return args;
    }
    private JsonNode request(String app, String path, Object body, String token, int expected) {
        store.checkWork(job);
        var reply = SetupWriteJournal.applies(path)
                ? store.setupWrites(job).send(path,body,key -> exchange(app,"POST",path,body,token,20000,-1,key))
                : exchange(app,"GET",path,body,token,20000,-1);
        if (!path.equals("/actuator/health")) store.event(job, "INITIALIZATION_HTTP", reply.status() == expected ? "PASSED" : "FAILED",
                Map.of("path", path, "expected", expected, "status", reply.status()));
        if (reply.status() != expected) throw new PreparationFailure("INITIALIZATION_HTTP_FAILED");
        return reply.body();
    }
    private CaseExecutor.Reply exchange(String app,String method,String path,Object body,String token,long timeoutMs,int caseIndex) {
        return exchange(app,method,path,body,token,timeoutMs,caseIndex,null);
    }
    private CaseExecutor.Reply exchange(String app,String method,String path,Object body,String token,long timeoutMs,int caseIndex,String idempotencyKey) {
        var env = new HashMap<String, String>();
        env.put("RUNNER_HTTP_PATH", path);
        env.put("RUNNER_HTTP_METHOD", method);
        if (caseIndex >= 0) env.put("RUNNER_HTTP_TRACE", "true");
        if (body != null) env.put("RUNNER_HTTP_BODY", JsonSupport.canonical(JsonSupport.tree(body)));
        if (token != null) env.put("RUNNER_HTTP_TOKEN", token);
        if(idempotencyKey!=null) env.put("RUNNER_HTTP_IDEMPOTENCY_KEY",idempotencyKey);
        var command = new ArrayList<>(List.of("docker", "exec"));
        env.keySet().stream().sorted().forEach(key -> { command.add("-e"); command.add(key); });
        command.addAll(List.of(app, "java", "-cp", "/runner", ContainerHttpProbe.class.getName()));
        String output = process.require(command, env, Duration.ofMillis(Math.min(20000,timeoutMs)), "CONTAINER_HTTP_FAILED");
        String encoded = output.lines().filter(line -> line.startsWith("AIOPS_HTTP_RESPONSE=")).findFirst()
                .orElseThrow(() -> new PreparationFailure("INVALID_HTTP_RESPONSE")).substring("AIOPS_HTTP_RESPONSE=".length());
        int separator = encoded.indexOf(':');
        int status = Integer.parseInt(encoded.substring(0, separator));
        String payload = new String(Base64.getDecoder().decode(encoded.substring(separator + 1)), StandardCharsets.UTF_8);
        var reply = new CaseExecutor.Reply(status, payload.isBlank() ? JsonSupport.tree("null") : JsonSupport.tree(payload));
        if (caseIndex >= 0) evidence.record(caseIndex, method, path, token != null, reply, output);
        return reply;
    }
    void validateCases() {
        var openapi = job.snapshot().path("projectVersion").path("openapi");
        for (var registered : job.snapshot().path("cases"))
            ExecutionPolicy.validate(registered.get("definition"), openapi);
    }
    record CaseRun(String outcome, List<CaseExecutor.Result> cases, String reason) {}

    CaseRun executeCases() {
        try {
            return runValidatedCases();
        } catch (ApiException control) { throw control; }
        catch (RuntimeException failure) {
            String reason = failure instanceof PreparationFailure p ? p.code() : "EXECUTION_ERROR";
            return new CaseRun("ERROR", List.of(), reason);
        }
    }
    JobManifest manifest() { return job; }
    Path archiveDirectory() { return archive; }
    List<InvestigationEvidence.Finding> retrieveKnowledge(int caseIndex, Duration remaining) {
        process.checkLease();
        if (knowledge == null) knowledge = new TaskKnowledgeReader(job, work.resolve("source"), archive, process);
        return knowledge.read("retrieve_knowledge", caseIndex, remaining);
    }
    void enableInvestigationEvidence() { investigationEvidence = true; }
    List<InvestigationEvidence.Finding> readEvidence(String tool, int caseIndex, Duration remaining) {
        process.checkLease();
        if (evidence == null) throw new IllegalStateException("Business evidence is not ready");
        return evidence.read(tool, caseIndex, remaining);
    }

    private CaseRun runValidatedCases() {
        var cases = job.snapshot().path("cases");
        var fixture = new ReservationFixture(process,mysql,userId,job.fixtureEpochSeconds());
        var steps = new ArrayList<JsonNode>();
        for (var registered : cases) {
            for (var step : registered.get("definition").get("steps")) steps.add(step.has("step") ? step.get("step") : step);
        }
        boolean needsPaid = steps.stream().anyMatch(com.agentops.aiopsagent.execution.TicketCase::needsFixture);
        boolean needsSession = steps.stream().filter(step -> !step.path("basicCheck").asBoolean(false)).anyMatch(step -> step.path("path").asString("").contains("/reservations")
                || step.path("path").asString("").equals("/sessions/{sessionId}/seat-layout")
                || step.path("probeId").asString("").equals("reservation-balance"));
        boolean needsReader = steps.stream().anyMatch(step -> step.path("type").asString().equals("readonlyProbe"));
        if("FIXTURE_READY".equals(checkpointPhase)) {
            fixture.restore(readerPassword,sessionId);
            fixture.paidIds(paidSessionId,paidZoneId);
        }
        else if("READY".equals(checkpointPhase)) {
            checkpoints.checkWork();
            saveRuntime("FIXTURE_START");
            if (needsSession || needsReader || needsPaid) sessionId=fixture.prepare(secrets.get("MYSQL_ROOT_PASSWORD"), needsSession);
            else if (investigationEvidence) {
                try { fixture.prepare(secrets.get("MYSQL_ROOT_PASSWORD"), false); }
                catch (PreparationFailure ignored) { /* HTTP-only cases can still execute. */ }
            }
            if (needsPaid) {
                fixture.preparePaid(secrets.get("MYSQL_ROOT_PASSWORD"));
                paidSessionId=fixture.paidSessionId(); paidZoneId=fixture.paidZoneId();
            }
            readerPassword=fixture.readerPassword();
            saveRuntime("FIXTURE_READY");
        }
        else throw CheckpointSecrets.unknown();
        process.checkTime();
        long session=sessionId;
        store.result(job, "businessFixture", Map.of("seedSha256",job.seedSha256(),"userId",userId,"sessionId",session,
                "fixtureEpochSeconds",job.fixtureEpochSeconds(),"paidSessionId",paidSessionId,"paidZoneId",paidZoneId));
        if (parent != null && (session != parent.sessionId || paidSessionId != parent.paidSessionId || paidZoneId != parent.paidZoneId))
            throw new PreparationFailure("REPRODUCTION_SEED_MISMATCH");
        if (investigationEvidence) evidence = new TaskEvidenceReader(job, archive, process, fixture, app, redis, rabbit);
        var initial = Map.of("initial-user",JsonSupport.tree((Object)bearer),"sessionId", JsonSupport.tree(session),
                "paidSessionId",JsonSupport.tree(paidSessionId),"paidZoneId",JsonSupport.tree(paidZoneId),
                "userId", JsonSupport.tree(userId),"username", JsonSupport.tree((Object)username),
                "password",JsonSupport.tree((Object)secrets.get("FIXTURE_PASSWORD")));
        long remaining=Math.max(0,Duration.ofMinutes(3).toMillis()-checkpoints.elapsedBusinessMillis());
        long deadline = process.deadlineFor(Duration.ofMillis(remaining));
        var results = new ArrayList<CaseExecutor.Result>();
        var requests=new StepRequests(checkpoints,vault,fixture);
        for (var registered : cases) {
            if (process.expired()) return new CaseRun("ERROR", List.copyOf(results), "REPRODUCTION_DEADLINE");
            int caseIndex = results.size();
            var target = new CaseExecutor.Target() {
                public CaseExecutor.Reply http(String method,String path,JsonNode body,String token,long ms) {
                    throw new IllegalStateException("Step position required");
                }
                public CaseExecutor.Reply http(int si,int participant,String method,String path,JsonNode body,String token,long ms) {
                    checkpoints.checkWork();
                    int trace=investigationEvidence ? caseIndex : -1;
                    if(method.equals("GET")) return exchange(app,method,path,body,token,ms,trace);
                    return requests.write(new AttemptCheckpoints.Position(caseIndex,si,participant),method,path,body,token,concurrentGroup(caseIndex,si),
                            key->exchange(app,method,path,body,token,ms,trace,key));
                }
                public JsonNode probe(String id,long ms) { checkpoints.checkWork(); return fixture.read(id,ms); }
            };
            var definition = registered.get("definition");
            var executor = new CaseExecutor(target,deadline,new CaseExecutor.Journal() {
                public CaseExecutor.Saved saved(int i) { return checkpoints.saved(caseIndex,i,vault); }
                public void start(int i) { store.startStep(job,caseIndex,i); }
                public void finish(int i,CaseExecutor.Step step,Map<String,JsonNode> bindings) {
                    store.finishStep(job,caseIndex,i,definition.path("caseId").asString(),definition.get("ruleRefs"),step,
                            vault.seal("bindings/"+caseIndex+"/"+i,bindings));
                }
            });
            results.add(executor.run(definition, initial));
        }
        if (process.expired()) return new CaseRun("ERROR", List.copyOf(results), "REPRODUCTION_DEADLINE");
        String outcome = List.of("ERROR","FAIL","TIMEOUT","INCONCLUSIVE").stream()
                .filter(state -> results.stream().anyMatch(r -> r.outcome().equals(state))).findFirst().orElse("PASS");
        return new CaseRun(outcome, List.copyOf(results), null);
    }
    private static String secret() { byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes); return Base64.getEncoder().encodeToString(bytes); }
    private String redact(String text) {
        for (var value : secrets.values()) text = text.replace(value, "[REDACTED]");
        return text.replaceAll("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+", "[REDACTED_JWT]");
    }
    void archive() throws Exception {
        var snapshot=store.view(job.taskId(), job.attemptId());
        archive(snapshot);
        if ("CLEANING".equals(snapshot.state())) {
            String existing=store.sealHash(job.attemptId());
            if (existing==null) store.recordSeal(job,AttemptArchive.seal(archive,snapshot));
            else AttemptArchive.verify(archive,job.taskId(),job.attemptId(),existing);
        }
    }
    void archive(PreparationStore.View snapshot) throws Exception {
        process.checkLease();
        RunnerFiles.json(archive.resolve("preparation.json"), snapshot);
    }
    void diagnostics() {
        var collector = parent == null ? process : process.withoutDeadline();
        for (var resource : store.resources(job.attemptId())) {
            if (!resource.kind().equals("container") || resource.resourceId() == null) continue;
            try {
                var result = collector.run(List.of("docker", "logs", "--tail", "200", resource.resourceId()), Map.of(), Duration.ofSeconds(10));
                if (result.exitCode() == 0) Files.writeString(archive.resolve(resource.name() + ".log"), redact(result.output()));
            } catch (Exception ignored) { /* The preparation failure remains durable even if diagnostics are unavailable. */ }
        }
    }
    void cleanup() {
        var owner = parent == null ? docker : new OwnedDocker(job, store, process.withoutDeadline());
        try {
            owner.cleanup();
            RunnerFiles.removeAttempt(work.getParent().getParent(),job.taskId(),job.attemptId());
        } catch(java.io.IOException failure) { throw new PreparationFailure("WORKSPACE_CLEANUP_FAILED"); }
        finally { secrets.clear(); bearer = null; }
    }
}
