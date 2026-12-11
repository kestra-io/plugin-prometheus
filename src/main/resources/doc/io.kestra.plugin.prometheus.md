# How to use the Prometheus plugin

Query metrics from Prometheus, push metrics to Pushgateway, and send samples to any remote write endpoint from Kestra flows.

## Authentication

Set `url` on each task to your Prometheus or Pushgateway endpoint. For basic auth, set `username` and `password`; `RemoteWrite` also accepts a bearer `token`. Pass additional HTTP headers via `headers`. Store secrets in [secrets](https://kestra.io/docs/concepts/secret) and set connection properties on each task.

## Tasks

`Query` runs an instant PromQL query set in `query` against the Prometheus server at `url` (default `http://localhost:9090`). Optionally set `time` for a specific evaluation timestamp (RFC3339 or Unix). Control result handling with `fetchType`: `NONE` (default), `FETCH`, `FETCH_ONE`, or `STORE`.

`Push` sends metrics to Pushgateway at `url` (default `http://localhost:9091`) — set `job` as the Prometheus job label and `metrics` as a list of metric objects, each with `name`, `value`, and optional `labels`. Optionally set `instance` to add an instance label.

`RemoteWrite` sends samples to a [remote write](https://prometheus.io/docs/specs/prw/remote_write_spec/) endpoint at `url` (for example `http://prometheus:9090/api/v1/write`, or the push URL of Mimir, Cortex, Thanos Receive, VictoriaMetrics or Grafana Cloud). A self-hosted Prometheus must run with `--web.enable-remote-write-receiver`. Set `from` to an inline list of records or the `kestra://` URI of a stored ION file; each record has `name`, optional `labels`, `value` and optional `timestamp` (defaults to when the task starts). Samples are sent in batches of `batchSize` (default 1000). Unlike `Push`, every sample keeps its timestamp, so the result is a time series rather than the last value. Set headers such as `X-Scope-OrgID` for multi-tenant backends. A 5xx or 429 response fails the task as retryable: set the task `retry` property to retry it.

`Trigger` polls Prometheus on a schedule (default 60 seconds) with a PromQL `query` and starts one execution when results are non-empty.
