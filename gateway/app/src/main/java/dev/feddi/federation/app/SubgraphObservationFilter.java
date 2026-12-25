package dev.feddi.federation.app;

import dev.feddi.federation.extension.SubgraphExchangeFilter;
import dev.feddi.federation.extension.SubgraphFilterChain;
import dev.feddi.federation.extension.SubgraphRequest;
import dev.feddi.federation.extension.SubgraphResponse;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.observation.transport.Kind;
import io.micrometer.observation.transport.SenderContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/** The configured Micrometer sender handler creates the client span and injects its trace headers. */
@Component
@Order(-300)
@ConditionalOnProperty(name = "feddi.gateway.subgraph.observation.enabled", havingValue = "true")
final class SubgraphObservationFilter implements SubgraphExchangeFilter {
    private final ObservationRegistry registry;

    SubgraphObservationFilter(ObservationRegistry registry) {
        this.registry = registry;
    }

    @Override
    public Mono<SubgraphResponse> filter(SubgraphRequest request, SubgraphFilterChain chain) {
        return Mono.deferContextual(context -> {
            var sender = new SenderContext<HttpHeaders>(HttpHeaders::set, Kind.CLIENT);
            sender.setCarrier(request.headers());
            sender.setRemoteServiceName(request.subgraphName());
            var observation = Observation.createNotStarted("feddi.subgraph.http", () -> sender, registry)
                .contextualName("POST " + request.subgraphName())
                .lowCardinalityKeyValue("subgraph", request.subgraphName())
                .lowCardinalityKeyValue("kind", request.kind().name());
            if (context.hasKey(ObservationThreadLocalAccessor.KEY)) {
                observation.parentObservation(context.get(ObservationThreadLocalAccessor.KEY));
            }
            observation.start();
            return Mono.defer(() -> chain.exchange(request))
                .doOnNext(response -> observation.lowCardinalityKeyValue("status", Integer.toString(response.status())))
                .doOnError(observation::error)
                .doFinally(signal -> {
                    if (signal == SignalType.CANCEL) {
                        observation.lowCardinalityKeyValue("cancelled", "true");
                    }
                    observation.stop();
                })
                .contextWrite(ctx -> ctx.put(ObservationThreadLocalAccessor.KEY, observation));
        });
    }
}
