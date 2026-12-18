package com.agentops.aiopsagent.search;

import java.io.IOException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.json.JsonMapper;

/** One task's bounded search session. Uncertain calls retain their reserved request slot. */
public final class SearchSession {
    public interface Transport {
        Response request(URI uri, String body, String credential) throws IOException;
    }
    public record Response(int status, String body, String location) {}
    public record Reference(String id, String title, String url, String finalUrl, String excerpt,
            String contentHash, Instant retrievedAt, String publishedAt, String component, String applicableVersion,
            String verificationStatus, boolean truncated) {}
    public record Result(boolean success, List<Reference> data, String source, Instant queryTime, String errorCode) {}
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final BooleanSupplier applicationEnabled;
    private final BooleanSupplier taskEnabled;
    private final String key;
    private final Set<String> domains;
    private final Transport transport;
    private final int maxRequests;
    private final Instant deadline;
    private final Runnable reserveSearchCost;
    private final Map<String, Reference> references = new LinkedHashMap<>();
    private int requests;

    public SearchSession(BooleanSupplier applicationEnabled, BooleanSupplier taskEnabled, String key,
            Set<String> domains, Transport transport, int maxRequests, Instant deadline) {
        this(applicationEnabled, taskEnabled, key, domains, transport, maxRequests, deadline, () -> {});
    }

    public SearchSession(BooleanSupplier applicationEnabled, BooleanSupplier taskEnabled, String key,
            Set<String> domains, Transport transport, int maxRequests, Instant deadline, Runnable reserveSearchCost) {
        this.applicationEnabled = applicationEnabled;
        this.taskEnabled = taskEnabled;
        this.key = key;
        this.domains = Set.copyOf(domains);
        this.transport = transport;
        this.maxRequests = maxRequests;
        this.deadline = deadline;
        this.reserveSearchCost = reserveSearchCost;
    }

    public List<String> registeredTools() {
        return enabled() ? List.of("search_web", "read_web_page") : List.of();
    }

    public synchronized int requests() { return requests; }

    private boolean enabled() { return applicationEnabled.getAsBoolean() && taskEnabled.getAsBoolean(); }

    public synchronized Result search(String query, String component, String version, int limit) {
        if (!enabled()) return failure("DISABLED");
        // Only public technical terms are accepted by this P0 entry point.
        if (query == null || !query.matches("[\\p{L}\\p{N} ._-]{1,80}") || query.isBlank()
                || query.matches("(?is).*(password|secret|token|authorization|sk-|localhost|[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+).*")
                || limit < 1 || limit > 5) return failure("INVALID_QUERY");
        if (key == null || key.isBlank()) return failure("MISSING_CREDENTIAL");
        String scopedQuery = query + " " + domains.stream().sorted().map(domain -> "site:" + domain)
                .collect(java.util.stream.Collectors.joining(" OR "));
        if (scopedQuery.length() > 128) return failure("INVALID_QUERY");
        try {
            reserve(true);
            var response = transport.request(URI.create("https://api.deepseek.com/v1/tools/search"),
                    JSON.writeValueAsString(Map.of("query", scopedQuery, "count", limit, "need_content", false)), key);
            if (response.status() != 200) return failure("HTTP_" + response.status());
            var items = JSON.readTree(response.body()).path("results");
            if (!items.isArray()) return failure("INVALID_RESPONSE");
            var result = new ArrayList<Reference>();
            for (var item : items) {
                String address = item.path("url").asString("");
                if (address.length() > 2048) continue;
                URI uri;
                try {
                    uri = URI.create(address);
                    PublicWebClient.validateUri(uri, domains);
                }
                catch (IllegalArgumentException rejected) { continue; }
                String summary = item.path("summary").asString("");
                String date = item.path("date").asString(null);
                var ref = new Reference(UUID.randomUUID().toString(), clip(item.path("title").asString(""), 256),
                        uri.toString(), null, clip(summary, 1000), null, Instant.now(),
                        date == null ? null : clip(date, 40), component, null, "SUMMARY_ONLY", summary.length() > 1000);
                references.put(ref.id(), ref);
                result.add(ref);
                if (result.size() == limit) break;
            }
            return success(result);
        } catch (SocketTimeoutException timeout) {
            return failure("TIMEOUT");
        } catch (IOException failure) {
            return failure("NETWORK_ERROR");
        } catch (IllegalStateException limitReached) {
            return failure(limitReached.getMessage());
        } catch (RuntimeException invalid) {
            return failure("INVALID_RESPONSE");
        }
    }

    public synchronized Result read(String resultId) {
        if (!enabled()) return failure("DISABLED");
        var ref = references.get(resultId);
        if (ref == null) return failure("UNKNOWN_REFERENCE");
        if ("BODY_READ".equals(ref.verificationStatus())) return success(List.of(ref));
        try {
            URI uri = URI.create(ref.url());
            for (int redirects = 0; redirects <= 3; redirects++) {
                PublicWebClient.validateUri(uri, domains);
                reserve(false);
                var response = transport.request(uri, null, null);
                if (response.status() >= 300 && response.status() < 400 && response.location() != null) {
                    uri = uri.resolve(response.location());
                    continue;
                }
                if (response.status() != 200) return failure("HTTP_" + response.status());
                String text = response.body().replaceAll("(?is)<(script|style)\\b[^>]*>.*?</\\1>", "")
                        .replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
                if (text.isBlank()) return failure("EMPTY_PAGE");
                boolean truncated = text.length() > 8000;
                String excerpt = text.substring(0, Math.min(text.length(), 8000));
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(excerpt.getBytes(StandardCharsets.UTF_8)));
                var read = new Reference(ref.id(), ref.title(), ref.url(), uri.toString(), excerpt, hash,
                        Instant.now(), ref.publishedAt(), ref.component(), ref.applicableVersion(), "BODY_READ", truncated);
                references.put(ref.id(), read);
                return success(List.of(read));
            }
            return failure("REDIRECT_LIMIT");
        } catch (SocketTimeoutException timeout) { return failure("TIMEOUT"); }
        catch (IOException failure) { return failure("NETWORK_ERROR"); }
        catch (IllegalArgumentException invalid) { return failure("URL_REJECTED"); }
        catch (IllegalStateException limitReached) { return failure(limitReached.getMessage()); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private void reserve(boolean paidSearch) {
        if (!enabled()) throw new IllegalStateException("DISABLED");
        if (Instant.now().isAfter(deadline)) throw new IllegalStateException("DEADLINE");
        if (requests >= maxRequests) throw new IllegalStateException("REQUEST_LIMIT");
        if (paidSearch) reserveSearchCost.run();
        requests++;
    }
    private static String clip(String value, int maximum) {
        return value.substring(0, Math.min(value.length(), maximum));
    }
    private Result success(List<Reference> data) { return new Result(true, List.copyOf(data), "external_web", Instant.now(), null); }
    private Result failure(String code) { return new Result(false, List.of(), "external_web", Instant.now(), code); }
}
