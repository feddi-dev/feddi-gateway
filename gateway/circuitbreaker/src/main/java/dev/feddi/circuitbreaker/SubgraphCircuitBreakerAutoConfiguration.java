package dev.feddi.circuitbreaker;

import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphResponse;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.cloud.context.scope.refresh.RefreshScopeRefreshedEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.util.ConcurrentLruCache;
import reactor.core.publisher.Mono;

/** Delegates circuit state, thresholds and recovery to Spring Cloud. */
@AutoConfiguration
@ConditionalOnProperty(name = "feddi.gateway.subgraph.circuit-breaker.enabled", havingValue = "true")
public class SubgraphCircuitBreakerAutoConfiguration {
    private final ConcurrentLruCache<String, ReactiveCircuitBreaker> breakers;

    SubgraphCircuitBreakerAutoConfiguration(ReactiveCircuitBreakerFactory<?, ?> factory) {
        // Bound wrapper retention across schema reloads. Spring Cloud owns the actual circuit state.
        breakers = new ConcurrentLruCache<>(256, factory::create);
    }

    @EventListener(RefreshScopeRefreshedEvent.class)
    void invalidateBreakers() {
        breakers.clear();
    }

    @Bean
    @Order(-100)
    SubgraphExchangeFilter subgraphCircuitBreaker() {
        return (request, chain) -> {
            if (request.kind() == SubgraphRequest.Kind.PROBE) {
                return chain.exchange(request);
            }
            var breaker = breakers.get(request.subgraphName());
            var call = Mono.defer(() -> chain.exchange(request)).map(response -> {
                if (response.status() >= 500 && response.status() < 600) {
                    throw new ServerFailure(response);
                }
                return response;
            });
            // Preserve the original GraphQL response after the breaker records the HTTP failure.
            return breaker.run(call, error -> error instanceof ServerFailure failure
                ? Mono.just(failure.response) : Mono.error(error));
        };
    }

    private static final class ServerFailure extends RuntimeException {
        private final transient SubgraphResponse response;

        ServerFailure(SubgraphResponse response) {
            super("Subgraph HTTP " + response.status(), null, false, false);
            this.response = response;
        }
    }
}
