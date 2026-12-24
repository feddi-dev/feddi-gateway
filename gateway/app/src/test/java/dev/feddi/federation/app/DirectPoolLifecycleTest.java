package dev.feddi.federation.app;

import dev.feddi.federation.extension.FeddiGatewayDefinition;
import dev.feddi.federation.extension.FeddiGatewaySettings;
import dev.feddi.federation.extension.SubgraphDefinition;
import dev.feddi.federation.extension.SubgraphSettings;
import graphql.ExecutionInput;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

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
    @ValueSource(booleans = {true, false})
    void acquisitionRetriesWhenReloadRacesWithRetainingTheOldPools(boolean replaceBeforeRetain) {
        assertThat(holder.get()).isNull();
        reload.reload(definition(Map.of())).block();
        var old = holder.get();
        reload.reload(definition(Map.of("transport", "reactor"))).block();
        var replacement = holder.get();
        var pools = spy(new FeddiGatewayHolder.Pools());
        var closed = new AtomicInteger();
        pools.register(closed::incrementAndGet);
        holder.publish(old, pools);
        pools.release();

        // Force both interleavings without depending on thread scheduling or sleeps.
        doAnswer(invocation -> {
            if (replaceBeforeRetain) {
                holder.set(replacement);
                return invocation.callRealMethod();
            }
            var retained = invocation.callRealMethod();
            holder.set(replacement);
            assertThat(closed).hasValue(0);
            return retained;
        }).when(pools).retain();

        assertThat(holder.withGateway(Mono::just).block()).isSameAs(replacement);
        assertThat(closed).hasValue(1);
        holder.shutdown();
    }

    @Test
    void cancelledCandidateCannotBePublishedAndLateResourcesCloseImmediately() {
        reload.reload(definition(Map.of())).block();
        var active = holder.get();
        var cancelled = new FeddiGatewayHolder.Pools();
        cancelled.release();
        var closed = new AtomicInteger();
        cancelled.register(closed::incrementAndGet);
        assertThat(closed).hasValue(1);
        assertThatThrownBy(() -> holder.publish(active, cancelled)).isInstanceOf(IllegalStateException.class);
        assertThat(holder.get()).isSameAs(active);
        holder.shutdown();
    }

    @Test
    void shutdownStopsNewOperationsAndDrainsTheOutstandingLease() {
        reload.reload(definition(Map.of())).block();
        var pools = new FeddiGatewayHolder.Pools();
        var closed = new AtomicInteger();
        pools.register(closed::incrementAndGet);
        holder.publish(holder.get(), pools);
        pools.release();
        var pending = holder.withGateway(gateway -> Mono.never()).subscribe();
        holder.shutdown();
        assertThat(holder.get()).isNull();
        assertThat(closed).hasValue(0);
        pending.dispose();
        assertThat(closed).hasValue(1);
    }

    @Test
    void retiredDirectClientCannotOpenAPoolOnLateSubscription() {
        var client = (DefaultSubgraphClient) new DefaultSubgraphClientFactory(null).create("accounts",
            new SubgraphSettings(Map.of("url", "http://localhost/graphql", "transport", "direct")));
        var probe = client.supportsVariableBatching();
        client.closePools();
        assertThatThrownBy(() -> probe.block(Duration.ofSeconds(5)))
            .isInstanceOf(IllegalStateException.class).hasMessage("Subgraph pools closed");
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
    void aSecondStepCanUseTheOldPoolAfterReloadAndTheSocketThenCloses() {
        var disconnected = Sinks.empty();
        var server = HttpServer.create().host("127.0.0.1").port(0)
            .doOnConnection(connection -> connection.onDispose(() -> disconnected.tryEmitEmpty()))
            .handle((request, response) -> request.receive().then(
                response.sendString(Mono.just("{\"data\":{\"hello\":\"world\"}}")).then())).bindNow();
        try {
            var url = "http://127.0.0.1:" + server.port() + "/graphql";
            reload.reload(definition(Map.of("url", url, "batching", "none"))).block();
            var input = ExecutionInput.newExecutionInput().query("{ hello }").build();
            var firstStep = Sinks.empty();
            var nextStep = Sinks.empty();
            var result = holder.withGateway(gateway -> gateway.execute(input).flatMap(first -> {
                assertThat(first.executionResult().getErrors()).isEmpty();
                firstStep.tryEmitEmpty();
                return nextStep.asMono().then(Mono.defer(() -> gateway.execute(input)));
            })).toFuture();
            firstStep.asMono().block(Duration.ofSeconds(5));
            reload.reload(definition(Map.of("transport", "reactor"))).block();
            nextStep.tryEmitEmpty();
            var response = Mono.fromFuture(result).block(Duration.ofSeconds(5));
            assertThat(response.executionResult().getErrors()).isEmpty();
            disconnected.asMono().block(Duration.ofSeconds(2));
        } finally {
            holder.shutdown();
            server.disposeNow();
        }
    }

    @Test
    void defaultSelectsOnlySupportedPlainHttpAndHonorsExplicitRollback() {
        var factory = new DefaultSubgraphClientFactory(null);
        String url = "http://localhost/graphql";
        var plain = (DefaultSubgraphClient) factory.create("plain", new SubgraphSettings(Map.of("url", url)));
        assertThat(plain.directMetrics()).isNotNull();
        for (var config : java.util.List.<Map<String, Object>>of(
            Map.of("url", "https://localhost/graphql"), Map.of("url", url, "transport", "reactor"),
            Map.of("url", url, "connectTimeoutMs", Long.MAX_VALUE),
            Map.of("url", url, "maxResponseBytes", Long.MAX_VALUE), Map.of("url", url, "maxIdleTimeMs", Long.MAX_VALUE))) {
            var client = (DefaultSubgraphClient) factory.create("other", new SubgraphSettings(config));
            assertThat(client.directMetrics()).isNull();
        }
    }

    @Test
    void invalidCandidateLeavesTheActiveGatewayUntouched() {
        reload.reload(definition(Map.of())).block();
        var active = holder.get();
        for (var invalid : java.util.List.<Map<String, Object>>of(Map.of("maxPendingRequests", 0),
            Map.of("url", " "), Map.of("maxPendingRequests", "many"),
            Map.of("transport", "reactor", "pendingTimeoutMs", 100),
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
