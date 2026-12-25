package dev.feddi.federation.extension;

import reactor.core.publisher.Mono;

/** Continues a subgraph exchange with the remaining filters and the configured transport. */
@FunctionalInterface
public interface SubgraphFilterChain {
    /**
     * Proceed with this request, optionally with a replacement body. Subscribe at most once.
     * Replaying a GraphQL POST can repeat a mutation.
     *
     * @param request the current request with only headers or body changed
     * @return the downstream response or an error
     */
    Mono<SubgraphResponse> exchange(SubgraphRequest request);
}
