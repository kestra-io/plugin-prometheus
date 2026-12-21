package io.kestra.plugin.prometheus;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.BasicAuthConfiguration;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.FileSerde;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@EqualsAndHashCode
@ToString
@Getter
@NoArgsConstructor
@Schema(
    title = "Scrape metrics from a Prometheus exporter",
    description = """
        Fetch a Prometheus text exposition endpoint and return or store its samples. The default STORE mode writes samples to internal storage without retaining the entire result in task outputs.
        """
)
@Plugin(
    examples = {
        @Example(
            title = "Scrape an exporter and log the sample count",
            full = true,
            code = """
                id: prometheus_scrape
                namespace: company.team

                tasks:
                  - id: scrape
                    type: io.kestra.plugin.prometheus.Scrape
                    url: "http://node-exporter:9100/metrics"
                  - id: log_count
                    type: io.kestra.plugin.core.log.Log
                    message: "Scraped {{ outputs.scrape.count }} samples"
                """
        ),
        @Example(
            title = "Scrape metrics with authentication and a prefix filter",
            full = true,
            code = """
                id: prometheus_scrape_filtered
                namespace: company.team

                tasks:
                  - id: scrape
                    type: io.kestra.plugin.prometheus.Scrape
                    url: "https://app.example.com/metrics"
                    headers:
                      Authorization: "Bearer {{ secret('METRICS_TOKEN') }}"
                    namePrefix: "http_requests_"
                  - id: log_file
                    type: io.kestra.plugin.core.log.Log
                    message: "Samples stored at {{ outputs.scrape.uri }}"
                """
        )
    }
)
public class Scrape extends Task implements RunnableTask<Scrape.Output> {
    @NotNull
    @Schema(
        title = "Exporter URL",
        description = """
            Complete HTTP(S) URL of the Prometheus text exposition endpoint, normally ending in /metrics. Redirects are not followed.
            """
    )
    @PluginProperty(group = "main")
    private Property<String> url;

    @Schema(
        title = "HTTP headers",
        description = """
            Additional request headers, with unique case-insensitive names. Accept is set by the task to Prometheus text format 0.0.4. Use Kestra secrets for sensitive values.
            """
    )
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<Map<String, String>> headers;

    @Schema(title = "Basic authentication username")
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<String> username;

    @Schema(title = "Basic authentication password")
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<String> password;

    @Schema(
        title = "Bearer token",
        description = """
            Alternative to basic authentication or a custom Authorization header.
            """
    )
    @PluginProperty(group = "connection", secret = true)
    @ToString.Exclude
    private Property<String> bearerToken;

    @Schema(
        title = "HTTP client options",
        description = """
            Configure HTTP client settings such as TLS and proxy. The task controls requestTimeout, redirects and response status handling.
            Configure authentication with username/password, bearerToken or headers instead of options.auth. HTTP request and response logging is not supported.
            """
    )
    @PluginProperty(group = "advanced")
    @ToString.Exclude
    private HttpConfiguration options;

    @Schema(
        title = "HTTP timeout",
        description = """
            Connection and read-idle timeout, defaults to PT30S, between 1 second and 5 minutes. The inherited task timeout can bound the entire execution.
            """
    )
    @PluginProperty(group = "advanced")
    @Builder.Default
    private Property<Duration> requestTimeout = Property.ofValue(Duration.ofSeconds(30));

    @Schema(
        title = "Maximum samples",
        description = """
            Maximum number of samples parsed, including filtered samples; defaults to 100,000; between 1 and 1,000,000.
            """
    )
    @PluginProperty(group = "advanced")
    @Builder.Default
    private Property<Integer> maxSamples = Property.ofValue(100_000);

    @Schema(
        title = "Metric name prefix",
        description = """
            Optional literal prefix used to retain matching metric names.
            """
    )
    @PluginProperty(group = "processing")
    private Property<String> namePrefix;

    @Schema(
        title = "Fetch behavior",
        description = """
            STORE (default) writes samples to internal storage; FETCH returns all matching samples; FETCH_ONE returns the first matching sample. Count is the total matching samples in every mode.
            """
    )
    @PluginProperty(group = "processing")
    @Builder.Default
    private Property<FetchType> fetchType = Property.ofValue(FetchType.STORE);

    @Override
    public Output run(RunContext runContext) throws Exception {
        if (this.url == null) {
            throw new IllegalArgumentException("url is required");
        }
        var rUrl = runContext.render(this.url).as(String.class)
            .filter(value -> !value.isBlank())
            .orElseThrow(() -> new IllegalArgumentException("url is required"));
        var endpoint = endpoint(rUrl);
        var rRequestTimeout = runContext.render(this.requestTimeout).as(Duration.class).orElse(Duration.ofSeconds(30));
        if (rRequestTimeout.compareTo(Duration.ofSeconds(1)) < 0 || rRequestTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("requestTimeout must be between 1 second and 5 minutes");
        }
        var rMaxSamples = runContext.render(this.maxSamples).as(Integer.class).orElse(100_000);
        if (rMaxSamples < 1 || rMaxSamples > 1_000_000) {
            throw new IllegalArgumentException("maxSamples must be between 1 and 1000000");
        }
        var rFetchType = runContext.render(this.fetchType).as(FetchType.class).orElse(FetchType.STORE);
        if (rFetchType == FetchType.NONE) {
            throw new IllegalArgumentException("Scrape supports STORE, FETCH and FETCH_ONE");
        }
        var rNamePrefix = this.namePrefix == null ? null : runContext.render(this.namePrefix).as(String.class).orElse(null);

        if (this.options != null && this.options.getAuth() != null) {
            throw new IllegalArgumentException("Use username/password, bearerToken or an Authorization header instead of options.auth");
        }
        if (this.options != null && this.options.getLogs() != null && this.options.getLogs().length > 0) {
            throw new IllegalArgumentException("HTTP request and response logging is not supported by Scrape; remove options.logs");
        }
        var configuration = HttpConfiguration.builder();
        if (this.options != null) {
            // Kestra 1.3's legacy setters can overwrite proxy and auth when toBuilder copies the configuration.
            configuration = this.options.toBuilder()
                .proxy(this.options.getProxy())
                .auth(null)
                .logs(null);
        }
        // Core HttpClient trusts all certificates when insecureTrustAllCertificates is set, even to false.
        if (this.options != null && this.options.getSsl() != null) {
            var insecure = this.options.getSsl().getInsecureTrustAllCertificates();
            if (insecure == null || !runContext.render(insecure).as(Boolean.class).orElse(false)) {
                configuration.ssl(null);
            }
        }
        configuration
            .timeout(
                TimeoutConfiguration.builder()
                    .connectTimeout(Property.ofValue(rRequestTimeout))
                    .readIdleTimeout(Property.ofValue(rRequestTimeout))
                    .build()
            )
            .allowedResponseCodes(null)
            .allowFailed(Property.ofValue(true))
            // Avoid forwarding authentication headers to a redirect target.
            .followRedirects(Property.ofValue(false));

        var requestHeaders = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        if (this.headers != null) {
            var rHeaders = runContext.render(this.headers).asMap(String.class, String.class);
            rHeaders.forEach((name, value) ->
            {
                if (requestHeaders.containsKey(name)) {
                    throw new IllegalArgumentException("HTTP header names must be unique (case-insensitive)");
                }
                requestHeaders.put(name, value);
            });
        }
        requestHeaders.put("Accept", "text/plain; version=0.0.4");
        var basic = this.username != null || this.password != null;
        var bearer = this.bearerToken != null;
        if (basic && (this.username == null || this.password == null)) {
            throw new IllegalArgumentException("Set both username and password for basic authentication");
        }
        if ((basic && bearer) || ((basic || bearer) && requestHeaders.containsKey("Authorization"))) {
            throw new IllegalArgumentException("Use only one authentication method: basic, bearerToken or Authorization header");
        }
        if (basic) {
            configuration.auth(
                BasicAuthConfiguration.builder()
                    .username(this.username)
                    .password(this.password)
                    .build()
            );
        }
        if (bearer) {
            var rBearerToken = runContext.render(this.bearerToken).as(String.class)
                .filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalArgumentException("bearerToken rendered to an empty value; check the secret or expression it references"));
            requestHeaders.put("Authorization", "Bearer " + rBearerToken);
        }
        var request = HttpRequest.builder().uri(endpoint).method("GET");
        requestHeaders.forEach(request::addHeader);
        var result = new AtomicReference<Output>();
        try (var client = new HttpClient(runContext, configuration.build())) {
            // Consume the response while the HTTP client owns the stream.
            client.request(request.build(), response ->
            {
                try {
                    result.set(readResponse(runContext, response, rFetchType, rNamePrefix, rMaxSamples));
                } catch (IOException e) {
                    throw new UncheckedIOException("Unable to read or store Prometheus samples", e);
                }
            });
        }
        return result.get();
    }

    private static URI endpoint(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("url must be a valid HTTP(S) endpoint");
        }
        if (
            !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
        ) {
            throw new IllegalArgumentException("url must be an HTTP(S) endpoint without embedded credentials or a fragment");
        }
        return uri;
    }

    private Output readResponse(RunContext runContext, HttpResponse<InputStream> response, FetchType mode, String prefix, int limit) throws IOException {
        var status = response.getStatus().getCode();
        if (status >= 300 && status < 400) {
            throw new IllegalArgumentException("Prometheus scrape failed with HTTP " + status + "; redirects are not followed; use the final exporter URL");
        }
        if (status < 200 || status >= 300) {
            throw new IllegalArgumentException("Prometheus scrape failed with HTTP " + status + "; check the endpoint and its authentication");
        }
        if (response.getBody() == null) {
            throw new IllegalArgumentException("Prometheus response contains no samples; check the /metrics endpoint");
        }
        // OpenMetrics timestamps use seconds instead of the milliseconds used by this parser.
        if (
            response.getHeaders() != null && response.getHeaders().firstValue("Content-Type")
                .map(value -> value.split(";", 2)[0].strip().equalsIgnoreCase("application/openmetrics-text"))
                .orElse(false)
        ) {
            throw new IllegalArgumentException("OpenMetrics is not supported; configure the exporter to return Prometheus text format 0.0.4");
        }
        // Reject invalid UTF-8 instead of silently replacing bytes in names or labels.
        try (
            var reader = new InputStreamReader(
                response.getBody(), StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            )
        ) {
            if (mode == FetchType.STORE) {
                var file = runContext.workingDir().createTempFile(".ion");
                long count;
                try (var output = new BufferedOutputStream(Files.newOutputStream(file), FileSerde.BUFFER_SIZE)) {
                    count = PrometheusTextParser.parse(reader, prefix, limit, PrometheusTextParser.boundedOutput(sample -> FileSerde.write(output, sample.asMap())));
                }
                // Upload only after parsing and closing the file successfully.
                var uri = runContext.storage().putFile(file.toFile());
                return Output.builder().uri(uri).count(count).build();
            }
            var samples = new ArrayList<Map<String, Object>>();
            var emit = PrometheusTextParser.boundedOutput(sample -> samples.add(sample.asMap()));
            var count = PrometheusTextParser.parse(reader, prefix, limit, sample ->
            {
                if (mode == FetchType.FETCH || samples.isEmpty()) {
                    emit.accept(sample);
                }
            });
            var output = Output.builder().count(count);
            if (mode == FetchType.FETCH) {
                output.samples(samples);
            } else if (!samples.isEmpty()) {
                output.sample(samples.getFirst());
            }
            return output.build();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Prometheus response is not valid UTF-8; check the exporter encoding", e);
        }
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {
        @Schema(title = "Number of matching samples")
        private long count;

        @Schema(
            title = "URI of the stored samples",
            description = """
                Only set in STORE mode. Each Ion record contains name, type, labels, numeric value (including NaN and infinities), and optional timestamp (milliseconds) and help.
                """
        )
        private URI uri;

        @Schema(
            title = "Matching samples",
            description = """
                Only set in FETCH mode.
                """
        )
        private List<Map<String, Object>> samples;

        @Schema(
            title = "First matching sample",
            description = """
                Only set in FETCH_ONE mode when a sample matches; count still reports all matching samples.
                """
        )
        private Map<String, Object> sample;
    }
}
