package dev.feddi.federation.app;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphClient;
import dev.feddi.federation.extension.SubgraphSettings;
import graphql.ExecutionResult;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The connection settings of the definition, as the built-in client factory applies them. */
@ParameterizedClass
@ValueSource(strings = {"reactor", "direct"})
class SubgraphConnectionPoolTest {
    @Parameter
    String transport;
    private DefaultSubgraphClient client;

    private static final OperationDefinition QUERY = Parser.parse("{ hello }")
        .getDefinitionsOfType(OperationDefinition.class).get(0);

    private final AtomicInteger connections = new AtomicInteger();
    private DisposableServer server;

    @AfterEach
    void stopServer() {
        if (client != null) {
            client.closePools();
        }
        if (server != null) {
            server.disposeNow();
        }
    }

    @Test
    void replacesConnectionsIdleLongerThanTheMaximum() throws Exception {
        start();
        client = create(Map.of("maxIdleTimeMs", 100L));

        call(client);
        int afterFirst = connections.get();
        Thread.sleep(500);
        call(client);

        assertThat(connections.get() - afterFirst).as("new connections").isEqualTo(1);
    }

    @Test
    void reusesConnectionsWithinTheMaximumIdleTime() throws Exception {
        start();
        client = create(Map.of("maxIdleTimeMs", 10_000L));

        call(client);
        int afterFirst = connections.get();
        Thread.sleep(500);
        call(client);

        assertThat(connections.get() - afterFirst).as("new connections").isZero();
    }

    @Test
    void requestsWaitForAConnectionWhenAllAreInUse() {
        // Many more requests than connections: they queue for one (as with Reactor Netty's default pool), instead of
        // failing once more than twice the connections wait
        start(Mono.delay(Duration.ofMillis(50)));
        client = create(Map.of("maxConnections", 1));

        List<ExecutionResult> results = Flux.range(0, 10)
            .flatMap(i -> client.execute(QUERY, Map.of(), FeddiGatewayRequestContext.empty()))
            .collectList()
            .block(Duration.ofSeconds(10));

        assertThat(results).hasSize(10).allSatisfy(result -> assertThat(result.<Object>getData()).isNotNull());
        assertThat(connections).hasValue(1);
    }

    @Test
    void opensAConnectionPerConcurrentCallByDefault() {
        // Reactor Netty's default pool (twice the cores, at least 16) would make most of these wait for a connection
        // Keep every connection busy until the last call arrives, even on a slow test host.
        int calls = 40;
        var remaining = new AtomicInteger(calls);
        Sinks.Empty<Void> allReceived = Sinks.empty();
        start(Mono.defer(() -> {
            if (remaining.decrementAndGet() == 0) {
                allReceived.tryEmitEmpty();
            }
            return allReceived.asMono();
        }));
        client = create(Map.of());

        Flux.range(0, calls)
            .flatMap(i -> client.execute(QUERY, Map.of(), FeddiGatewayRequestContext.empty()))
            .blockLast(Duration.ofSeconds(10));

        assertThat(connections).hasValue(calls);
    }

    @Test
    void givesUpConnectingAfterTheConnectTimeout() {
        // A non-routable address: connecting hangs until the timeout
        client = create(Map.of("url", "http://10.255.255.1:81/graphql", "connectTimeoutMs", 300L));

        long start = System.nanoTime();
        assertThatThrownBy(() -> call(client)).hasRootCauseInstanceOf(ConnectTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    private static void call(SubgraphClient client) {
        assertThat(client.execute(QUERY, Map.of(), FeddiGatewayRequestContext.empty()).block().<Object>getData())
            .isNotNull();
    }

    private DefaultSubgraphClient create(Map<String, Object> extra) {
        Map<String, Object> config = new java.util.HashMap<>(extra);
        if (server != null) {
            config.put("url", "http://localhost:" + server.port() + "/graphql");
        }
        config.put("transport", transport);
        return (DefaultSubgraphClient) new DefaultSubgraphClientFactory(null)
            .create("accounts", new SubgraphSettings(config));
    }

    private void start() {
        start(Mono.empty());
    }

    private void start(Mono<?> beforeResponse) {
        server = HttpServer.create().port(0)
            // Once per channel (doOnConnection is once per request)
            .doOnChannelInit((observer, channel, address) -> connections.incrementAndGet())
            .handle((request, response) -> request.receive().then(beforeResponse).then(response.status(HttpResponseStatus.OK)
                .header("Content-Type", "application/json")
                .sendString(Mono.just("{\"data\":{\"hello\":\"world\"}}")).then()))
            .bindNow();
    }
}
