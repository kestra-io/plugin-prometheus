package io.kestra.plugin.prometheus;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Parser for the Prometheus 0.0.4 text exposition format. */
final class PrometheusTextParser {
    private static final int MAX_LINE_LENGTH = 1024 * 1024;
    private static final long MAX_RESPONSE_CHARS = 32L * 1024 * 1024;
    private static final long MAX_OUTPUT_HELP_CHARS = 64L * 1024 * 1024;
    private static final Pattern FLOAT = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");

    enum MetricType {
        COUNTER,
        GAUGE,
        HISTOGRAM,
        SUMMARY,
        UNTYPED
    }

    record Sample(String name, MetricType type, Map<String, String> labels, double value, Long timestamp, String help) {
        Map<String, Object> asMap() {
            var record = new LinkedHashMap<String, Object>();
            record.put("name", name);
            record.put("type", type.name());
            record.put("labels", labels);
            record.put("value", value);
            if (timestamp != null) {
                record.put("timestamp", timestamp);
            }
            if (help != null) {
                record.put("help", help);
            }
            return record;
        }
    }

    @FunctionalInterface
    interface SampleConsumer {
        void accept(Sample sample) throws IOException;
    }

    private final Map<String, MetricType> types = new HashMap<>();
    private final Map<String, String> helps = new HashMap<>();
    private final Set<String> seenNames = new HashSet<>();
    private long characters;

    /** Bounds repeated HELP text in records actually emitted to storage or task outputs. */
    static SampleConsumer boundedOutput(SampleConsumer consumer) {
        return new SampleConsumer() {
            private long helpCharacters;

            @Override
            public void accept(Sample sample) throws IOException {
                if (sample.help() != null && (helpCharacters += sample.help().length()) > MAX_OUTPUT_HELP_CHARS) {
                    throw new IllegalArgumentException("Prometheus output exceeds 64 Mi characters of repeated HELP text; reduce exporter metrics or narrow namePrefix");
                }
                consumer.accept(sample);
            }
        };
    }

    /** Counts all samples against the limit, even when the prefix filters them out. */
    static long parse(Reader input, String prefix, int maxSamples, SampleConsumer consumer) throws IOException {
        return new PrometheusTextParser().read(input, prefix, maxSamples, consumer);
    }

    private long read(Reader input, String prefix, int maxSamples, SampleConsumer consumer) throws IOException {
        var reader = new BufferedReader(input);
        var lineNumber = 0;
        var seen = 0L;
        var matched = 0L;
        String line;
        while ((line = readLine(reader, lineNumber + 1)) != null) {
            lineNumber++;
            var trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("#")) {
                metadata(trimmed.substring(1), lineNumber);
                continue;
            }
            var sample = sample(trimmed, lineNumber);
            if (++seen > maxSamples) {
                throw new IllegalArgumentException(
                    "Sample limit of " + maxSamples + " exceeded at line " + lineNumber + " (including filtered samples); increase maxSamples or reduce exporter metrics"
                );
            }
            if (prefix == null || sample.name().startsWith(prefix)) {
                consumer.accept(sample);
                matched++;
            }
        }
        if (seen == 0) {
            throw new IllegalArgumentException("Prometheus response contains no samples; check the /metrics endpoint");
        }
        return matched;
    }

    // Bound the line before allocating it, including lines containing only metadata.
    private String readLine(BufferedReader reader, int lineNumber) throws IOException {
        var line = new StringBuilder();
        int c;
        while ((c = reader.read()) != -1) {
            if (++characters > MAX_RESPONSE_CHARS) {
                throw invalid(lineNumber, "response exceeds 32 million characters; reduce exporter metrics");
            }
            if (c == '\n') {
                return line.toString();
            }
            if (line.length() == MAX_LINE_LENGTH) {
                throw invalid(lineNumber, "line exceeds 1 million characters; reduce label or help text size");
            }
            line.append((char) c);
        }
        if (!line.isEmpty()) {
            throw invalid(lineNumber, "expected a final newline; check for a truncated exporter response");
        }
        return null;
    }

    private void metadata(String line, int lineNumber) {
        var cursor = new Cursor(line, lineNumber);
        cursor.space();
        var directive = cursor.token();
        if (!directive.equals("HELP") && !directive.equals("TYPE")) {
            return;
        }
        cursor.space();
        var name = cursor.name(true);
        if (directive.equals("HELP")) {
            if (!cursor.end()) {
                cursor.requireSpace("expected whitespace before HELP text");
            }
            if (seenNames.contains(name)) {
                throw invalid(lineNumber, "HELP must precede samples for its metric family");
            }
            if (helps.putIfAbsent(name, unescapeHelp(cursor.rest(), lineNumber)) != null) {
                throw invalid(lineNumber, "duplicate HELP for a metric; emit it only once");
            }
        } else {
            cursor.requireSpace("expected a metric type");
            var type = cursor.token();
            cursor.space();
            if (!cursor.end()) {
                throw invalid(lineNumber, "TYPE must contain exactly one metric type");
            }
            MetricType parsed;
            try {
                parsed = MetricType.valueOf(type.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw invalid(lineNumber, "unknown TYPE; use counter, gauge, histogram, summary or untyped");
            }
            if (seenNames.contains(name) || hasEarlierFamilySample(name, parsed)) {
                throw invalid(lineNumber, "TYPE must precede samples for its metric family");
            }
            if (types.putIfAbsent(name, parsed) != null) {
                throw invalid(lineNumber, "duplicate TYPE for a metric; emit it only once");
            }
        }
    }

    private boolean hasEarlierFamilySample(String name, MetricType type) {
        return switch (type) {
            case HISTOGRAM -> seenWithoutType(name + "_bucket") || seenWithoutType(name + "_sum") || seenWithoutType(name + "_count");
            case SUMMARY -> seenWithoutType(name + "_sum") || seenWithoutType(name + "_count");
            default -> false;
        };
    }

    private boolean seenWithoutType(String name) {
        return seenNames.contains(name) && !types.containsKey(name);
    }

    private Sample sample(String line, int lineNumber) {
        var cursor = new Cursor(line, lineNumber);
        var name = cursor.peek('{') ? null : cursor.identifier(true);
        var separated = cursor.space();
        var labels = new LinkedHashMap<String, String>();
        if (cursor.take('{')) {
            cursor.space();
            while (!cursor.take('}')) {
                var quoted = cursor.peek('"');
                var key = cursor.name(false);
                cursor.space();
                if (name == null && quoted && !cursor.peek('=')) {
                    name = key;
                } else {
                    if (!cursor.take('=')) {
                        throw invalid(lineNumber, "expected '=' after a label name");
                    }
                    cursor.space();
                    var value = cursor.quoted();
                    if (labels.putIfAbsent(key, value) != null) {
                        throw invalid(lineNumber, "duplicate label; use unique label names");
                    }
                }
                cursor.space();
                if (cursor.take('}')) {
                    break;
                }
                if (!cursor.take(',')) {
                    throw invalid(lineNumber, "expected ',' or '}' after a label");
                }
                cursor.space();
            }
            // The closing brace already separates the label set from the value.
            cursor.space();
            separated = true;
        }
        if (name == null) {
            throw invalid(lineNumber, "missing metric name");
        }
        if (!separated) {
            throw invalid(lineNumber, "expected whitespace before the sample value");
        }
        var value = number(cursor.token(), lineNumber);
        cursor.space();
        Long timestamp = null;
        if (!cursor.end()) {
            try {
                timestamp = Long.parseLong(cursor.token());
            } catch (NumberFormatException e) {
                throw invalid(lineNumber, "timestamp must be a signed 64-bit integer in milliseconds");
            }
            cursor.space();
        }
        if (!cursor.end()) {
            throw invalid(lineNumber, "unexpected tokens after timestamp");
        }
        var family = family(name);
        seenNames.add(name);
        seenNames.add(family);
        return new Sample(
            name, types.getOrDefault(family, MetricType.UNTYPED), Collections.unmodifiableMap(labels), value, timestamp,
            helps.getOrDefault(name, helps.get(family))
        );
    }

    private String family(String name) {
        if (types.containsKey(name)) {
            return name;
        }
        for (var suffix : new String[] { "_bucket", "_sum", "_count" }) {
            if (name.endsWith(suffix)) {
                var base = name.substring(0, name.length() - suffix.length());
                var type = types.get(base);
                if (type == MetricType.HISTOGRAM || (!suffix.equals("_bucket") && type == MetricType.SUMMARY)) {
                    return base;
                }
            }
        }
        return name;
    }

    private static double number(String token, int lineNumber) {
        return switch (token.toLowerCase(Locale.ROOT)) {
            case "nan" -> Double.NaN;
            case "+inf", "inf", "+infinity", "infinity" -> Double.POSITIVE_INFINITY;
            case "-inf", "-infinity" -> Double.NEGATIVE_INFINITY;
            default -> {
                if (!FLOAT.matcher(token).matches()) {
                    throw invalid(lineNumber, "invalid sample value; use a number, NaN, +Inf or -Inf");
                }
                double value;
                try {
                    value = Double.parseDouble(token);
                } catch (NumberFormatException e) {
                    throw invalid(lineNumber, "invalid sample value; use a floating-point number");
                }
                if (!Double.isFinite(value)) {
                    throw invalid(lineNumber, "sample value is out of range; use +Inf or -Inf explicitly");
                }
                yield value;
            }
        };
    }

    private static String unescapeHelp(String text, int lineNumber) {
        var result = new StringBuilder();
        for (var i = 0; i < text.length(); i++) {
            var c = text.charAt(i);
            if (c == '\\') {
                if (++i == text.length()) {
                    throw invalid(lineNumber, "incomplete HELP escape");
                }
                c = escape(text.charAt(i), false, lineNumber);
            }
            result.append(c);
        }
        return result.toString();
    }

    private static char escape(char c, boolean allowQuote, int lineNumber) {
        if (c == 'n') {
            return '\n';
        }
        if (c == '\\' || (allowQuote && c == '"')) {
            return c;
        }
        throw invalid(lineNumber, "invalid escape; use escaped backslash, newline or (in quotes) double quote");
    }

    private static IllegalArgumentException invalid(int line, String reason) {
        // Do not include raw exporter content (it may contain sensitive labels).
        return new IllegalArgumentException("Invalid Prometheus exposition at line " + line + ": " + reason);
    }

    private static final class Cursor {
        private final String text;
        private final int line;
        private int position;

        private Cursor(String text, int line) {
            this.text = text;
            this.line = line;
        }

        private boolean end() {
            return position == text.length();
        }

        private boolean peek(char c) {
            return !end() && text.charAt(position) == c;
        }

        private boolean take(char c) {
            if (peek(c)) {
                position++;
                return true;
            }
            return false;
        }

        private boolean space() {
            var start = position;
            while (!end() && (peek(' ') || peek('\t'))) {
                position++;
            }
            return start != position;
        }

        private void requireSpace(String reason) {
            if (!space()) {
                throw invalid(line, reason);
            }
        }

        private String rest() {
            return text.substring(position);
        }

        private String token() {
            var start = position;
            while (!end() && !peek(' ') && !peek('\t')) {
                position++;
            }
            return text.substring(start, position);
        }

        private String name(boolean metric) {
            var name = peek('"') ? quoted() : identifier(metric);
            if (name.isEmpty()) {
                throw invalid(line, "empty metric or label name");
            }
            return name;
        }

        private String identifier(boolean metric) {
            var start = position;
            if (end() || !identifierChar(text.charAt(position), metric, false)) {
                throw invalid(line, "expected a metric or label name");
            }
            position++;
            while (!end() && identifierChar(text.charAt(position), metric, true)) {
                position++;
            }
            return text.substring(start, position);
        }

        private static boolean identifierChar(char c, boolean metric, boolean digits) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'
                || (metric && c == ':') || (digits && c >= '0' && c <= '9');
        }

        private String quoted() {
            if (!take('"')) {
                throw invalid(line, "expected a double-quoted label value");
            }
            var value = new StringBuilder();
            while (!end()) {
                var c = text.charAt(position++);
                if (c == '"') {
                    return value.toString();
                }
                if (c == '\\') {
                    if (end()) {
                        throw invalid(line, "incomplete quoted escape");
                    }
                    c = escape(text.charAt(position++), true, line);
                }
                value.append(c);
            }
            throw invalid(line, "unterminated quoted string");
        }
    }
}
