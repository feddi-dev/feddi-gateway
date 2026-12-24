package dev.feddi.federation.app;

import dev.feddi.federation.extension.FeddiGatewayDefinition;
import dev.feddi.federation.extension.FeddiGatewaySettings;
import dev.feddi.federation.extension.SubgraphDefinition;
import dev.feddi.federation.extension.SubgraphSettings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectPoolLifecycleTest {
    private final FeddiGatewayHolder holder = new FeddiGatewayHolder();
    private final FeddiGatewayReloadService reload = new FeddiGatewayReloadService(holder,
        new DefaultSubgraphClientFactory(null), new FeddiGatewayMetrics(new SimpleMeterRegistry()),
        null, new FeddiGatewayConfigFile());

    private FeddiGatewayDefinition definition(Map<String, Object> overrides) {
        var config = new HashMap<String, Object>();
        config.put("url", "http://localhost/graphql");
        config.put("transport", "direct");
        config.putAll(overrides);
        return new FeddiGatewayDefinition(Map.of("accounts", new SubgraphDefinition(
            "type Query { hello: String }", new SubgraphSettings(config))), FeddiGatewaySettings.defaults());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reloadDrainsOnlyAfterLastOperationCompletesOrCancels(boolean cancel) {
        reload.reload(definition(Map.of())).block();
        var old = holder.get();
        var pools = new FeddiGatewayHolder.Pools();
        var closed = new AtomicInteger();
        pools.register(closed::incrementAndGet);
        holder.publish(old, pools);
        pools.release();
        var nextStep = Sinks.empty();
        var request = holder.withGateway(gateway -> nextStep.asMono().then(Mono.fromCallable(() -> {
            assertThat(gateway).isSameAs(old);
            assertThat(closed).hasValue(0);
            return "done";
        })));
        var first = request.toFuture();
        var second = request.toFuture();
        reload.reload(definition(Map.of("transport", "reactor"))).block();
        assertThat(holder.withGateway(Mono::just).block()).isNotSameAs(old);
        first.cancel(false);
        assertThat(closed).hasValue(0);
        if (cancel) {
            second.cancel(false);
        } else {
            nextStep.tryEmitEmpty();
            assertThat(second.join()).isEqualTo("done");
        }
        assertThat(closed).hasValue(1);
        holder.shutdown();
        assertThat(holder.isInitialized()).isFalse();
        assertThatThrownBy(() -> reload.reload(definition(Map.of())).block())
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invalidCandidateLeavesTheActiveGatewayUntouched() {
        reload.reload(definition(Map.of())).block();
        var active = holder.get();
        for (var invalid : java.util.List.<Map<String, Object>>of(Map.of("maxPendingRequests", 0),
            Map.of("pendingTimeoutMs", 0.5), Map.of("maxConnections", -1), Map.of("transport", "typo"),
            Map.of("transport", "reactor", "maxPendingRequests", 3), Map.of("url", "https://localhost/graphql"),
            Map.of("maxResponseBytes", Long.MAX_VALUE))) {
            assertThatThrownBy(() -> reload.reload(definition(invalid)).block())
                .isInstanceOf(FeddiGatewayDefinitionException.class);
            assertThat(holder.get()).isSameAs(active);
        }
        holder.shutdown();
    }
}
