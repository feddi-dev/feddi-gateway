package dev.feddi.circuitbreaker;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphRequest.Kind;
import dev.feddi.federation.extension.SubgraphResponse;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubgraphCircuitBreakerTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class App {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(App.class)
        .withPropertyValues("spring.cloud.circuitbreaker.resilience4j.disable-time-limiter=true",
            "resilience4j.circuitbreaker.instances.products.minimum-number-of-calls=2",
            "resilience4j.circuitbreaker.instances.products.sliding-window-size=2");

    private static SubgraphRequest request(String name, Kind kind) {
        return new SubgraphRequest(name, URI.create("https://example.test"), kind,
            FeddiGatewayRequestContext.empty(), new HttpHeaders(), new byte[0]);
    }

    @Test
    void offByDefault() {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(SubgraphExchangeFilter.class));
    }

    @Test
    void recordsFailuresAndOpensOnlyTheAffectedCircuit() {
        runner.withPropertyValues("feddi.gateway.subgraph.circuit-breaker.enabled=true").run(ctx -> {
            var filter = ctx.getBean(SubgraphExchangeFilter.class);
            var products = request("products", Kind.SINGLE);
            var unavailable = new SubgraphResponse(503, HttpHeaders.EMPTY, new byte[0]);
            var badRequest = new SubgraphResponse(400, HttpHeaders.EMPTY, new byte[0]);
            assertThat(filter.filter(products, r -> Mono.just(unavailable)).block()).isSameAs(unavailable);
            assertThatThrownBy(() -> filter.filter(request("products", Kind.VARIABLE_BATCH),
                r -> Mono.error(new IllegalStateException("transport"))).block()).hasMessage("transport");
            var registry = ctx.getBean(CircuitBreakerRegistry.class);
            assertThat(registry.circuitBreaker("products").getState()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThatThrownBy(() -> filter.filter(products, r -> {
                throw new AssertionError("must not send");
            }).block()).isInstanceOf(CallNotPermittedException.class);
            assertThat(filter.filter(request("products", Kind.PROBE), r -> Mono.just(badRequest)).block())
                .isSameAs(badRequest);
            assertThat(filter.filter(request("reviews", Kind.SINGLE), r -> Mono.just(badRequest)).block())
                .isSameAs(badRequest);
            assertThat(registry.circuitBreaker("reviews").getMetrics().getNumberOfSuccessfulCalls()).isOne();
        });
    }
}
