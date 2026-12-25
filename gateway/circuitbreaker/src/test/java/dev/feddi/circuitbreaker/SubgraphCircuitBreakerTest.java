package dev.feddi.circuitbreaker;

import dev.feddi.federation.extension.FeddiGatewayRequestContext;
import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest.Kind;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphResponse;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.cloud.context.scope.refresh.RefreshScopeRefreshedEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.net.URI;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SubgraphCircuitBreakerTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class App {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(App.class)
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withPropertyValues("resilience4j.circuitbreaker.instances.products.minimum-number-of-calls=2",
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
    void reusesTheWrapperUntilSpringCloudRefreshes() {
        var factory = mock(ReactiveCircuitBreakerFactory.class);
        var breaker = mock(ReactiveCircuitBreaker.class);
        var ok = new SubgraphResponse(200, HttpHeaders.EMPTY, new byte[0]);
        when(factory.create("reviews")).thenReturn(breaker);
        when(breaker.run(ArgumentMatchers.<Mono<SubgraphResponse>>any(), any())).thenReturn(Mono.just(ok));
        new ApplicationContextRunner().withBean(ReactiveCircuitBreakerFactory.class, () -> factory)
            .withUserConfiguration(SubgraphCircuitBreakerAutoConfiguration.class)
            .withPropertyValues("feddi.gateway.subgraph.circuit-breaker.enabled=true").run(ctx -> {
                var filter = ctx.getBean(SubgraphExchangeFilter.class);
                for (var kind : Kind.values()) {
                    assertThat(filter.filter(request("reviews", kind), r -> Mono.just(ok)).block()).isSameAs(ok);
                }
                verify(factory).create("reviews");
                ctx.publishEvent(new RefreshScopeRefreshedEvent());
                assertThat(filter.filter(request("reviews", Kind.SINGLE), r -> Mono.just(ok)).block()).isSameAs(ok);
                verify(factory, times(2)).create("reviews");
            });
    }

    @Test
    void gatewayDefaultsDoNotAddASecondConcurrencyLimit() {
        runner.withPropertyValues("feddi.gateway.subgraph.circuit-breaker.enabled=true").run(ctx -> {
            var filter = ctx.getBean(SubgraphExchangeFilter.class);
            var pending = Sinks.<SubgraphResponse>one();
            var started = new AtomicInteger();
            var calls = new ArrayList<Disposable>();
            var failures = new ArrayList<Throwable>();
            try {
                // Keep more than the default Resilience4j bulkhead capacity in flight together.
                for (int i = 0; i < 50; i++) {
                    calls.add(filter.filter(request("reviews", Kind.SINGLE), r -> {
                        started.incrementAndGet();
                        return pending.asMono();
                    }).subscribe(response -> { }, failures::add));
                }
                assertThat(failures).isEmpty();
                assertThat(started).hasValue(50);
            } finally {
                calls.forEach(Disposable::dispose);
            }
        });
    }

    @Test
    void rejectsSustainedTrafficAndRecoversAfterHealthyHalfOpenCalls() {
        runner.withPropertyValues("feddi.gateway.subgraph.circuit-breaker.enabled=true",
            "resilience4j.circuitbreaker.instances.products.permitted-number-of-calls-in-half-open-state=2",
            "resilience4j.circuitbreaker.instances.products.wait-duration-in-open-state=1h").run(ctx -> {
                var filter = ctx.getBean(SubgraphExchangeFilter.class);
                var breaker = ctx.getBean(CircuitBreakerRegistry.class).circuitBreaker("products");
                var failed = new SubgraphResponse(503, HttpHeaders.EMPTY, new byte[0]);
                var ok = new SubgraphResponse(200, HttpHeaders.EMPTY, new byte[0]);
                var attempts = new AtomicInteger();
                var outage = Sinks.<SubgraphResponse>one();
                var burst = Flux.range(0, 50).flatMap(i ->
                    filter.filter(request("products", Kind.SINGLE), r -> {
                        attempts.incrementAndGet();
                        return outage.asMono();
                    })).collectList().toFuture();
                assertThat(attempts).hasValue(50);
                outage.tryEmitValue(failed);
                assertThat(burst.orTimeout(5, TimeUnit.SECONDS).join()).hasSize(50).containsOnly(failed);
                assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

                for (int i = 0; i < 500; i++) {
                    assertThatThrownBy(() -> filter.filter(request("products", Kind.SINGLE), r -> {
                        attempts.incrementAndGet();
                        return Mono.just(ok);
                    }).block()).isInstanceOf(CallNotPermittedException.class);
                }
                assertThat(attempts).hasValue(50);
                // Advance the provider's recovery window deterministically without sleeping.
                breaker.transitionToHalfOpenState();
                for (int i = 0; i < 2; i++) {
                    assertThat(filter.filter(request("products", Kind.SINGLE), r -> Mono.just(failed)).block())
                        .isSameAs(failed);
                }
                assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
                breaker.transitionToHalfOpenState();
                for (int i = 0; i < 2; i++) {
                    assertThat(filter.filter(request("products", Kind.VARIABLE_BATCH), r -> Mono.just(ok)).block())
                        .isSameAs(ok);
                }
                assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
                assertThat(filter.filter(request("products", Kind.SINGLE), r -> Mono.just(ok)).block()).isSameAs(ok);
            });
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
