# How to use the Prometheus plugin

Query metrics from Prometheus, scrape exporter endpoints, push metrics to Pushgateway, and send samples to any remote write endpoint from Kestra flows.

## Authentication

Set `url` on each task to your Prometheus or Pushgateway endpoint. For basic auth, set `username` and `password`; `RemoteWrite` also accepts a bearer `token`. Pass additional HTTP headers via `headers`. Store secrets in [secrets](https://kestra.io/docs/concepts/secret) and set connection properties on each task.

## Tasks

`Query` runs an instant PromQL query set in `query` against the Prometheus server at `url` (default `http://localhost:9090`). Optionally set `time` for a specific evaluation timestamp (RFC3339 or Unix). Control result handling with `fetchType`: `NONE` (default), `FETCH`, `FETCH_ONE`, or `STORE`.

`Push` sends metrics to Pushgateway at `url` (default `http://localhost:9091`) — set `job` as the Prometheus job label and `metrics` as a list of metric objects, each with `name`, `value`, and optional `labels`. Optionally set `instance` to add an instance label.

`RemoteWrite` sends samples to a [remote write](https://prometheus.io/docs/specs/prw/remote_write_spec/) endpoint at `url` (for example `http://prometheus:9090/api/v1/write`, or the push URL of Mimir, Cortex, Thanos Receive, VictoriaMetrics or Grafana Cloud). A self-hosted Prometheus must run with `--web.enable-remote-write-receiver`. Set `from` to an inline list of records or the `kestra://` URI of a stored ION file; each record has `name`, optional `labels`, `value` and optional `timestamp` (defaults to when the task run starts, the same across retry attempts). Samples are sent in batches of `batchSize` (default 1000). Unlike `Push`, every sample keeps its timestamp, so the result is a time series rather than the last value. Set headers such as `X-Scope-OrgID` for multi-tenant backends. A 5xx or 429 response fails the task as retryable: set the task `retry` property to retry it.

`Trigger` polls Prometheus on a schedule (default 60 seconds) with a PromQL `query` and starts one execution when results are non-empty.

## Scrape exporter metrics

`Scrape` makes an HTTP GET request to the complete exporter URL (for example, `http://node-exporter:9100/metrics`). It sets the `Accept` header to Prometheus text exposition format 0.0.4, not PromQL JSON or OpenMetrics. Responses explicitly identified as OpenMetrics are rejected. Use `username` and `password`, `bearerToken`, or an `Authorization` header for authentication; do not combine these methods. Redirects are not followed. Custom header names must be unique regardless of case.

Use `options.proxy` for a proxy and `options.ssl` for TLS settings, as with the other Prometheus tasks. Certificate verification remains enabled unless `options.ssl.insecureTrustAllCertificates` is explicitly true; use the worker trust store for private CAs and reserve insecure TLS for testing. Configure endpoint authentication using the dedicated task properties, not `options.auth`. HTTP request and response logging (`options.logs`) is not supported to avoid logging credentials or metric values. `requestTimeout` overrides `options.timeout`, redirects remain disabled, and the task handles all response status codes itself.

By default, `fetchType: STORE` writes one Ion record per matching sample to internal storage. `uri` identifies the file and `count` gives the total number of matching samples. In `FETCH` mode, `samples` contains all matching records. In `FETCH_ONE` mode, `sample` contains only the first matching record, while `count` still reports all matches. An optional `namePrefix` retains metric names that start with the literal prefix. If no samples match the prefix, the count is zero.

Each record has `name`, `type`, `labels` and numeric `value`. Labels retain the order supplied by the exporter. It also contains `timestamp` when supplied by the exporter (integer milliseconds since the Unix epoch) and `help` when supplied by the metric family. Values include `NaN`, positive infinity and negative infinity. Histogram buckets, sums, and counts and summary quantiles, sums, and counts are separate samples; they retain their family type. Missing TYPE metadata means `UNTYPED`. Exporters must provide HELP and TYPE metadata before the corresponding samples; late metadata is rejected to avoid emitting inconsistent records.

`requestTimeout` defaults to `PT30S` and bounds the HTTP connection and read-idle time (1 second to 5 minutes). Use Kestra's inherited `timeout` if a total task deadline is needed. `maxSamples` defaults to 100,000 and accepts 1 through 1,000,000, counting even samples excluded by the prefix. Responses are limited to 32 Mi characters and lines to 1 Mi character, with a required final newline. To prevent a long HELP description repeated across many samples from exhausting storage or task output limits, the total HELP text in emitted records is limited to 64 Mi characters. Non-2xx responses, an empty or comment-only response, malformed samples, invalid UTF-8, and exceeded limits fail the task rather than silently discarding invalid input. The STORE mode does not publish a partial file when parsing fails.

```yaml
id: prometheus_scrape
namespace: company.team

tasks:
  - id: scrape
    type: io.kestra.plugin.prometheus.Scrape
    url: "http://node-exporter:9100/metrics"
  - id: log_count
    type: io.kestra.plugin.core.log.Log
    message: "Scraped {{ outputs.scrape.count }} samples"
```

```yaml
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
```
