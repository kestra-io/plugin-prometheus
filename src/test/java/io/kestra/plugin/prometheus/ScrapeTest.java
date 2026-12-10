package io.kestra.plugin.prometheus;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLHandshakeException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.BasicAuthConfiguration;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.http.client.configurations.SslOptions;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.serializers.FileSerde;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.*;

@KestraTest
public class ScrapeTest {
    @Inject
    RunContextFactory runContextFactory;

    private WireMockServer server;

    @BeforeEach
    void startServer() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    private Scrape.ScrapeBuilder<?, ?> task() {
        return Scrape.builder().url(Property.ofValue(server.baseUrl() + "/metrics"));
    }

    private void respond(String body) {
        server.stubFor(get(urlEqualTo("/metrics")).willReturn(ok(body).withHeader("Content-Type", "text/plain; version=0.0.4")));
    }

    @Test
    void storesSamplesAndReturnsOnlyUriAndCountByDefault() throws Exception {
        respond("""
            # HELP requests_total Requests processed
            # TYPE requests_total counter
            requests_total{method="GET"} 12 1700000000000
            # TYPE latency histogram
            latency_bucket{le="+Inf"} 2
            latency_sum 4
            latency_count 2
            # TYPE duration summary
            duration{quantile="0.5"} 3
            duration_sum 6
            duration_count 2
            # TYPE temperature gauge
            temperature NaN
            other +Inf
            negative -Inf
            """);
        var context = runContextFactory.of();
        var output = task().build().run(context);
        assertEquals(10, output.getCount());
        assertNotNull(output.getUri());
        assertNull(output.getSamples());
        assertNull(output.getSample());
        var records = new ArrayList<Object>();
        try (var input = context.storage().getFile(output.getUri())) {
            FileSerde.read(input, records::add);
        }
        assertEquals(10, records.size());
        var first = (Map<?, ?>) records.getFirst();
        assertEquals("requests_total", first.get("name"));
        assertEquals("COUNTER", first.get("type"));
        assertEquals(Map.of("method", "GET"), first.get("labels"));
        assertEquals(12.0, ((Number) first.get("value")).doubleValue());
        assertEquals(1700000000000L, ((Number) first.get("timestamp")).longValue());
        assertEquals("Requests processed", first.get("help"));
        assertEquals("HISTOGRAM", ((Map<?, ?>) records.get(1)).get("type"));
        assertEquals("SUMMARY", ((Map<?, ?>) records.get(4)).get("type"));
        assertTrue(Double.isNaN(((Number) ((Map<?, ?>) records.get(7)).get("value")).doubleValue()));
        assertEquals(Double.POSITIVE_INFINITY, ((Number) ((Map<?, ?>) records.get(8)).get("value")).doubleValue());
        assertEquals(Double.NEGATIVE_INFINITY, ((Number) ((Map<?, ?>) records.get(9)).get("value")).doubleValue());
        server.verify(getRequestedFor(urlEqualTo("/metrics")).withHeader("Accept", equalTo("text/plain; version=0.0.4")));
    }

    @Test
    void fetchModesAndPrefixReturnExpectedRecords() throws Exception {
        respond("skip 1\nkeep_a{label=\"a\\\"b\"} 2\nkeep_b 3\n");
        var fetched = task().fetchType(Property.ofValue(FetchType.FETCH)).namePrefix(Property.ofValue("keep_")).build().run(runContextFactory.of());
        assertEquals(2, fetched.getCount());
        assertEquals(List.of("keep_a", "keep_b"), fetched.getSamples().stream().map(row -> row.get("name")).toList());
        assertEquals(Map.of("label", "a\"b"), fetched.getSamples().getFirst().get("labels"));
        assertNull(fetched.getUri());
        var first = task().fetchType(Property.ofValue(FetchType.FETCH_ONE)).namePrefix(Property.ofValue("keep_")).build().run(runContextFactory.of());
        assertEquals(2, first.getCount());
        assertEquals("keep_a", first.getSample().get("name"));
        assertNull(first.getSamples());
        var empty = task().fetchType(Property.ofValue(FetchType.FETCH)).namePrefix(Property.ofValue("missing_")).build().run(runContextFactory.of());
        assertEquals(0, empty.getCount());
        assertTrue(empty.getSamples().isEmpty());
    }

    @Test
    void sendsBasicBearerAndCustomHeaders() throws Exception {
        respond("m 1\n");
        task().username(Property.ofValue("user")).password(Property.ofValue("pass")).build().run(runContextFactory.of());
        server.verify(getRequestedFor(urlEqualTo("/metrics")).withHeader("Authorization", equalTo("Basic dXNlcjpwYXNz")));
        task().bearerToken(Property.ofValue("test-token")).build().run(runContextFactory.of());
        server.verify(getRequestedFor(urlEqualTo("/metrics")).withHeader("Authorization", equalTo("Bearer test-token")));
        task().headers(Property.ofValue(Map.of("Authorization", "Bearer header-token", "X-Custom", "custom"))).build().run(runContextFactory.of());
        server.verify(getRequestedFor(urlEqualTo("/metrics")).withHeader("Authorization", equalTo("Bearer header-token")).withHeader("X-Custom", equalTo("custom")));
    }

    @Test
    void preservesEndpointAuthenticationWhenOptionsAreSet() throws Exception {
        respond("m 1\n");
        var configuration = HttpConfiguration.builder().build();
        task().options(configuration).build().run(runContextFactory.of());
        server.verify(getRequestedFor(urlEqualTo("/metrics")).withHeader("Authorization", absent()));
        server.resetRequests();
        task().options(configuration).bearerToken(Property.ofValue("test-token")).build().run(runContextFactory.of());
        server.verify(getRequestedFor(urlEqualTo("/metrics")).withHeader("Authorization", equalTo("Bearer test-token")));
    }

    @Test
    void rejectsBlankBearerTokenBeforeMakingRequest() {
        for (var token : List.of("", "   ")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> task().bearerToken(Property.ofValue(token)).build().run(runContextFactory.of()));
            assertTrue(failure.getMessage().contains("bearerToken rendered to an empty value"));
        }
        server.verify(0, getRequestedFor(urlEqualTo("/metrics")));
    }

    @Test
    void honorsHttpProxyOptions() throws Exception {
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requested = new AtomicReference<URI>();
        proxy.createContext("/metrics", exchange ->
        {
            try (exchange) {
                requested.set(exchange.getRequestURI());
                var body = "m 1\n".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        proxy.start();
        try {
            var target = "http://127.0.0.1:1/metrics";
            var configuration = HttpConfiguration.builder()
                .proxy(
                    ProxyConfiguration.builder()
                        .type(Property.ofValue(Proxy.Type.HTTP))
                        .address(Property.ofValue("127.0.0.1"))
                        .port(Property.ofValue(proxy.getAddress().getPort()))
                        .build()
                )
                .build();
            var output = Scrape.builder().url(Property.ofValue(target)).options(configuration).build().run(runContextFactory.of());
            assertEquals(1, output.getCount());
            assertEquals(URI.create(target), requested.get());
        } finally {
            proxy.stop(0);
        }
    }

    @Test
    void onlyExplicitTrueDisablesCertificateVerification() throws Exception {
        var httpsServer = new WireMockServer(options().dynamicPort().dynamicHttpsPort());
        httpsServer.start();
        try {
            httpsServer.stubFor(get(urlEqualTo("/metrics")).willReturn(ok("m 1\n")));
            var httpsTask = Scrape.builder().url(Property.ofValue("https://localhost:" + httpsServer.httpsPort() + "/metrics"));
            var secure = HttpConfiguration.builder().ssl(SslOptions.builder().insecureTrustAllCertificates(Property.ofValue(false)).build()).build();
            var failure = assertThrows(Exception.class, () -> httpsTask.options(secure).build().run(runContextFactory.of()));
            assertTrue(hasCause(failure, SSLHandshakeException.class), messages(failure));
            var insecure = HttpConfiguration.builder().ssl(SslOptions.builder().insecureTrustAllCertificates(Property.ofValue(true)).build()).build();
            assertEquals(1, httpsTask.options(insecure).build().run(runContextFactory.of()).getCount());
            httpsServer.verify(1, getRequestedFor(urlEqualTo("/metrics")));
        } finally {
            httpsServer.stop();
        }
    }

    @Test
    void rejectsInvalidOptionsBeforeMakingRequest() {
        for (var invalid : List.of(
            task().options(
                HttpConfiguration.builder()
                    .auth(BasicAuthConfiguration.builder().username(Property.ofValue("user")).password(Property.ofValue("pass")).build())
                    .build()
            ).build(),
            task().options(HttpConfiguration.builder().logs(new HttpConfiguration.LoggingType[] { HttpConfiguration.LoggingType.REQUEST_HEADERS }).build()).build(),
            task().requestTimeout(Property.ofValue(Duration.ZERO)).build(),
            task().maxSamples(Property.ofValue(0)).build(),
            task().maxSamples(Property.ofValue(1_000_001)).build(),
            task().requestTimeout(Property.ofValue(Duration.ofMinutes(5).plusSeconds(1))).build(),
            task().fetchType(Property.ofValue(FetchType.NONE)).build(),
            task().username(Property.ofValue("user")).build(),
            task().bearerToken(Property.ofValue("token")).headers(Property.ofValue(Map.of("authorization", "other"))).build(),
            task().headers(Property.ofValue(Map.of("X-Test", "one", "x-test", "two"))).build(),
            Scrape.builder().build(),
            Scrape.builder().url(Property.ofValue(" ")).build(),
            Scrape.builder().url(Property.ofValue("file:///tmp/file")).build()
        )) {
            assertThrows(IllegalArgumentException.class, () -> invalid.run(runContextFactory.of()));
        }
        server.verify(0, getRequestedFor(urlEqualTo("/metrics")));
    }

    @Test
    void rejectsMalformedAndEmptyResponses() {
        respond("good 1\nbroken not-a-number\n");
        var malformed = assertThrows(Exception.class, () -> task().build().run(runContextFactory.of()));
        assertTrue(messages(malformed).contains("line 2"));
        server.resetAll();
        respond("");
        var empty = assertThrows(Exception.class, () -> task().build().run(runContextFactory.of()));
        assertTrue(messages(empty).contains("no samples"));
    }

    @Test
    void rejectsNonSuccessWithoutEchoingSensitiveBodyOrFollowingRedirects() {
        server.stubFor(get(urlEqualTo("/metrics")).willReturn(aResponse().withStatus(500).withBody("sensitive-response")));
        var failure = assertThrows(Exception.class, () -> task().build().run(runContextFactory.of()));
        assertTrue(messages(failure).contains("HTTP 500"));
        assertFalse(messages(failure).contains("sensitive-response"));
        server.resetAll();
        server.stubFor(get(urlEqualTo("/metrics")).willReturn(aResponse().withStatus(302).withHeader("Location", server.baseUrl() + "/redirect")));
        server.stubFor(get(urlEqualTo("/redirect")).willReturn(ok("other 1\n")));
        var configuration = HttpConfiguration.builder()
            .followRedirects(Property.ofValue(true))
            .allowFailed(Property.ofValue(false))
            .allowedResponseCodes(Property.ofValue(List.of(200)))
            .build();
        var redirect = assertThrows(Exception.class, () -> task().options(configuration).bearerToken(Property.ofValue("test-token")).build().run(runContextFactory.of()));
        assertTrue(messages(redirect).contains("HTTP 302"));
        assertTrue(messages(redirect).contains("redirects are not followed; use the final exporter URL"));
        server.verify(0, getRequestedFor(urlEqualTo("/redirect")));
    }

    @Test
    void rejectsInvalidUtf8() {
        server.stubFor(
            get(urlEqualTo("/metrics")).willReturn(
                aResponse().withStatus(200)
                    .withBody(new byte[] { 'm', '{', 'a', '=', '"', (byte) 0xC3, '(', '"', '}', ' ', '1', '\n' })
            )
        );
        var failure = assertThrows(Exception.class, () -> task().build().run(runContextFactory.of()));
        assertTrue(messages(failure).contains("not valid UTF-8"));
    }

    @Test
    void honorsReadIdleTimeout() {
        server.stubFor(get(urlEqualTo("/metrics")).willReturn(ok("m 1\n").withFixedDelay(3000)));
        var configuration = HttpConfiguration.builder()
            .timeout(TimeoutConfiguration.builder().readIdleTimeout(Property.ofValue(Duration.ofSeconds(30))).build())
            .build();
        var failure = assertThrows(Exception.class, () -> task().options(configuration).requestTimeout(Property.ofValue(Duration.ofSeconds(1))).build().run(runContextFactory.of()));
        assertTrue(hasCause(failure, SocketTimeoutException.class), messages(failure));
        server.verify(getRequestedFor(urlEqualTo("/metrics")));
    }

    @Test
    void respectsSampleLimitIncludingFilteredSamples() throws Exception {
        respond("m 1\n");
        assertEquals(1, task().maxSamples(Property.ofValue(1)).build().run(runContextFactory.of()).getCount());
        assertEquals(1, task().maxSamples(Property.ofValue(1_000_000)).build().run(runContextFactory.of()).getCount());
        server.resetAll();
        respond("m 1\nn 2\n");
        var failure = assertThrows(
            Exception.class, () -> task().maxSamples(Property.ofValue(1))
                .namePrefix(Property.ofValue("missing_")).build().run(runContextFactory.of())
        );
        assertTrue(messages(failure).contains("Sample limit of 1 exceeded at line 2"));
        assertTrue(messages(failure).contains("including filtered samples"));
    }

    @Test
    void storesEmptyMatchingResult() throws Exception {
        respond("m 1\n");
        var context = runContextFactory.of();
        var output = task().namePrefix(Property.ofValue("missing_")).build().run(context);
        assertEquals(0, output.getCount());
        assertNotNull(output.getUri());
        assertNull(output.getSamples());
        assertNull(output.getSample());
        var records = new ArrayList<Object>();
        try (var input = context.storage().getFile(output.getUri())) {
            FileSerde.read(input, records::add);
        }
        assertTrue(records.isEmpty());
    }

    @Test
    void rejectsOpenMetricsInsteadOfMisinterpretingTimestamps() {
        server.stubFor(
            get(urlEqualTo("/metrics")).willReturn(
                ok("m 1 1700000000\n# EOF\n").withHeader("Content-Type", "application/openmetrics-text; version=1.0.0")
            )
        );
        var failure = assertThrows(Exception.class, () -> task().build().run(runContextFactory.of()));
        assertTrue(messages(failure).contains("OpenMetrics is not supported"));
    }

    @Test
    void boundsRepeatedHelpInFetchButNotUnemittedFetchOneRows() throws Exception {
        var body = new StringBuilder("# HELP m ").append("a".repeat(512 * 1024)).append('\n');
        for (var i = 0; i < 129; i++) {
            body.append("m{id=\"").append(i).append("\"} 1\n");
        }
        respond(body.toString());
        var failure = assertThrows(Exception.class, () -> task().fetchType(Property.ofValue(FetchType.FETCH)).build().run(runContextFactory.of()));
        assertTrue(messages(failure).contains("repeated HELP text"));
        var first = task().fetchType(Property.ofValue(FetchType.FETCH_ONE)).build().run(runContextFactory.of());
        assertEquals(129, first.getCount());
        assertEquals("m", first.getSample().get("name"));
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        for (var cause = throwable; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static String messages(Throwable throwable) {
        var result = new StringBuilder();
        for (var cause = throwable; cause != null; cause = cause.getCause()) {
            result.append(cause.getMessage()).append('\n');
        }
        return result.toString();
    }
}
