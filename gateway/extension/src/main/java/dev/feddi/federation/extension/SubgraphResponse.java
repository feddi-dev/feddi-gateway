package dev.feddi.federation.extension;

import org.springframework.http.HttpHeaders;

import java.util.Objects;

/**
 * A buffered subgraph response before GraphQL decoding, including non-2xx responses.
 * The headers are local to the exchange and are never automatically forwarded to the caller.
 *
 * @param status HTTP status code
 * @param headers response headers visible to the filters
 * @param body owned response bytes, treated as read-only and potentially retained by the parser
 */
public record SubgraphResponse(int status, HttpHeaders headers, byte[] body) {
    /** Validate the response before passing it through the chain. */
    public SubgraphResponse {
        Objects.requireNonNull(headers);
        Objects.requireNonNull(body);
    }

    /**
     * Check the HTTP status independent of GraphQL errors.
     *
     * @return whether the HTTP status is in the 2xx range
     */
    public boolean ok() {
        return status >= 200 && status < 300;
    }

    /**
     * Replace the payload and update the framing headers.
     *
     * @param replacement new response bytes
     * @return a response with the updated payload and content length
     */
    public SubgraphResponse withBody(byte[] replacement) {
        var updated = new HttpHeaders();
        updated.putAll(headers);
        updated.remove(HttpHeaders.TRANSFER_ENCODING);
        updated.setContentLength(Objects.requireNonNull(replacement).length);
        return new SubgraphResponse(status, updated, replacement);
    }

    @Override
    public String toString() {
        return "SubgraphResponse[" + status + "]";
    }
}
