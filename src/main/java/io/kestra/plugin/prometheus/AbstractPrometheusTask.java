package io.kestra.plugin.prometheus;

import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;

import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractPrometheusTask<T extends io.kestra.core.models.tasks.Output> extends AbstractPrometheusConnection implements RunnableTask<T> {
    protected abstract HttpRequest buildRequest(RunContext runContext) throws Exception;

    protected abstract T handleResponse(RunContext runContext, HttpResponse<String> response) throws Exception;

    public T run(RunContext runContext) throws Exception {
        HttpRequest request = buildRequest(runContext);

        HttpConfiguration httpConfig = httpConfiguration().build();

        try (HttpClient client = new HttpClient(runContext, httpConfig)) {
            HttpResponse<String> response = client.request(request, String.class);

            if (response.getStatus().getCode() >= 400) {
                throw new RuntimeException("Prometheus call failed: " + response.getBody());
            }

            return handleResponse(runContext, response);
        }
    }
}
