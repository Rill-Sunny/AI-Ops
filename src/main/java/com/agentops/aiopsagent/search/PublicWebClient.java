package com.agentops.aiopsagent.search;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

/** Resolves and validates the actual connection addresses, with redirects disabled. */
public final class PublicWebClient implements SearchSession.Transport {
    private final Set<String> hosts;
    private final Duration timeout;
    private final int replayPort;

    public PublicWebClient(Set<String> hosts, Duration timeout) {
        this(hosts, timeout, 0);
    }

    private PublicWebClient(Set<String> hosts, Duration timeout, int replayPort) {
        this.hosts = Set.copyOf(hosts);
        this.timeout = timeout;
        this.replayPort = replayPort;
    }

    public static PublicWebClient replay(Set<String> hosts, Duration timeout, int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid search replay port");
        return new PublicWebClient(hosts, timeout, port);
    }

    public static boolean publicAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        if (bytes.length == 16) {
            return (bytes[0] & 0xe0) == 0x20; // Global unicast only.
        }
        int a = bytes[0] & 255, b = bytes[1] & 255;
        return a != 0 && a < 224 && !(a == 100 && b >= 64 && b <= 127)
                && !(a == 198 && (b == 18 || b == 19))
                && !(a == 192 && (b == 0 || b == 2)) && !(a == 198 && b == 51)
                && !(a == 203 && b == 0);
    }

    public static void validateUri(URI uri, Set<String> hosts) {
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || !hosts.contains(uri.getHost())
                || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IllegalArgumentException("URL outside registered public sources");
        }
    }

    @Override
    public SearchSession.Response request(URI uri, String body, String credential) throws IOException {
        validateUri(uri, hosts);
        var dns = new SystemDefaultDnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                var addresses = super.resolve(host);
                for (var address : addresses) {
                    if (!publicAddress(address)) {
                        throw new UnknownHostException("Nonpublic destination rejected");
                    }
                }
                return addresses;
            }
        };
        var builder = PoolingHttpClientConnectionManagerBuilder.create();
        if (replayPort == 0) builder.setDnsResolver(dns);
        var manager = builder.build();
        var config = RequestConfig.custom().setConnectTimeout(Timeout.ofMilliseconds(timeout.toMillis()))
                .setResponseTimeout(Timeout.ofMilliseconds(timeout.toMillis())).build();
        try (var client = HttpClients.custom().setConnectionManager(manager).setDefaultRequestConfig(config)
                .disableRedirectHandling().disableAutomaticRetries().build()) {
            URI target = uri;
            if (replayPort != 0) {
                String path = body == null ? "/page?url=" + URLEncoder.encode(uri.toString(), StandardCharsets.UTF_8) : "/search";
                target = URI.create("http://127.0.0.1:" + replayPort + path);
            }
            var request = body == null ? new HttpGet(target) : new HttpPost(target);
            request.setHeader("User-Agent", "aiops-agent-p0/1");
            if (body != null) {
                if (!"api.deepseek.com".equals(uri.getHost())) {
                    throw new IllegalArgumentException("Credential destination rejected");
                }
                if (replayPort == 0) request.setHeader("Authorization", "Bearer " + credential);
                request.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
            }
            var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            var timedOut = new java.util.concurrent.atomic.AtomicBoolean();
            var cancellation = timer.schedule(() -> {
                timedOut.set(true);
                request.cancel();
            }, timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            try {
                return client.execute(request, response -> {
                    String location = response.getFirstHeader("Location") == null ? null
                            : response.getFirstHeader("Location").getValue();
                    if (response.getEntity() == null) {
                        return new SearchSession.Response(response.getCode(), "", location);
                    }
                    try (var stream = response.getEntity().getContent()) {
                        byte[] bytes = stream.readNBytes(512_001);
                        if (bytes.length > 512_000) {
                            throw new IOException("Response size limit exceeded");
                        }
                        return new SearchSession.Response(response.getCode(), new String(bytes, StandardCharsets.UTF_8), location);
                    }
                });
            } catch (IOException failure) {
                if (timedOut.get()) throw new java.net.SocketTimeoutException("Public request deadline exceeded");
                throw failure;
            } finally {
                cancellation.cancel(false);
                timer.shutdownNow();
            }
        }
    }
}
