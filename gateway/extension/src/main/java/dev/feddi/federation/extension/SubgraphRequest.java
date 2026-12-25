package dev.feddi.federation.extension;

import org.springframework.http.HttpHeaders;

import java.net.URI;
import java.util.Objects;

/**
 * A GraphQL POST. Headers are private to this subscription. Set headers before
 * passing the request on. The transport controls routing and HTTP framing.
 *
 * @param subgraphName configured name
 * @param uri configured endpoint, fixed for the exchange
 * @param kind wire format and purpose
 * @param context originating gateway request, empty for probes
 * @param headers mutable application headers after forwarding and customization
 * @param body UTF-8 JSON bytes, treated as read-only
 */
public record SubgraphRequest(String subgraphName, URI uri, Kind kind, FeddiGatewayRequestContext context,
                              HttpHeaders headers, byte[] body) {
    /** Validate the request before passing it through the chain. */
    public SubgraphRequest {
        Objects.requireNonNull(subgraphName);
        Objects.requireNonNull(uri);
        Objects.requireNonNull(kind);
        Objects.requireNonNull(context);
        Objects.requireNonNull(headers);
        Objects.requireNonNull(body);
    }

    /**
     * Read payload bytes without exposing the serialized operation shared between subscriptions.
     *
     * @return a fresh copy on each access. Use {@link #withBody} to change the outgoing body.
     */
    @Override
    public byte[] body() {
        return body.clone();
    }

    /** Distinguishes ordinary GraphQL requests from variable arrays and startup probes. */
    public enum Kind {
        /** One operation, including alias batching. */
        SINGLE,
        /** One operation with multiple variable sets. */
        VARIABLE_BATCH,
        /** Variable batching capability check on definition reload. */
        PROBE
    }

    /**
     * Replace the payload while retaining the current headers.
     *
     * @param replacement new UTF-8 JSON bytes
     * @return a request sharing the route, headers and request context
     */
    public SubgraphRequest withBody(byte[] replacement) {
        return new SubgraphRequest(subgraphName, uri, kind, context, headers, replacement);
    }

    @Override
    public String toString() {
        return "SubgraphRequest[" + subgraphName + ", " + kind + "]";
    }
}
