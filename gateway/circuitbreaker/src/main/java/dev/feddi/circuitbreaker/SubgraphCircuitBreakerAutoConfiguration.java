package dev.feddi.circuitbreaker;

import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphResponse;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import reactor.core.publisher.Mono;

/** Delegates circuit state, thresholds and recovery to Spring Cloud. */
@AutoConfiguration
@ConditionalOnProperty(name = "feddi.gateway.subgraph.circuit-breaker.enabled", havingValue = "true")
public class SubgraphCircuitBreakerAutoConfiguration {
    @Bean
    @Order(-100)
    SubgraphExchangeFilter subgraphCircuitBreaker(ReactiveCircuitBreakerFactory<?, ?> factory) {
        return (request, chain) -> {
            if (request.kind() == SubgraphRequest.Kind.PROBE) {
                return chain.exchange(request);
            }
            var breaker = factory.create(request.subgraphName());
            var call = Mono.defer(() -> chain.exchange(request)).map(response -> {
                if (response.status() >= 500 && response.status() < 600) {
                    throw new ServerFailure(response);
                }
                return response;
            });
            // Preserve the original GraphQL response after the breaker records the HTTP failure.
            return breaker.run(call, Mono::error)
                .onErrorResume(ServerFailure.class, failure -> Mono.just(failure.response));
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
