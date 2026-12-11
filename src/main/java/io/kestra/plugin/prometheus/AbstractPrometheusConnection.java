package io.kestra.plugin.prometheus;

import java.util.Map;

import io.kestra.core.http.client.configurations.BasicAuthConfiguration;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.*;
import lombok.experimental.SuperBuilder;

/**
 * Connection settings shared by the Prometheus tasks: basic auth, extra headers and HTTP client options.
 */
@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractPrometheusConnection extends Task {
    @Schema(
        title = "Basic auth username",
        description = "Optional username used for HTTP basic authentication"
    )
    @PluginProperty(secret = true, group = "connection")
    protected Property<String> username;

    @Schema(
        title = "Basic auth password",
        description = "Optional password paired with `username` for HTTP basic authentication"
    )
    @PluginProperty(group = "connection", secret = true)
    protected Property<String> password;

    @Schema(
        title = "Additional HTTP headers",
        description = "Headers added to every Prometheus request; later values override duplicates"
    )
    @PluginProperty(group = "advanced")
    public Property<Map<String, String>> headers;

    @Schema(
        title = "HTTP client options",
        description = "Override client settings such as timeouts, TLS, or proxy. Defaults to standard Kestra HTTP configuration"
    )
    @PluginProperty(group = "advanced")
    protected HttpConfiguration options;

    /**
     * Builds the HTTP configuration from {@link #options}, adding basic auth when both credentials are set.
     */
    protected HttpConfiguration.HttpConfigurationBuilder httpConfiguration() {
        var optionsBuilder = options != null ? options.toBuilder() : HttpConfiguration.builder();

        if (this.username != null && this.password != null) {
            optionsBuilder.auth(
                BasicAuthConfiguration.builder()
                    .username(this.username)
                    .password(this.password)
                    .build()
            );
        }

        return optionsBuilder;
    }
}
