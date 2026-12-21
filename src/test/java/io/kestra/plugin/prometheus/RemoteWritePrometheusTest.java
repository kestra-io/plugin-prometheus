package io.kestra.plugin.prometheus;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Runs against the Prometheus of docker-compose-ci.yml, started with {@code --web.enable-remote-write-receiver}.
 */
@KestraTest
class RemoteWritePrometheusTest {
    @Inject
    RunContextFactory runContextFactory;

    @Test
    void samplesAreQueryableAfterRemoteWrite() throws Exception {
        String run = UUID.randomUUID().toString();

        RemoteWrite.Output output = RemoteWrite.builder()
            .id("remote_write_" + IdUtils.create())
            .type(RemoteWrite.class.getName())
            .url(Property.ofValue("http://localhost:9090/api/v1/write"))
            .from(
                List.of(
                    Map.of("name", "kestra_remote_write_test", "labels", Map.of("run", run, "series", "a"), "value", "42.5"),
                    Map.of("name", "kestra_remote_write_test", "labels", Map.of("run", run, "series", "b"), "value", 7)
                )
            )
            .build()
            .run(runContextFactory.of());

        assertThat(output.getCount(), is(2L));

        Query.Output query = Query.builder()
            .url(Property.ofValue("http://localhost:9090"))
            .query(Property.ofValue("kestra_remote_write_test{run=\"" + run + "\", series=\"a\"}"))
            .fetchType(Property.ofValue(FetchType.FETCH))
            .build()
            .run(runContextFactory.of());

        assertThat(query.getTotal(), is(1));
        assertThat(query.getMetrics().getFirst().getValue(), is("42.5"));
    }
}
