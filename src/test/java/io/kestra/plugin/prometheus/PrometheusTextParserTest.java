package io.kestra.plugin.prometheus;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PrometheusTextParserTest {
    private static List<PrometheusTextParser.Sample> parse(String body) throws Exception {
        var samples = new ArrayList<PrometheusTextParser.Sample>();
        var count = PrometheusTextParser.parse(new StringReader(body), null, 100, samples::add);
        assertEquals(count, samples.size());
        return samples;
    }

    @Test
    void parsesCounterGaugeAndUntypedMetrics() throws Exception {
        var samples = parse("""
            # HELP requests_total Requests processed
            # TYPE requests_total counter
            requests_total{method="GET"} 12 1700000000000
            # TYPE temperature gauge
            temperature -1.25e1
            other{} .5
            """);
        assertEquals(3, samples.size());
        var counter = samples.getFirst();
        assertEquals("requests_total", counter.name());
        assertEquals(PrometheusTextParser.MetricType.COUNTER, counter.type());
        assertEquals(Map.of("method", "GET"), counter.labels());
        assertEquals(12.0, counter.value());
        assertEquals(1700000000000L, counter.timestamp());
        assertEquals("Requests processed", counter.help());
        assertEquals(PrometheusTextParser.MetricType.GAUGE, samples.get(1).type());
        assertEquals(-12.5, samples.get(1).value());
        assertNull(samples.get(1).timestamp());
        assertEquals(PrometheusTextParser.MetricType.UNTYPED, samples.getLast().type());
        assertEquals(0.5, samples.getLast().value());
    }

    @Test
    void preservesHistogramAndSummaryFamilies() throws Exception {
        var samples = parse("""
            # HELP latency Latency
            # TYPE latency histogram
            latency_bucket{le="+Inf"} 4
            latency_sum 8
            latency_count 4
            # TYPE duration summary
            duration{quantile="0.5"} 3
            duration_sum 6
            duration_count 2
            """);
        assertEquals(
            List.of("latency_bucket", "latency_sum", "latency_count", "duration", "duration_sum", "duration_count"),
            samples.stream().map(PrometheusTextParser.Sample::name).toList()
        );
        for (var sample : samples.subList(0, 3)) {
            assertEquals(PrometheusTextParser.MetricType.HISTOGRAM, sample.type());
            assertEquals("Latency", sample.help());
        }
        for (var sample : samples.subList(3, 6)) {
            assertEquals(PrometheusTextParser.MetricType.SUMMARY, sample.type());
        }
        assertEquals("0.5", samples.get(3).labels().get("quantile"));
    }

    @Test
    void preservesSpecialValuesAndEscapes() throws Exception {
        var samples = parse("# HELP metric line\\nnext\\\\path\nmetric{label=\"a\\\"b\\\\c\\nd\",} NaN\npositive +Inf\nnegative -Inf\n");
        assertEquals("line\nnext\\path", samples.getFirst().help());
        assertEquals("a\"b\\c\nd", samples.getFirst().labels().get("label"));
        assertTrue(Double.isNaN(samples.getFirst().value()));
        assertEquals(Double.POSITIVE_INFINITY, samples.get(1).value());
        assertEquals(Double.NEGATIVE_INFINITY, samples.get(2).value());
    }

    @Test
    void supportsQuotedNamesAndOptionalFields() throws Exception {
        var sample = parse("# TYPE \"metric.name\" gauge\n{\"metric.name\",\"label.name\"=\"caf\u00e9\"} 2\n").getFirst();
        assertEquals("metric.name", sample.name());
        assertEquals(PrometheusTextParser.MetricType.GAUGE, sample.type());
        assertEquals(Map.of("label.name", "caf\u00e9"), sample.labels());
        assertFalse(sample.asMap().containsKey("timestamp"));
        assertFalse(sample.asMap().containsKey("help"));
    }

    @Test
    void preservesLabelOrderAndImmutability() throws Exception {
        var sample = parse("m{zeta=\"1\",method=\"GET\",alpha=\"2\",code=\"200\"} 1\n").getFirst();
        assertEquals(List.of("zeta", "method", "alpha", "code"), new ArrayList<>(sample.labels().keySet()));
        assertThrows(UnsupportedOperationException.class, () -> sample.labels().put("extra", "value"));
    }

    @Test
    void prefixIsLiteralAndSampleLimitCountsFilteredSamples() throws Exception {
        var samples = new ArrayList<PrometheusTextParser.Sample>();
        assertEquals(2, PrometheusTextParser.parse(new StringReader("keep_a 1\nskip 2\nkeep_b 3\n"), "keep_", 3, samples::add));
        assertEquals(List.of("keep_a", "keep_b"), samples.stream().map(PrometheusTextParser.Sample::name).toList());
        assertEquals(0, PrometheusTextParser.parse(new StringReader("other 1\n"), "keep_", 1, ignored -> fail("unexpected match")));
        var error = assertThrows(
            IllegalArgumentException.class,
            () -> PrometheusTextParser.parse(new StringReader("a 1\nb 2\n"), "keep_", 1, ignored -> fail("unexpected match"))
        );
        assertTrue(error.getMessage().contains("line 2"));
        assertTrue(error.getMessage().contains("Sample limit of 1 exceeded"));
        assertTrue(error.getMessage().contains("including filtered samples"));
        assertFalse(error.getMessage().contains("Invalid Prometheus exposition"));
    }

    @Test
    void rejectsEmptyAndMalformedInputWithLineNumbers() {
        for (var body : List.of("", "# comment\n\n")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> parse(body)).getMessage().contains("no samples"));
        }
        for (var invalid : List.of("m invalid", "m{a=\"bad} 1", "m{a=\"1\",a=\"2\"} 1", "m 1 9223372036854775808", "m 1 3 extra", "m{a=\"\\q\"} 1", "m 1e999")) {
            var error = assertThrows(IllegalArgumentException.class, () -> parse("ok 1\n" + invalid + "\n"));
            assertTrue(error.getMessage().contains("line 2"));
            assertFalse(error.getMessage().contains(invalid));
        }
    }

    @Test
    void rejectsDuplicateAndUnknownMetadataAndOversizedLines() {
        for (var body : List.of("# TYPE m gauge\n# TYPE m counter\nm 1\n", "# TYPE m bogus\nm 1\n", "# HELP m a\n# HELP m b\nm 1\n")) {
            assertThrows(IllegalArgumentException.class, () -> parse(body));
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> parse("# " + "a".repeat(1024 * 1024) + "\n")).getMessage().contains("line exceeds"));
    }

    @Test
    void rejectsOversizedResponseEvenWhenItContainsOnlyComments() {
        var line = "# " + "a".repeat(1021) + "\n";
        var body = line.repeat(32 * 1024 + 1);
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(body));
        assertTrue(failure.getMessage().contains("response exceeds"));
    }

    @Test
    void acceptsAdjacentValueAndQuotedMetricAfterLabels() throws Exception {
        var samples = parse("m{label=\"value\"}1\n# TYPE \"metric.name\" gauge\n{label=\"x\",\"metric.name\"}2\n");
        assertEquals(1.0, samples.getFirst().value());
        assertEquals("metric.name", samples.getLast().name());
        assertEquals(Map.of("label", "x"), samples.getLast().labels());
        assertEquals(PrometheusTextParser.MetricType.GAUGE, samples.getLast().type());
        var special = parse("a nan\nb +INFINITY\nc -inf\n");
        assertTrue(Double.isNaN(special.getFirst().value()));
        assertEquals(Double.POSITIVE_INFINITY, special.get(1).value());
        assertEquals(Double.NEGATIVE_INFINITY, special.getLast().value());
    }

    @Test
    void rejectsLateMetadataAndTruncatedExposition() {
        for (var body : List.of(
            "m 1\n# TYPE m gauge\n",
            "m 1\n# HELP m docs\n",
            "m_bucket{le=\"1\"} 1\n# TYPE m histogram\n",
            "m_sum 1\n# TYPE m summary\n",
            "# TYPE m histogram\nm_bucket{le=\"1\"} 1\n# HELP m docs\n"
        )) {
            var failure = assertThrows(IllegalArgumentException.class, () -> parse(body));
            assertTrue(failure.getMessage().contains("must precede samples"));
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> parse("m 1")).getMessage().contains("final newline"));
        assertThrows(IllegalArgumentException.class, () -> parse("# HELP m!invalid\nm 1\n"));
    }

    @Test
    void boundsRepeatedHelpOnlyForEmittedRecords() throws Exception {
        var help = "a".repeat(512 * 1024);
        var sample = new PrometheusTextParser.Sample("m", PrometheusTextParser.MetricType.GAUGE, Map.of(), 1, null, help);
        var emitted = new ArrayList<PrometheusTextParser.Sample>();
        var output = PrometheusTextParser.boundedOutput(emitted::add);
        for (var i = 0; i < 128; i++) {
            output.accept(sample);
        }
        assertEquals(128, emitted.size());
        var failure = assertThrows(IllegalArgumentException.class, () -> output.accept(sample));
        assertTrue(failure.getMessage().contains("repeated HELP text"));
        assertEquals(128, emitted.size());
    }

}
