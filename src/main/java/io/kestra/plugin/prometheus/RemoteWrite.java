package io.kestra.plugin.prometheus;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import org.xerial.snappy.Snappy;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.BearerAuthConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Metric;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.executions.metrics.Counter;
import io.kestra.core.models.property.Data;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

import static io.kestra.core.utils.Rethrow.throwFunction;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Send samples to a Prometheus remote write endpoint",
    description = """
        Sends samples with the [remote write 1.0 protocol](https://prometheus.io/docs/specs/prw/remote_write_spec/) \
        to any compatible receiver: Prometheus, Mimir, Cortex, Thanos Receive, VictoriaMetrics or Grafana Cloud. \
        A self-hosted Prometheus must run with `--web.enable-remote-write-receiver`.

        Each record of `from` has a `name`, optional `labels`, a `value` and an optional `timestamp` (defaults to \
        the time the task run starts). Records are sent in batches of `batchSize` samples, one request per batch, and \
        a stored file is streamed rather than loaded whole. Samples of a series must be in timestamp order across \
        batches, as the receiver rejects out-of-order samples.

        A 4xx response (invalid or out-of-order samples, authentication, unknown tenant) fails the task and is \
        not worth retrying. A 5xx or 429 response fails the task as retryable: set the task `retry` property to \
        retry it with a backoff, as the protocol requires. Re-sending already accepted samples with the same \
        timestamps is safe, since the receiver ignores identical samples: records without a `timestamp` keep the \
        task run start time across retry attempts. A retry that creates a new execution \
        (`behavior: CREATE_NEW_EXECUTION`) starts a new task run, so such records are sent again at a new time."""
)
@Plugin(
    examples = {
        @Example(
            title = "Send a SQL result as a gauge",
            full = true,
            code = """
                id: sql_to_prometheus
                namespace: company.team

                tasks:
                  - id: query
                    type: io.kestra.plugin.jdbc.postgresql.Query
                    url: jdbc:postgresql://db:5432/app
                    username: "{{ secret('DB_USER') }}"
                    password: "{{ secret('DB_PASSWORD') }}"
                    sql: SELECT 'paris' AS city, 18.4 AS temperature
                    fetchType: FETCH_ONE

                  - id: write
                    type: io.kestra.plugin.prometheus.RemoteWrite
                    url: "http://prometheus:9090/api/v1/write"
                    from:
                      - name: weather_temperature_celsius
                        labels:
                          city: "{{ outputs.query.row.city }}"
                        value: "{{ outputs.query.row.temperature }}"
                """
        ),
        @Example(
            title = "Send the rows of a stored file to a Mimir tenant",
            full = true,
            code = """
                id: rows_to_mimir
                namespace: company.team

                tasks:
                  - id: query
                    type: io.kestra.plugin.jdbc.postgresql.Query
                    url: jdbc:postgresql://db:5432/app
                    username: "{{ secret('DB_USER') }}"
                    password: "{{ secret('DB_PASSWORD') }}"
                    sql: |
                      SELECT 'orders_created_total' AS name, count(*) AS value,
                             (extract(epoch FROM date_trunc('hour', created_at)) * 1000)::bigint AS timestamp
                      FROM orders
                      GROUP BY date_trunc('hour', created_at)
                      ORDER BY 3
                    fetchType: STORE

                  - id: write
                    type: io.kestra.plugin.prometheus.RemoteWrite
                    url: "https://mimir.example.com/api/v1/push"
                    from: "{{ outputs.query.uri }}"
                    token: "{{ secret('MIMIR_TOKEN') }}"
                    headers:
                      X-Scope-OrgID: team-a
                """
        ),
        @Example(
            title = "Send a heartbeat every 5 minutes",
            full = true,
            code = """
                id: scheduled_remote_write
                namespace: company.team

                triggers:
                  - id: every_five_minutes
                    type: io.kestra.plugin.core.trigger.Schedule
                    cron: "*/5 * * * *"

                tasks:
                  - id: write
                    type: io.kestra.plugin.prometheus.RemoteWrite
                    url: "http://prometheus:9090/api/v1/write"
                    from:
                      - name: flow_heartbeat
                        labels:
                          flow: "{{ flow.id }}"
                        value: 1
                    retry:
                      type: exponential
                      interval: PT5S
                      maxInterval: PT1M
                      maxAttempts: 5
                """
        )
    },
    metrics = {
        @Metric(name = "samples", type = Counter.TYPE, unit = "samples", description = "Number of samples sent")
    }
)
public class RemoteWrite extends AbstractPrometheusConnection implements RunnableTask<RemoteWrite.Output>, Data.From {
    static final int DEFAULT_BATCH_SIZE = 1000;
    static final int MAX_BATCH_SIZE = 100_000;

    private static final Pattern METRIC_NAME = Pattern.compile("[a-zA-Z_:][a-zA-Z0-9_:]*");
    private static final Pattern LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
    private static final Pattern EPOCH_MILLIS = Pattern.compile("-?\\d+");
    private static final String NAME_LABEL = "__name__";
    // Headers the protocol sets; the spec forbids letting users override them.
    private static final Set<String> RESERVED_HEADERS = Set.of(
        "content-encoding", "content-type", "user-agent", "x-prometheus-remote-write-version"
    );
    private static final int MAX_ERROR_BODY_LENGTH = 1000;

    @NotNull
    @Schema(
        title = "Remote write URL",
        description = """
            Full URL of the receiver, for example `http://prometheus:9090/api/v1/write` or \
            `https://mimir.example.com/api/v1/push`."""
    )
    @PluginProperty(group = "connection")
    private Property<String> url;

    @NotNull
    @Schema(
        title = "Samples to send",
        description = """
            An inline list of records, a single record, or the `kestra://` URI of a stored ION file. Each record has \
            `name` (metric name), optional `labels` (map of label name to value), `value` (a number or a numeric \
            string, including `NaN`, `+Inf` and `-Inf`) and optional `timestamp` (epoch milliseconds or an ISO-8601 \
            date-time; defaults to the time the task run starts, which stays the same across retry attempts). Labels with an empty value are dropped, as Prometheus \
            treats them as absent.""",
        anyOf = { String.class, List.class, Map.class }
    )
    @PluginProperty(group = "source", internalStorageURI = true)
    private Object from;

    @Schema(
        title = "Bearer token",
        description = """
            Optional token sent as `Authorization: Bearer <token>`. Cannot be combined with `username` and \
            `password`."""
    )
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<String> token;

    @Schema(
        title = "Batch size",
        description = """
            Maximum number of samples per request, between 1 and 100000. Defaults to 1000."""
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    private Property<Integer> batchSize = Property.ofValue(DEFAULT_BATCH_SIZE);

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rUrl = URI.create(
            runContext.render(this.url).as(String.class)
                .filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalArgumentException(
                    "`url` rendered to an empty value: set the remote write URL, for example http://prometheus:9090/api/v1/write"
                ))
        );
        var rBatchSize = runContext.render(this.batchSize).as(Integer.class).orElse(DEFAULT_BATCH_SIZE);
        if (rBatchSize < 1 || rBatchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("`batchSize` must be between 1 and " + MAX_BATCH_SIZE + ", got " + rBatchSize);
        }

        var rHeaders = this.headers != null
            ? runContext.render(this.headers).asMap(String.class, String.class)
            : Map.<String, String>of();
        for (var header : rHeaders.keySet()) {
            if (RESERVED_HEADERS.contains(header.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                    "Header `" + header + "` is set by the remote write protocol and cannot be overridden"
                );
            }
        }

        var config = httpConfiguration();
        if (this.token != null) {
            if (this.username != null || this.password != null) {
                throw new IllegalArgumentException("Set either `token` or `username` and `password`, not both");
            }
            config.auth(BearerAuthConfiguration.builder().token(this.token).build());
        }
        // Failed responses are classified below, to tell a retryable failure from one that is not.
        config.allowFailed(Property.ofValue(true));

        var defaultTimestamp = taskRunStart(runContext);
        long samples = 0;
        int requests = 0;
        int recordIndex = 0;

        try (HttpClient client = new HttpClient(runContext, config.build())) {
            var records = Data.from(this.from).read(runContext);
            if (this.from instanceof List<?>) {
                // Data passes an inline list of maps through as is: render each record, but never the rows of a stored file.
                records = records.map(throwFunction(runContext::render));
            }
            for (var batch : records.buffer(rBatchSize).toIterable()) {
                Map<Map<String, String>, List<RemoteWriteRequest.Sample>> series = new LinkedHashMap<>();
                for (Map<String, Object> record : batch) {
                    recordIndex++;
                    var labels = labels(record, recordIndex);
                    var sample = new RemoteWriteRequest.Sample(value(record, recordIndex), timestamp(record, recordIndex, defaultTimestamp));
                    series.computeIfAbsent(labels, k -> new ArrayList<>()).add(sample);
                }

                var timeSeries = series.entrySet().stream()
                    .map(e ->
                    {
                        e.getValue().sort(Comparator.comparingLong(RemoteWriteRequest.Sample::timestamp));
                        return new RemoteWriteRequest.Series(e.getKey(), e.getValue());
                    })
                    .toList();

                var request = HttpRequest.builder()
                    .uri(rUrl)
                    .method("POST")
                    .body(
                        HttpRequest.ByteArrayRequestBody.builder()
                            .contentType("application/x-protobuf")
                            .content(Snappy.compress(RemoteWriteRequest.encode(timeSeries)))
                            .build()
                    );
                rHeaders.forEach(request::addHeader);
                request
                    .addHeader("Content-Encoding", "snappy")
                    .addHeader("User-Agent", userAgent())
                    .addHeader("X-Prometheus-Remote-Write-Version", "0.1.0");

                requests++;
                var failure = new AtomicReference<String>();
                var requestNumber = requests;
                var accepted = samples;
                // Consume the response while the HTTP client owns the stream, reading at most the error message.
                client.request(request.build(), response ->
                {
                    var status = response.getStatus().getCode();
                    if (status >= 300) {
                        failure.set(failureMessage(status, readErrorBody(response), requestNumber, accepted));
                    }
                });
                if (failure.get() != null) {
                    throw new IllegalStateException(failure.get());
                }

                samples += batch.size();
                runContext.logger().debug("Remote write request {} sent {} samples in {} series", requests, batch.size(), timeSeries.size());
            }
        }

        if (samples == 0) {
            throw new IllegalArgumentException("`from` contains no records: there are no samples to send");
        }

        runContext.metric(Counter.of("samples", samples));
        runContext.logger().info("Sent {} samples to {} in {} requests", samples, rUrl, requests);

        return Output.builder().count(samples).requests(requests).build();
    }

    private static Map<String, String> labels(Map<String, Object> record, int index) {
        if (!(record.get("name") instanceof String name) || name.isBlank()) {
            throw new IllegalArgumentException(describe(record, index) + " has no `name`");
        }
        if (!METRIC_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                describe(record, index) + " has an invalid metric name: it must match " + METRIC_NAME.pattern()
            );
        }

        // Sorted by name, as the protocol requires.
        var labels = new TreeMap<String, String>();
        labels.put(NAME_LABEL, name);

        var rawLabels = record.get("labels");
        if (rawLabels != null && !(rawLabels instanceof Map)) {
            throw new IllegalArgumentException(describe(record, index) + " has `labels` that are not a map");
        }
        if (rawLabels instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> label : map.entrySet()) {
                var labelName = String.valueOf(label.getKey());
                if (NAME_LABEL.equals(labelName)) {
                    throw new IllegalArgumentException(
                        describe(record, index) + " sets the `__name__` label: use `name` instead"
                    );
                }
                if (!LABEL_NAME.matcher(labelName).matches()) {
                    throw new IllegalArgumentException(
                        describe(record, index) + " has an invalid label name '" + labelName + "': it must match " + LABEL_NAME.pattern()
                    );
                }
                if (label.getValue() != null && !label.getValue().toString().isEmpty()) {
                    labels.put(labelName, label.getValue().toString());
                }
            }
        }
        return labels;
    }

    private static double value(Map<String, Object> record, int index) {
        var value = record.get("value");
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String string) {
            var trimmed = string.trim();
            switch (trimmed.toLowerCase(Locale.ROOT)) {
                case "+inf", "inf" -> {
                    return Double.POSITIVE_INFINITY;
                }
                case "-inf" -> {
                    return Double.NEGATIVE_INFINITY;
                }
                default -> {
                    try {
                        return Double.parseDouble(trimmed);
                    } catch (NumberFormatException e) {
                        // Reported below.
                    }
                }
            }
        }
        throw new IllegalArgumentException(
            describe(record, index) + " has " + (value == null ? "no `value`" : "a `value` that is not a number: '" + value + "'")
        );
    }

    private static long timestamp(Map<String, Object> record, int index, long defaultTimestamp) {
        Object timestamp = record.get("timestamp");
        try {
            return switch (timestamp) {
                case null -> defaultTimestamp;
                case Number number -> number.longValue();
                case Date date -> date.getTime();
                case LocalDateTime local -> local.toInstant(ZoneOffset.UTC).toEpochMilli();
                case TemporalAccessor temporal -> Instant.from(temporal).toEpochMilli();
                case String string -> parseTimestamp(string.trim());
                default -> throw new IllegalArgumentException("unsupported type " + timestamp.getClass().getSimpleName());
            };
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                describe(record, index) + " has an invalid `timestamp` '" + timestamp
                    + "': use epoch milliseconds or an ISO-8601 date-time",
                e
            );
        }
    }

    private static long parseTimestamp(String timestamp) {
        if (EPOCH_MILLIS.matcher(timestamp).matches()) {
            return Long.parseLong(timestamp);
        }
        try {
            return OffsetDateTime.parse(timestamp).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            try {
                return ZonedDateTime.parse(timestamp).toInstant().toEpochMilli();
            } catch (DateTimeParseException e2) {
                // A date-time without an offset is read as UTC.
                return LocalDateTime.parse(timestamp).toInstant(ZoneOffset.UTC).toEpochMilli();
            }
        }
    }

    private static long taskRunStart(RunContext runContext) {
        // The task run start date stays the same across retry attempts, unlike the attempt start.
        if (runContext.getVariables().get("taskrun") instanceof Map<?, ?> taskRun) {
            switch (taskRun.get("startDate")) {
                case Instant instant -> {
                    return instant.toEpochMilli();
                }
                case String string -> {
                    return parseTimestamp(string.trim());
                }
                case null, default -> {
                    // No task run in this context: fall back to the current time.
                }
            }
        }
        return Instant.now().toEpochMilli();
    }

    private static String readErrorBody(HttpResponse<InputStream> response) {
        if (response.getBody() == null) {
            return null;
        }
        // Bounded, so a large response from the receiver does not end up in memory.
        try (var reader = new InputStreamReader(response.getBody(), StandardCharsets.UTF_8)) {
            var buffer = new char[MAX_ERROR_BODY_LENGTH + 1];
            var length = 0;
            for (int read; length < buffer.length && (read = reader.read(buffer, length, buffer.length - length)) != -1;) {
                length += read;
            }
            return new String(buffer, 0, length);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read the remote write response", e);
        }
    }

    private static String describe(Map<String, Object> record, int index) {
        return "Record #" + index + (record.get("name") instanceof String name && !name.isBlank() ? " ('" + name + "')" : "");
    }

    private static String failureMessage(int status, String body, int request, long samplesAccepted) {
        String detail = body == null || body.isBlank() ? "" : ": " + abbreviate(body.trim());
        String progress = request > 1 ? " The " + samplesAccepted + " samples of the " + (request - 1) + " earlier requests were accepted." : "";

        if (status == 429 || status >= 500) {
            return "Remote write request " + request + " failed with HTTP " + status + detail
                + ". This is retryable: set the task `retry` property to retry with a backoff." + progress;
        }

        String hint = switch (status) {
            case 401, 403 -> "Check `username` and `password`, `token`, or the tenant header.";
            case 404 -> "Check the URL path (usually `/api/v1/write`); a self-hosted Prometheus needs `--web.enable-remote-write-receiver`.";
            case 413 -> "Lower `batchSize`.";
            default -> "The receiver rejected the request (for example invalid, out-of-order or too old samples), so it is not retried.";
        };
        return "Remote write request " + request + " was rejected with HTTP " + status + detail + ". " + hint + progress;
    }

    private static String abbreviate(String text) {
        return text.length() <= MAX_ERROR_BODY_LENGTH ? text : text.substring(0, MAX_ERROR_BODY_LENGTH) + "...";
    }

    private static String userAgent() {
        String version = RemoteWrite.class.getPackage().getImplementationVersion();
        return "kestra-plugin-prometheus" + (version != null ? "/" + version : "");
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Number of samples sent")
        private final Long count;

        @Schema(title = "Number of remote write requests sent")
        private final Integer requests;
    }
}
