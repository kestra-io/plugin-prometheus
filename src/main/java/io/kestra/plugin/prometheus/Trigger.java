package io.kestra.plugin.prometheus;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.conditions.ConditionContext;
import io.kestra.core.models.executions.Execution;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.models.triggers.*;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString(exclude = { "username", "password" })
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Poll Prometheus until query returns data",
    description = "Runs a PromQL query on a fixed interval (default PT60S) and starts an Execution once results are non-empty. Reuses Query task options including auth, headers, fetchType, and time"
)
@Plugin(
    examples = {
        @Example(
            title = "Trigger when a Prometheus query returns results",
            full = true,
            code = """
                id: prometheus_trigger
                namespace: company.team
                tasks:
                  - id: each
                    type: io.kestra.plugin.core.flow.ForEach
                    values: "{{ trigger.metrics }}"
                    tasks:
                      - id: log_metric
                        type: io.kestra.plugin.core.log.Log
                        message: "{{ fromJson(taskrun.value) }}"
                triggers:
                  - id: watch
                    type: io.kestra.plugin.prometheus.Trigger
                    interval: "PT30S"
                    url: "http://localhost:9090"
                    query: "kestra_test_metric > 100"
                    fetchType: FETCH
                """
        )
    }
)
public class Trigger extends AbstractTrigger implements PollingTriggerInterface, TriggerOutput<Query.Output> {
    @Schema(
        title = "Polling interval",
        description = "Delay between two polls of the Prometheus query; defaults to `PT60S`"
    )
    @PluginProperty(group = "execution")
    @Builder.Default
    private final Duration interval = Duration.ofSeconds(60);

    @Schema(title = "Username for basic authentication")
    @PluginProperty(secret = true, group = "connection")
    private Property<String> username;

    @Schema(title = "Password for basic authentication")
    @PluginProperty(secret = true, group = "connection")
    private Property<String> password;

    @Schema(title = "Evaluation timestamp for the query")
    @PluginProperty(group = "advanced")
    private Property<String> time;

    @Schema(title = "Prometheus server URL")
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> url;

    @Schema(title = "PromQL query to execute on each poll")
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> query;

    @Schema(title = "How to fetch the query result")
    @PluginProperty(group = "processing")
    @Builder.Default
    private Property<FetchType> fetchType = Property.ofValue(FetchType.NONE);

    @Schema(title = "Additional HTTP headers to send with the request")
    @PluginProperty(group = "advanced")
    private Property<Map<String, String>> headers;

    @Override
    public Optional<Execution> evaluate(ConditionContext conditionContext, TriggerContext context) throws Exception {
        RunContext runContext = conditionContext.getRunContext();
        Logger logger = runContext.logger();

        Query queryTask = Query.builder()
            .id(this.id)
            .type(Query.class.getName())
            .url(this.url)
            .query(this.query)
            .fetchType(this.fetchType)
            .time(this.time)
            .headers(this.headers)
            .username(this.username)
            .password(this.password)
            .build();

        Query.Output output = queryTask.run(runContext);
        logger.debug("Found '{}' results", output.getTotal());

        if (output.getTotal() == 0) {
            return Optional.empty();
        }

        return Optional.of(
            TriggerService.generateExecution(this, conditionContext, context, output)
        );
    }
}
