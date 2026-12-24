package dev.feddi.federation.app;

import dev.feddi.federation.engine.executor.SubgraphTimeoutException;
import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphSettings;
import graphql.ExecutionResultImpl;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.DefaultEventLoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TimeoutAwareSubgraphClientTest {

    private static final OperationDefinition OPERATION = Parser.parse("{ products { id } }")
        .getDefinitionsOfType(OperationDefinition.class).getFirst();

    private final DefaultEventLoop loop = new DefaultEventLoop();

    @AfterEach
    void shutDown() {
        loop.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "reactor"})
    void builtInTimeoutIsReportedOnlyForTheSelectedTransport(String transport) {
        var registry = new SimpleMeterRegistry();
        var server = HttpServer.create().host("127.0.0.1").port(0)
            .handle((request, response) -> request.receive().then(Mono.never())).bindNow();
        var factory = new DefaultSubgraphClientFactory(null, null, registry);
        var delegate = (DefaultSubgraphClient) factory.create("catalog", new SubgraphSettings(Map.of(
            "url", "http://127.0.0.1:" + server.port() + "/graphql", "transport", transport)));
        try {
            var client = new TimeoutAwareSubgraphClient(delegate, "catalog", Duration.ofMillis(100));
            assertThatThrownBy(() -> client.execute(OPERATION, Map.of(), FeddiGatewayRequestContext.empty())
                .block(Duration.ofSeconds(5))).isInstanceOf(SubgraphTimeoutException.class);
            var counter = registry.find("feddi.gateway.subgraph.direct.timeouts").tag("subgraph", "catalog").counter();
            if ("direct".equals(transport)) {
                assertThat(counter.count()).isEqualTo(1);
            } else {
                assertThat(counter).isNull();
            }
        } finally {
            delegate.closePools();
            server.disposeNow();
            registry.close();
        }
    }

    @Test
    void subscribersKeepSeparateContextsAcrossTheTimeoutBoundary() {
        PerEntitySubgraphClient delegate = (operation, variables, context) -> Mono.deferContextual(view ->
            Mono.just(ExecutionResultImpl.newExecutionResult().data(view.get("caller")).build()));
        var client = new TimeoutAwareSubgraphClient(delegate, "catalog", Duration.ofSeconds(5));
        var call = client.execute(OPERATION, Map.of(), FeddiGatewayRequestContext.empty());
        for (String caller : java.util.List.of("one", "two")) {
            var result = call.contextWrite(ctx -> ctx.put("caller", caller)).block();
            assertThat((Object) result.getData()).isEqualTo(caller);
        }
    }

    @Test
    void callStartedOnAnEventLoopTimesOutOnThatLoop() throws Exception {
        PerEntitySubgraphClient slow = (operation, variables, context) -> Mono.never();
        var client = new TimeoutAwareSubgraphClient(slow, "catalog", Duration.ofMillis(50));
        var signal = new CompletableFuture<Thread>();
        var error = new CompletableFuture<Throwable>();

        loop.execute(() -> client.execute(OPERATION, Map.of(), FeddiGatewayRequestContext.empty())
            .subscribe(result -> { }, e -> {
                signal.complete(Thread.currentThread());
                error.complete(e);
            }));

        assertThat(error.get(5, TimeUnit.SECONDS)).isInstanceOf(SubgraphTimeoutException.class);
        Thread loopThread = loop.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
        assertThat(signal.get()).isSameAs(loopThread);
    }

    @Test
    void callStartedOnAnEventLoopThatAnswersInTimeKeepsItsResult() throws Exception {
        PerEntitySubgraphClient fast = (operation, variables, context) -> Mono.just(
            ExecutionResultImpl.newExecutionResult().data(Map.of("ok", true)).build());
        var client = new TimeoutAwareSubgraphClient(fast, "catalog", Duration.ofMillis(50));
        var data = new CompletableFuture<Object>();

        loop.execute(() -> client.execute(OPERATION, Map.of(), FeddiGatewayRequestContext.empty())
            .subscribe(result -> data.complete(result.getData()), data::completeExceptionally));

        assertThat(data.get(5, TimeUnit.SECONDS)).isEqualTo(Map.of("ok", true));
    }

    @Test
    void timerOffAnEventLoopIsTheParallelScheduler() {
        assertThat(TimeoutAwareSubgraphClient.timer()).isSameAs(Schedulers.parallel());
    }

    @Test
    void timerOnAnEventLoopIsCachedPerLoop() throws Exception {
        var first = loop.submit(TimeoutAwareSubgraphClient::timer).get(5, TimeUnit.SECONDS);
        var second = loop.submit(TimeoutAwareSubgraphClient::timer).get(5, TimeUnit.SECONDS);

        assertThat(first).isSameAs(second).isNotSameAs(Schedulers.parallel());
    }
}
