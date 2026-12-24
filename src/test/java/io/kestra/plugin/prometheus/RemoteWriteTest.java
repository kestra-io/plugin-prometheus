package io.kestra.plugin.prometheus;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.xerial.snappy.Snappy;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.serializers.FileSerde;
import io.kestra.core.utils.IdUtils;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@WireMockTest
class RemoteWriteTest {
    private static final String PATH = "/api/v1/write";

    @Inject
    private RunContextFactory runContextFactory;

    @Test
    void inlineListSendsAValidWriteRequest(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(noContent()));

        var labels = new LinkedHashMap<String, Object>();
        labels.put("zone", "eu");
        labels.put("app", "kestra");
        labels.put("empty", "");

        RemoteWrite.Output output = task(wm)
            .from(
                List.of(
                    Map.of("name", "requests_total", "labels", labels, "value", "12.5", "timestamp", 2000),
                    Map.of("name", "requests_total", "labels", labels, "value", 10, "timestamp", "1970-01-01T00:00:01Z"),
                    Map.of("name", "up", "value", "+Inf", "timestamp", 3000)
                )
            )
            .build()
            .run(runContextFactory.of());

        assertThat(output.getCount(), is(3L));
        assertThat(output.getRequests(), is(1));

        LoggedRequest request = findAll(postRequestedFor(urlEqualTo(PATH))).getFirst();
        assertThat(request.getHeader("Content-Encoding"), is("snappy"));
        assertThat(request.header("Content-Type").values(), contains(startsWith("application/x-protobuf")));
        assertThat(request.getHeader("X-Prometheus-Remote-Write-Version"), is("0.1.0"));
        assertThat(request.header("User-Agent").values(), contains(startsWith("kestra-plugin-prometheus")));

        List<Series> series = decode(request.getBody());
        assertThat(series, hasSize(2));

        // Labels are sorted by name, include __name__, and drop the empty one; samples are in timestamp order.
        assertThat(series.get(0).labels(), contains("__name__=requests_total", "app=kestra", "zone=eu"));
        assertThat(series.get(0).samples(), contains("10.0@1000", "12.5@2000"));
        assertThat(series.get(1).labels(), contains("__name__=up"));
        assertThat(series.get(1).samples(), contains("Infinity@3000"));
    }

    @Test
    void storedFileIsSentInBatches(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(ok()));

        RunContext runContext = runContextFactory.of();
        File file = Files.createTempFile("samples", ".ion").toFile();
        try (OutputStream out = new FileOutputStream(file)) {
            for (int i = 0; i < 5; i++) {
                FileSerde.write(out, Map.of("name", "rows_total", "labels", Map.of("table", "orders"), "value", i, "timestamp", 1000L * (i + 1)));
            }
        }
        URI uri = runContext.storage().putFile(file);

        RemoteWrite.Output output = task(wm)
            .from(uri.toString())
            .batchSize(Property.ofValue(2))
            .build()
            .run(runContext);

        assertThat(output.getCount(), is(5L));
        assertThat(output.getRequests(), is(3));

        var sent = new ArrayList<String>();
        for (LoggedRequest request : findAll(postRequestedFor(urlEqualTo(PATH)))) {
            decode(request.getBody()).forEach(s -> sent.addAll(s.samples()));
        }
        assertThat(sent, contains("0.0@1000", "1.0@2000", "2.0@3000", "3.0@4000", "4.0@5000"));
    }

    @Test
    void timestampDefaultsToTheTaskStart(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(noContent()));

        long before = System.currentTimeMillis();
        task(wm).from(Map.of("name", "flow_heartbeat", "value", 1)).build().run(runContextFactory.of());
        long after = System.currentTimeMillis();

        String sample = decode(findAll(postRequestedFor(urlEqualTo(PATH))).getFirst().getBody()).getFirst().samples().getFirst();
        long timestamp = Long.parseLong(sample.substring(sample.indexOf('@') + 1));
        assertThat(timestamp, allOf(greaterThanOrEqualTo(before), lessThanOrEqualTo(after)));
    }

    @Test
    void timestampDefaultsToTheTaskRunStartAcrossAttempts(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(noContent()));

        var taskRunStart = Instant.parse("2026-01-01T00:00:00Z");
        var runContext = runContextFactory.of(Map.of("taskrun", Map.of("id", IdUtils.create(), "startDate", taskRunStart)));
        task(wm).from(Map.of("name", "flow_heartbeat", "value", 1)).build().run(runContext);

        var sample = decode(findAll(postRequestedFor(urlEqualTo(PATH))).getFirst().getBody()).getFirst().samples().getFirst();
        assertThat(sample, is("1.0@" + taskRunStart.toEpochMilli()));
    }

    @Test
    void propertiesAndRecordsAreRendered(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(noContent()));

        var runContext = runContextFactory.of(Map.of(
            "base", wm.getHttpBaseUrl(),
            "city", "paris",
            "temperature", 18.4,
            "at", 5000
        ));

        var output = RemoteWrite.builder()
            .id("remote_write_" + IdUtils.create())
            .type(RemoteWrite.class.getName())
            .url(Property.ofExpression("{{ base }}" + PATH))
            .from(List.of(record("weather_temperature_celsius", Map.of("city", "{{ city }}"), "{{ temperature }}", "{{ at }}")))
            .build()
            .run(runContext);

        assertThat(output.getCount(), is(1L));
        var series = decode(findAll(postRequestedFor(urlEqualTo(PATH))).getFirst().getBody());
        assertThat(series, hasSize(1));
        assertThat(series.getFirst().labels(), contains("__name__=weather_temperature_celsius", "city=paris"));
        assertThat(series.getFirst().samples(), contains("18.4@5000"));
    }

    @Test
    void inlineExpressionsAreRenderedOnce(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(noContent()));

        var runContext = runContextFactory.of(Map.of("text", "{{ 7 * 7 }}"));
        var record = record("up", Map.of("note", "{{ text }}"), 1, 1000);
        var json = "[{\"name\": \"up\", \"labels\": {\"note\": \"{{ text }}\"}, \"value\": 1, \"timestamp\": 1000}]";

        for (Object from : List.of(List.of(record), record, json)) {
            WireMock.resetAllRequests();

            task(wm).from(from).build().run(runContext);

            var series = decode(findAll(postRequestedFor(urlEqualTo(PATH))).getFirst().getBody()).getFirst();
            assertThat(series.labels(), contains("__name__=up", "note={{ 7 * 7 }}"));
            assertThat(series.samples(), contains("1.0@1000"));
        }
    }

    @Test
    void inlineNameValueAndTimestampAreRenderedOnce(WireMockRuntimeInfo wm) {
        stubFor(post(PATH).willReturn(noContent()));

        var variables = Map.<String, Object> of("name", "{{ 'up' }}", "label", "{{ 'zone' }}", "number", "{{ 7 * 7 }}");
        var records = Map.of(
            "invalid metric name", record("{{ name }}", null, 1, 1000),
            "invalid label name '{{ 'zone' }}'", record("up", Map.of("{{ label }}", "eu"), 1, 1000),
            "not a number: '{{ 7 * 7 }}'", record("up", null, "{{ number }}", 1000),
            "invalid `timestamp` '{{ 7 * 7 }}'", record("up", null, 1, "{{ number }}")
        );

        records.forEach((message, record) ->
        {
            for (Object from : List.of(List.of(record), record)) {
                var thrown = assertThrows(
                    IllegalArgumentException.class,
                    () -> task(wm).from(from).build().run(runContextFactory.of(variables))
                );
                assertThat(thrown.getMessage(), containsString(message));
            }
        });

        verify(0, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    void storedRecordsAreNeverRendered(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(noContent()));

        var runContext = runContextFactory.of();
        File file = Files.createTempFile("samples", ".ion").toFile();
        try (OutputStream out = new FileOutputStream(file)) {
            FileSerde.write(out, record("up", Map.of("note", "{{ 7 * 7 }}"), 1, 1000));
        }
        URI uri = runContext.storage().putFile(file);

        task(wm).from(uri.toString()).build().run(runContext);

        var series = decode(findAll(postRequestedFor(urlEqualTo(PATH))).getFirst().getBody()).getFirst();
        assertThat(series.labels(), contains("__name__=up", "note={{ 7 * 7 }}"));
    }

    @Test
    void emptyUrlFailsWithAHint(WireMockRuntimeInfo wm) {
        var thrown = assertThrows(
            IllegalArgumentException.class,
            () -> task(wm).url(Property.ofExpression("{{ missing ?? '' }}")).from(Map.of("name", "up", "value", 1)).build().run(runContextFactory.of())
        );
        assertThat(thrown.getMessage(), containsString("`url` rendered to an empty value"));
    }

    @Test
    void largeErrorBodyIsTruncated(WireMockRuntimeInfo wm) {
        stubFor(post(PATH).willReturn(badRequest().withBody("x".repeat(100_000))));

        var thrown = assertThrows(
            IllegalStateException.class,
            () -> task(wm).from(Map.of("name", "up", "value", 1)).build().run(runContextFactory.of())
        );
        assertThat(thrown.getMessage(), containsString("x".repeat(1000) + "..."));
        assertThat(thrown.getMessage(), not(containsString("x".repeat(1001))));
    }

    @Test
    void bearerTokenIsSent(WireMockRuntimeInfo wm) throws Exception {
        stubFor(post(PATH).willReturn(noContent()));

        task(wm)
            .from(Map.of("name", "up", "value", 1))
            .token(Property.ofValue("secret-token"))
            .headers(Property.ofValue(Map.of("X-Scope-OrgID", "team-a")))
            .build()
            .run(runContextFactory.of());

        verify(
            postRequestedFor(urlEqualTo(PATH))
                .withHeader("Authorization", equalTo("Bearer secret-token"))
                .withHeader("X-Scope-OrgID", equalTo("team-a"))
        );
    }

    @Test
    void clientErrorFailsWithTheReceiverMessage(WireMockRuntimeInfo wm) {
        stubFor(post(PATH).willReturn(badRequest().withBody("out of order sample")));

        var thrown = assertThrows(
            IllegalStateException.class,
            () -> task(wm).from(Map.of("name", "up", "value", 1)).build().run(runContextFactory.of())
        );
        assertThat(thrown.getMessage(), containsString("rejected with HTTP 400: out of order sample"));
        assertThat(thrown.getMessage(), containsString("not retried"));
    }

    @Test
    void notFoundHintsAtTheReceiverFlag(WireMockRuntimeInfo wm) {
        stubFor(post(PATH).willReturn(notFound()));

        var thrown = assertThrows(
            IllegalStateException.class,
            () -> task(wm).from(Map.of("name", "up", "value", 1)).build().run(runContextFactory.of())
        );
        assertThat(thrown.getMessage(), containsString("--web.enable-remote-write-receiver"));
    }

    @Test
    void serverErrorFailsAsRetryableAndReportsProgress(WireMockRuntimeInfo wm) {
        stubFor(post(PATH).inScenario("s").whenScenarioStateIs(Scenario.STARTED).willSetStateTo("down").willReturn(noContent()));
        stubFor(post(PATH).inScenario("s").whenScenarioStateIs("down").willReturn(serviceUnavailable()));

        var thrown = assertThrows(
            IllegalStateException.class,
            () -> task(wm)
                .from(List.of(Map.of("name", "up", "value", 1), Map.of("name", "up", "value", 2, "timestamp", System.currentTimeMillis() + 1)))
                .batchSize(Property.ofValue(1))
                .build()
                .run(runContextFactory.of())
        );
        assertThat(thrown.getMessage(), containsString("request 2 failed with HTTP 503"));
        assertThat(thrown.getMessage(), containsString("retryable"));
        assertThat(thrown.getMessage(), containsString("The 1 samples of the 1 earlier requests were accepted"));
    }

    @Test
    void tooManyRequestsIsRetryable(WireMockRuntimeInfo wm) {
        stubFor(post(PATH).willReturn(aResponse().withStatus(429)));

        var thrown = assertThrows(
            IllegalStateException.class,
            () -> task(wm).from(Map.of("name", "up", "value", 1)).build().run(runContextFactory.of())
        );
        assertThat(thrown.getMessage(), containsString("retryable"));
    }

    @Test
    void invalidRecordsAreRejectedBeforeSending(WireMockRuntimeInfo wm) {
        stubFor(post(PATH).willReturn(noContent()));

        assertRejected(wm, Map.of("name", "bad-name", "value", 1), "Record #1 ('bad-name') has an invalid metric name");
        assertRejected(wm, Map.of("value", 1), "Record #1 has no `name`");
        assertRejected(wm, Map.of("name", "up"), "Record #1 ('up') has no `value`");
        assertRejected(wm, Map.of("name", "up", "value", "high"), "a `value` that is not a number: 'high'");
        assertRejected(wm, Map.of("name", "up", "value", 1, "labels", Map.of("bad-label", "x")), "invalid label name 'bad-label'");
        assertRejected(wm, Map.of("name", "up", "value", 1, "labels", Map.of("__name__", "x")), "use `name` instead");
        assertRejected(wm, Map.of("name", "up", "value", 1, "timestamp", "yesterday"), "invalid `timestamp` 'yesterday'");

        verify(0, postRequestedFor(urlEqualTo(PATH)));
    }

    @Test
    void emptyInputFails(WireMockRuntimeInfo wm) {
        var thrown = assertThrows(
            IllegalArgumentException.class,
            () -> task(wm).from(List.of()).build().run(runContextFactory.of())
        );
        assertThat(thrown.getMessage(), containsString("no records"));
    }

    @Test
    void reservedHeadersAndBadSettingsAreRejected(WireMockRuntimeInfo wm) {
        var reserved = assertThrows(
            IllegalArgumentException.class,
            () -> task(wm).from(Map.of("name", "up", "value", 1)).headers(Property.ofValue(Map.of("content-type", "text/plain"))).build().run(runContextFactory.of())
        );
        assertThat(reserved.getMessage(), containsString("cannot be overridden"));

        var batch = assertThrows(
            IllegalArgumentException.class,
            () -> task(wm).from(Map.of("name", "up", "value", 1)).batchSize(Property.ofValue(0)).build().run(runContextFactory.of())
        );
        assertThat(batch.getMessage(), containsString("`batchSize` must be between 1 and 100000"));

        var auth = assertThrows(
            IllegalArgumentException.class,
            () -> task(wm).from(Map.of("name", "up", "value", 1))
                .token(Property.ofValue("t")).username(Property.ofValue("u")).password(Property.ofValue("p"))
                .build().run(runContextFactory.of())
        );
        assertThat(auth.getMessage(), containsString("either `token` or `username`"));
    }

    private static Map<String, Object> record(String name, Map<String, Object> labels, Object value, Object timestamp) {
        var record = new LinkedHashMap<String, Object>();
        record.put("name", name);
        record.put("labels", labels);
        record.put("value", value);
        record.put("timestamp", timestamp);
        return record;
    }

    private void assertRejected(WireMockRuntimeInfo wm, Map<String, Object> record, String message) {
        var thrown = assertThrows(IllegalArgumentException.class, () -> task(wm).from(record).build().run(runContextFactory.of()));
        assertThat(thrown.getMessage(), containsString(message));
    }

    private static RemoteWrite.RemoteWriteBuilder<?, ?> task(WireMockRuntimeInfo wm) {
        return RemoteWrite.builder()
            .id("remote_write_" + IdUtils.create())
            .type(RemoteWrite.class.getName())
            .url(Property.ofValue(wm.getHttpBaseUrl() + PATH));
    }

    /** A decoded time series: labels as "name=value", samples as "value@timestamp". */
    private record Series(List<String> labels, List<String> samples) {
    }

    private static List<Series> decode(byte[] body) throws Exception {
        var request = CodedInputStream.newInstance(Snappy.uncompress(body));
        var result = new ArrayList<Series>();
        for (int tag; (tag = request.readTag()) != 0;) {
            assertThat("WriteRequest field", WireFormat.getTagFieldNumber(tag), is(1));
            var series = CodedInputStream.newInstance(request.readByteArray());
            var labels = new ArrayList<String>();
            var samples = new ArrayList<String>();
            for (int seriesTag; (seriesTag = series.readTag()) != 0;) {
                var field = CodedInputStream.newInstance(series.readByteArray());
                if (WireFormat.getTagFieldNumber(seriesTag) == 1) {
                    String name = null;
                    String value = null;
                    for (int t; (t = field.readTag()) != 0;) {
                        if (WireFormat.getTagFieldNumber(t) == 1) {
                            name = field.readString();
                        } else {
                            value = field.readString();
                        }
                    }
                    labels.add(name + "=" + value);
                } else {
                    double value = 0;
                    long timestamp = 0;
                    for (int t; (t = field.readTag()) != 0;) {
                        if (WireFormat.getTagFieldNumber(t) == 1) {
                            value = field.readDouble();
                        } else {
                            timestamp = field.readInt64();
                        }
                    }
                    samples.add(value + "@" + timestamp);
                }
            }
            result.add(new Series(labels, samples));
        }
        return result;
    }
}
