package dev.feddi.federation.app;

import io.netty.channel.EventLoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.HttpResources;
import reactor.netty.http.server.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectSubgraphTransportTest {
    private final EventLoop loop = HttpResources.get().onServer(true).next();
    private DisposableServer server;

    @AfterEach
    void stop() {
        server.disposeNow();
    }

    private DirectSubgraphTransport client(int limit) {
        return new DirectSubgraphTransport(loop, new InetSocketAddress("127.0.0.1", server.port()),
            "127.0.0.1:" + server.port(), "/graphql?arg=a%20b",
            new DirectSubgraphTransport.Settings(1, 1000, 3000), limit, "test");
    }

    private Mono<DefaultSubgraphClient.HttpResponse> call(DirectSubgraphTransport client) {
        return client.post(new byte[] {'{', '}'}, headers -> headers.set("X-Client", "test"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsOversizedResponsesAndReleasesTheConnectionSlot(boolean chunked) {
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
            request.receive().then(response.sendString(count.incrementAndGet() == 1
                ? chunked ? Flux.just("abc", "def") : Mono.just("abcdef")
                : Mono.just("done")).then())).bindNow();
        var client = client(4);
        assertThatThrownBy(() -> call(client).block(Duration.ofSeconds(5)))
            .isInstanceOf(DefaultSubgraphClient.SubgraphResponseTooLargeException.class);
        assertThat(call(client).block(Duration.ofSeconds(5)).body()).hasSize(4);
    }

    @Test
    void cancellationRemovesQueuedWorkBeforeItCanReachTheServer() {
        var arrived = Sinks.<Void>empty();
        var release = Sinks.<Void>empty();
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            if (count.incrementAndGet() == 1) {
                arrived.tryEmitEmpty();
                return request.receive().then(release.asMono()).then(response.sendString(Mono.just("one")).then());
            }
            return request.receive().then(response.sendString(Mono.just("next")).then());
        }).bindNow();
        var client = client(100);
        var first = call(client).toFuture();
        arrived.asMono().block(Duration.ofSeconds(5));
        var queued = call(client).subscribe();
        queued.dispose();
        var next = call(client).toFuture();
        release.tryEmitEmpty();
        assertThat(first).succeedsWithin(Duration.ofSeconds(5));
        assertThat(next).succeedsWithin(Duration.ofSeconds(5));
        assertThat(count).hasValue(2);
    }

    @Test
    void cancellationDiscardsAnInFlightConnectionAndTheNextCallSucceeds() {
        var arrived = Sinks.empty();
        var count = new AtomicInteger();
        server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            if (count.incrementAndGet() == 1) {
                arrived.tryEmitEmpty();
                return request.receive().then(Mono.never());
            }
            return request.receive().then(response.sendString(Mono.just(
                request.uri() + ":" + request.requestHeaders().get("X-Client"))).then());
        }).bindNow();
        var client = client(100);
        var subscription = call(client).subscribe();
        arrived.asMono().block(Duration.ofSeconds(5));
        subscription.dispose();
        var response = call(client).block(Duration.ofSeconds(5));
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("/graphql?arg=a%20b:test");
    }
}
