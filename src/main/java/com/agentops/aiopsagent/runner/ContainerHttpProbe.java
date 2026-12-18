package com.agentops.aiopsagent.runner;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

/** JDK-only helper copied into the application image; requests stay inside the isolated network. */
public final class ContainerHttpProbe {
    private ContainerHttpProbe() {}
    public static final String MISSING_ID = "900000000";
    private static final Set<String> BASIC_OPERATIONS = loadOperations();
    private static Set<String> loadOperations() {
        try (var in = ContainerHttpProbe.class.getResourceAsStream("/runner/las-operations.txt")) {
            if (in == null) throw new IllegalStateException("Missing LAS operation inventory");
            return Set.copyOf(new java.io.BufferedReader(new java.io.InputStreamReader(in,
                    java.nio.charset.StandardCharsets.UTF_8)).lines().toList());
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }
    public static boolean basicTemplate(String method, String path) {
        return !path.startsWith("/auth/") && BASIC_OPERATIONS.contains(method + " " + path);
    }
    public static String missingFixturePath(String template) {
        return template.replaceAll("\\{[A-Za-z][A-Za-z0-9]*}", MISSING_ID);
    }
    static boolean basicRequest(String method, String path, String body, String token) {
        if (body != null || path.startsWith("/auth/")) return false;
        if (token != null && !(path.startsWith("/publisher/") || path.startsWith("/admin/"))) return false;
        String operation = method + " " + path;
        return BASIC_OPERATIONS.stream().anyMatch(template -> missingFixturePath(template).equals(operation));
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("query-metrics")) {
            var password = java.util.Objects.requireNonNull(System.getenv("METRICS_PASSWORD"));
            var credentials = ("prometheus:" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:9091/actuator/metrics/jvm.memory.used"))
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (var stream = response.body()) {
                    byte[] data = stream.readNBytes(65537);
                    if (response.statusCode() != 200 || data.length > 65536) throw new IllegalStateException("Metric unavailable");
                    System.out.println("AIOPS_METRIC=" + Base64.getEncoder().encodeToString(data));
                }
            }
            return;
        }
        String path = System.getenv("RUNNER_HTTP_PATH");
        String method = System.getenv("RUNNER_HTTP_METHOD");
        if (method == null) method = path.startsWith("/auth/") ? "POST" : "GET";
        boolean allowed = switch(method) {
            case "GET" -> Set.of("/actuator/health","/users/me").contains(path) || path.matches("/(?:activities|ticket-orders)/[1-9][0-9]{0,17}")
                    || path.matches("/sessions/[1-9][0-9]{0,17}/seat-layout");
            case "POST" -> Set.of("/auth/register","/auth/login","/ticket-orders","/ticket-refunds").contains(path) ||
                    path.matches("/ticket-orders/[1-9][0-9]{0,17}/(?:pay|cancel)|/ticket-refunds/[1-9][0-9]{0,17}/process") ||
                    path.matches("/sessions/[1-9][0-9]{0,17}/reservations|/reservations/[1-9][0-9]{0,17}/cancel");
            default -> false;
        };
        if (!allowed && !basicRequest(method, path, System.getenv("RUNNER_HTTP_BODY"), System.getenv("RUNNER_HTTP_TOKEN"))) {
            throw new IllegalArgumentException("Unsupported preparation endpoint");
        }
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8080" + path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
        String body = System.getenv("RUNNER_HTTP_BODY");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        String token = System.getenv("RUNNER_HTTP_TOKEN");
        if (token != null) request.header("Authorization", "Bearer " + token);
        String idempotencyKey=System.getenv("RUNNER_HTTP_IDEMPOTENCY_KEY");
        if (idempotencyKey!=null) request.header("Idempotency-Key",UUID.fromString(idempotencyKey).toString());
        boolean trace = "true".equals(System.getenv("RUNNER_HTTP_TRACE"));
        String traceId = UUID.randomUUID().toString().replace("-", "");
        String spanId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        if (trace) request.header("traceparent", "00-" + traceId + "-" + spanId + "-01");
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            Instant started = Instant.now();
            long tick = System.nanoTime();
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                byte[] bytes = input.readNBytes(100_001);
                if (bytes.length > 100_000) throw new IllegalStateException("Response too large");
                if (trace) {
                    long micros = (System.nanoTime() - tick) / 1000;
                    String requestId = response.headers().firstValue("X-Request-ID").filter(value ->
                            value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")).orElse("-");
                    System.out.println("AIOPS_HTTP_SPAN=" + traceId + " " + spanId + " " + requestId + " " + started + " " + micros);
                }
                System.out.println("AIOPS_HTTP_RESPONSE=" + response.statusCode() + ":" + Base64.getEncoder().encodeToString(bytes));
            }
        }
    }
}
