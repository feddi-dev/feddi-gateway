package dev.feddi.federation.extension;

import reactor.core.publisher.Mono;

/**
 * Intercepts a single outbound HTTP exchange of the built-in subgraph client.
 * Register a Spring bean and use {@code @Order} for precedence. The first filter sees
 * the request first and the response last. Filters run after the header customizer
 * and before GraphQL decoding, including on variable batches and capability probes.
 *
 * <p>Filters are shared between requests. Keep state per subscription and never block.
 * Return the chain's publisher, transform it, or return a response or error without
 * invoking the chain. An empty result fails the exchange. The caller's timeout and
 * cancellation apply to the whole chain. A custom client factory owns its own filters.
 */
@FunctionalInterface
public interface SubgraphExchangeFilter {
    /**
     * Intercept the request and optionally its response.
     *
     * @param request the current subgraph request
     * @param chain the remaining filters and transport
     * @return one response or an error
     */
    Mono<SubgraphResponse> filter(SubgraphRequest request, SubgraphFilterChain chain);
}
