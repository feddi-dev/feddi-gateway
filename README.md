<picture>
  <source media="(prefers-color-scheme: dark)" srcset="feddi-logo-light.svg">
  <source media="(prefers-color-scheme: light)" srcset="feddi-logo-dark.svg">
  <img alt="feddi" src="feddi-logo-dark.svg" width="220">
</picture>

# feddi Gateway

feddi Gateway is a JVM-native GraphQL federation gateway built on [GraphQL Java](https://github.com/graphql-java/graphql-java) — the foundation of Spring GraphQL, Netflix DGS, and thousands of enterprise deployments.

It implements the [GraphQL Composite Schemas Spec](https://github.com/graphql/composite-schemas-spec), composes source schemas, plans cross-subgraph operations, and executes GraphQL requests against a unified schema — entirely inside the JVM.

Federation gateways sit on the critical path for every GraphQL request. For Java-centric enterprises, running that infrastructure outside the JVM means rebuilding security, policy enforcement, and compliance controls in a foreign runtime. feddi Gateway eliminates that split.

This repository is an open source project and can be used independently of the [feddi Platform](https://feddi.dev?utm_source=github_feddi_gateway&utm_medium=readme&utm_campaign=site_referral&utm_content=feddi_platform). You can run it as a standalone feddi Gateway with your own feddi Gateway definition source, your own subgraph client integration, or the built-in ZIP upload flow.

It works best overall when used together with the feddi Platform. For full documentation on running the feddi Gateway with the feddi Platform — including pre-built binaries — see [feddi.dev/get-started](https://feddi.dev/get-started?utm_source=github_feddi_gateway&utm_medium=readme&utm_campaign=site_referral&utm_content=feddi_get_started).

## Tests

<!-- test-results-start -->
### Test Results
| Suite | Tests | Passed | Failed | Errors | Skipped |
|:------|------:|-------:|-------:|-------:|--------:|
| Gateway engine | 1870 | 1869 | - | - | 1 |
| Gateway app unit | 124 | 124 | - | - | - |
| Gateway app integration | 362 | 362 | - | - | - |
| E2E tests | 36 | 36 | - | - | - |

### Test Categories
| Category | Count |
|:---------|------:|
| Composition success | 43 |
| Composition errors | 85 |
| Planning | 157 |
| Execution | 217 |
| Engine other | 1368 |

### Code Coverage
| Metric | Coverage | Covered / Total |
|:-------|---------:|----------------:|
| Line | 90.5% | 10230/11299 |
| Branch | 82.4% | 5359/6506 |
| Method | 90.6% | 1898/2096 |
<!-- test-results-end -->

## Requirements

- Java 25 or later with a compatible `jdk.incubator.vector` module
- Docker, for `e2e-tests`

## Quick Start

From the repository root, create a minimal two-subgraph definition:

```bash
mkdir -p subgraphs/products subgraphs/reviews
```

`subgraphs/products/schema.graphqls`:

```graphql
type Query {
  product(id: ID!): Product
}

type Product {
  id: ID!
  name: String!
}
```

`subgraphs/products/config.yaml`:

```yaml
url: http://localhost:4001/graphql
```

`subgraphs/reviews/schema.graphqls`:

```graphql
type Query {
  review(id: ID!): Review
}

type Review {
  id: ID!
  body: String!
}
```

`subgraphs/reviews/config.yaml`:

```yaml
url: http://localhost:4002/graphql
```

Package them into a ZIP:

```bash
cd subgraphs && zip -r ../subgraphs.zip . && cd ..
```

Build the distribution ZIP:

```bash
cd gateway
./gradlew :app:feddiGatewayDistZip
```

Extract the distribution from the repository root:

```bash
unzip gateway/app/build/distributions/feddi-gateway.zip
```

Create `feddi-gateway/feddi-gateway.yml`:

```yaml
port: 8080
```

Start the gateway:

```bash
cd feddi-gateway
bin/feddi-gateway
```

In a separate terminal, upload your subgraph definitions from the repository root:

```bash
curl -X POST http://localhost:9091/admin/upload \
  -H 'Content-Type: application/zip' \
  --data-binary @subgraphs.zip
```

Your federated graph is now available at `POST http://localhost:8080/graphql`. Make sure the subgraph servers are running at the configured URLs before sending queries.

## Configuration

The feddi Gateway has three configuration surfaces:

- `feddi-gateway.yml` in the working directory controls the feddi Gateway process itself.
- `POST /admin/upload` accepts a ZIP file that defines the active feddi Gateway definition and subgraph settings.
- The launcher script accepts a small set of environment variables for Java selection and JVM tuning.

If `feddi-gateway.yml` is missing or cannot be parsed, the feddi Gateway starts with defaults. The loader only reads `feddi-gateway.yml` from the working directory.

### `feddi-gateway.yml`

Example:

```yaml
port: 8080
max-request-size-bytes: 2097152

logging:
  dir: ./logs
```

Supported top-level keys:

| Key | Type | Default | Meaning                                                                                                                        |
| --- | --- | --- |--------------------------------------------------------------------------------------------------------------------------------|
| `port` | integer | `8080` | HTTP port for the feddi Gateway server                                                                                         |
| `enable-introspection` | boolean | `true` | Whether GraphQL introspection is enabled. Set to `false` in production to prevent schema discovery                             |
| `enable-graphiql` | boolean | `false` | Serves a GraphiQL UI at `/graphiql`. For local development and demos, not production. Requires `enable-introspection: true`. Set to `false` in production |
| `admin-port` | integer | `9091` | Port for the admin endpoint (`/admin/upload`)                                                                                  |
| `admin-address` | string | `127.0.0.1` | Bind address for the admin server. Set to `0.0.0.0` if admin access is needed from outside the host (e.g. Docker)              |
| `management-port` | integer | `9090` | Port for the actuator endpoints; `GET /actuator/health` is the primary health check URL                                        |
| `management-address` | string | `127.0.0.1` | Bind address for the management server. Set to `0.0.0.0` if health checks come from outside the host (e.g. Docker, Kubernetes) |
| `max-request-size-bytes` | long | `2097152` | Maximum GraphQL request body size in bytes; set to `0` to disable the limit                                                    |
| `logging.dir` | string | `.` | Directory where rolling log files are written                                                                                  |
| `extensions` | map | `{}` | Namespace-based configuration passed to installed extensions; omit entirely for a standalone deployment                        |

Logging behavior is fixed by the application:

- Current log file: `feddi-gateway.log`
- Rotation: daily, with additional rollover at `100MB`
- Retention: `30` days
- Total retained size cap: `1GB`

### Extension Namespaces

The `extensions` map is intentionally open-ended. Each installed extension JAR contributes its own namespace and supported keys. The distribution launcher adds all JARs in `libs/` to the runtime classpath, so extension configuration only becomes active when the corresponding extension JAR is present.

The feddi Gateway itself recognizes the namespace and forwards its configuration, but it does not validate or consume arbitrary extension keys directly. Refer to your extension's documentation for the keys it accepts.

### feddi Gateway Definition Uploads

The default runtime source accepts feddi Gateway definitions through `POST /admin/upload` as the raw request body, a ZIP archive (not multipart form data: `curl -F` is rejected with `No valid subgraphs found in zip`, use `--data-binary`). The response is sent once the upload is active: `200` when the new definition is active, `400` with an `error` message when it was rejected (invalid ZIP, composition error, or a subgraph configured with `batching: variables` that does not support it); the active definition is then kept. `409` means another upload is still being activated.

If an extension-provided `FeddiGatewayDefinitionSource` is installed and active, ZIP uploads are disabled.

Accepted ZIP layouts:

```text
config.yaml
subgraphs/
  products/
    schema.graphqls
    config.yaml
  reviews/
    schema.graphqls
    config.yml
```

or:

```text
products/
  schema.graphqls
  config.yaml
reviews/
  schema.graphqls
  config.yaml
```

feddi Gateway-level ZIP config keys in the optional root `config.yaml` or `config.yml`:

| Key | Type | Default | Meaning |
| --- | --- | --- | --- |
| `timeoutMs` | long | `30000` | Per-subgraph request timeout in milliseconds |
| `maxResponseBytes` | long | `8388608` (8 MB) | Largest subgraph response body read, in bytes; a larger response fails that subgraph call |
| `connectTimeoutMs` | long | `5000` | How long to wait for a connection to a subgraph, in milliseconds |
| `maxIdleTimeMs` | long | `4000` | How long a connection to a subgraph may stay unused before the gateway closes it, in milliseconds. Keep it below the subgraphs' (or their load balancers') idle timeout, e.g. Node.js closes idle connections after 5 seconds, an AWS ALB after 60 |
| `maxConnections` | int | 256 | Most connections to one subgraph address per event loop (each event loop has pools of its own) |

The gateway runs two Netty event loops per core (at least 4); set the system property `reactor.netty.ioWorkerCount` to
change it. A request and its subgraph calls run on one event loop.

Per-subgraph keys in each required `config.yaml` or `config.yml`:

| Key | Type | Default | Required | Meaning |
| --- | --- | --- | --- | --- |
| `url` | string | none | yes | GraphQL HTTP endpoint used by the default subgraph client |
| `transport` | string | automatic | no | Built-in outbound client. Defaults to `direct` for supported plain HTTP endpoints and `reactor` for HTTPS. Set `reactor` to use Reactor Netty explicitly |
| `maxConnections` | int | 256 | no | Concurrent connections per event loop. A configured root value takes precedence |
| `maxPendingRequests` | int | 256 | no | Direct only. Maximum queued calls per subgraph and event loop |
| `pendingTimeoutMs` | int | 1000 | no | Direct only. Maximum queue wait in milliseconds, within the existing subgraph timeout |
| `batching` | string | `none` | no | How entity lookups are batched: `none`, `alias` or `variables` |
| `batch-max-size` | int | `64` | no | Most entities per batch |
| `maxResponseBytes` | long | the root `config.yaml`'s | no | Overrides the gateway's `maxResponseBytes` for this subgraph |
| `reuseResults` | boolean | `true` | no | Whether a lookup to this subgraph may take an entity from an object a root field of the same request fetched from it with every field the lookup selects (e.g. `product(upc)` from `topProducts`), instead of sending the lookup. Set `false` if the subgraph can resolve a field of the same entity to different values depending on the field that led to it |
| `sslBundle` | string | none | no | Name of a Spring Boot SSL bundle (`spring.ssl.bundle.*`) for this subgraph's TLS connections (`https` URL) |

Each subgraph entry must contain:

- `schema.graphqls`
- `config.yaml` or `config.yml`

Extension-provided `SubgraphClientFactory` implementations can read additional keys from the same per-subgraph config map; it also holds each subgraph's effective `maxResponseBytes`.

### Direct HTTP and rollback

The built-in client selects direct HTTP/1.1 for plain HTTP subgraphs by default.
The built-in client keeps the same header customizer, batching, decoding and Spring WebFlux filters.
Leave HTTPS and SSL bundles on `reactor`. A custom `SubgraphClientFactory` still owns its transport.
Direct mode requires positive integer limits. Automatic selection keeps Reactor Netty when
`maxResponseBytes`, `connectTimeoutMs` or `maxIdleTimeMs` exceeds 2,147,483,647.
Explicit `transport: direct` rejects incompatible settings during reload.

Each direct client has one FIFO queue per event loop. Size `maxConnections` for the service's
capacity across all loops and replicas. The default pending count and wait are starting bounds.
A full queue fails the call immediately. Expired and cancelled calls leave the queue. The overall
timeout covers waiting, connecting and reading the response. The client never retries a POST.

To roll back one subgraph, set `transport: reactor` in its configuration, remove
`maxPendingRequests` and `pendingTimeoutMs` if present, and reload the gateway definition.
New operations use Reactor Netty immediately after a successful reload. In-flight operations
keep their original pools until they complete or are cancelled. A downstream error never
triggers an automatic switch. Remove `transport: reactor` and reload to restore automatic selection.

Monitor Micrometer meters under `feddi.gateway.subgraph.direct.` by `subgraph`. Gauges report
`active`, `pending` and `connections`. Timers measure `wait` for queued calls and `service` from
admission through termination, including connection setup. Counters record `admitted`, `rejected`,
`expired`, `cancelled`, transport `failures`, `timeouts` and `responses` with status 429 or 503.
These can overlap. For example, the operation timeout cancels the underlying HTTP exchange.
Watch downstream latency and errors as well as queue wait before raising any ceiling.

### Subgraph HTTP Calls

The built-in client selects the outbound transport per subgraph. Neither transport uses Spring's `WebClient`, so `WebClientCustomizer` beans do not apply.

- **Headers**: `DefaultSubgraphClient` forwards `Authorization`, `User-Agent` and the W3C Trace Context headers (`traceparent`, `tracestate`, so that subgraph spans join the client's trace; not `baggage`). If a `SubgraphRequestHeaderCustomizer` bean is registered, it is called after that, so it can add new headers or override forwarded ones.
- **Connections**: `connectTimeoutMs`, `maxIdleTimeMs` and `maxConnections` (see above).
- **TLS** (mTLS, a private certificate authority, protocols, ciphers): define a Spring Boot SSL bundle, e.g. `spring.ssl.bundle.pem.subgraphs.truststore.certificate=classpath:ca.pem`, and name it in the subgraph's `sslBundle`. An unknown or unusable bundle rejects the definition.
- **Response size**: `maxResponseBytes` (see above). The error names the subgraph, the limit and the setting.
- **Anything else** (a proxy, retries, another HTTP client): register your own `SubgraphClientFactory` bean; it replaces the built-in one.

#### Outgoing request and response filters

Register a `SubgraphExchangeFilter` bean to intercept GraphQL POSTs on either built-in transport.
Spring runs filters in `@Order` order after the header customizer. Responses pass through them in
reverse order before GraphQL decoding, including for HTTP errors. For example, this filter
copies a correlation ID and counts rate-limited calls.

```java
@Bean
@Order(10)
SubgraphExchangeFilter correlationFilter(MeterRegistry registry) {
    return (request, chain) -> {
        request.context().requestHeader("X-Correlation-ID")
            .ifPresent(id -> request.headers().set("X-Correlation-ID", id));
        return chain.exchange(request).doOnNext(response -> {
            if (response.status() == 429) {
                registry.counter("subgraph.rate.limited", "subgraph", request.subgraphName()).increment();
            }
        });
    };
}
```

- Filters are shared. Keep request state local, compose async work with Reactor and let the gateway subscribe.
  Forward at most once per exchange. A second subscription to the same chain fails to prevent mutation replay.
  A filter can also return a synthetic `SubgraphResponse` or an error. An empty result fails the exchange.
- Use `request.kind()` to distinguish ordinary calls, variable batches and capability probes. Probes have an
  empty gateway context. The configured target, context and kind stay fixed. The transport sets Host and framing.
- `request.body()` returns a fresh copy on each read. Header-only filters can forward the request without
  copying its payload. Treat response bytes as read-only. Use `withBody(...)` to replace either payload.
  The gateway enforces
  `maxResponseBytes` on the wire response and again before decoding. Response headers stay local to the filters.
- The built-in client skips the chain and header and payload copies when no filters are registered.
  A custom `SubgraphClientFactory` controls its own filtering.

#### Subgraph tracing

Enable `feddi.gateway.subgraph.observation.enabled=true` as a Spring property, for example with
`-Dfeddi.gateway.subgraph.observation.enabled=true`. This registers an ordered Micrometer sender
observation for each exchange on either transport. The default is off. The observation uses
the incoming Reactor observation as parent and records the subgraph, request kind and HTTP
status. It ends on completion, failure or cancellation.

To export spans, supply a Micrometer tracing bridge and sender handler. For a Boot-managed
OpenTelemetry build run `./gradlew :app:feddiGatewayDistZip -PsubgraphTracing=true` in
`gateway/` and configure the OTLP collector and sampling in Spring Boot. Without a tracing
handler, observations provide metrics and the gateway retains its existing trace header forwarding.

#### Subgraph circuit breakers

Build with `-PsubgraphCircuitBreaker=true` to include the optional Spring Cloud CircuitBreaker
and Resilience4j module. Enable it with Spring properties, for example in `application.yml`.

```yaml
feddi.gateway.subgraph.circuit-breaker.enabled: true
resilience4j.circuitbreaker.instances.products:
  sliding-window-size: 100
  minimum-number-of-calls: 20
  failure-rate-threshold: 50
```

Each subgraph name identifies one circuit shared by ordinary calls and variable batches.
The gateway caches up to 256 breaker wrappers by subgraph name and clears them on a
Spring Cloud refresh. Spring Cloud manages the underlying circuit state.
Transport errors and HTTP 5xx count as failures. HTTP responses still reach the gateway decoder.
HTTP 4xx and GraphQL errors in a successful HTTP response do not trip the breaker.
Capability probes bypass the circuit. An open circuit rejects calls without sending a POST.
The gateway disables Spring Cloud's extra bulkhead and time limiter by default. The gateway's
connection limits, queue and deadlines still apply. To explicitly add a second limit, set
`spring.cloud.circuitbreaker.bulkhead.resilience4j.enabled=true` or
`spring.cloud.circuitbreaker.resilience4j.disable-time-limiter=false` and configure its budget.

#### OAuth2 client credentials

The optional `gateway/oauth2` reference implementation uses Spring Security's reactive
authorized-client manager. Build with `-PsubgraphOAuth2=true`. Supply Spring properties in
`application.yml` or your deployment's external configuration. For example, for a subgraph named
`products` use the following settings.

```yaml
feddi.gateway.subgraph.oauth2:
  enabled: true
  clients:
    products:
      endpoint: https://products.example.org/graphql
      token-uri: https://identity.example.org/oauth2/token
      client-id: ${PRODUCTS_CLIENT_ID}
      client-secret: ${PRODUCTS_CLIENT_SECRET}
      scopes: [products.read]
```

The registration is bound to the configured HTTPS URI, including its path and query. A changed
destination or failed authorization stops that call. On a match, a service token replaces any
forwarded user token, including for batches and capability probes. Spring Security stores authorized
clients in memory per registration and obtains new tokens as needed. Concurrent calls for the same
registration share the pending authorization. A failed authorization can be retried by the next
request. Unmapped subgraphs keep the gateway's normal header forwarding. This example does
not configure incoming login or user token relay.

You can combine all three build flags. With all integrations enabled the default request order is
observation (−300), OAuth2 (−200), circuit breaker (−100), then unordered filters. Token acquisition
failures stay outside the subgraph circuit. The default distribution includes neither the OAuth2
module nor the circuit breaker module.

#### Verifying the integrations

Run these checks in `gateway/` with Java 25 and Docker available.

```bash
./gradlew :oauth2:check :circuitbreaker:check
./gradlew :app:subgraphIntegrationTest -PsubgraphOAuth2=true -PsubgraphCircuitBreaker=true -PsubgraphTracing=true
```

The module tests exercise HTTPS token renewal and circuit recovery. The combined test sends
GraphQL requests through the gateway and checks the outgoing trace header against the client
span received by an OpenTelemetry Collector. Its HTTP subgraph has no OAuth2 mapping.

### Launcher Environment Variables

The distribution launcher script supports these environment variables:

| Variable                  | Meaning                                                                            |
|---------------------------|------------------------------------------------------------------------------------|
| `FEDDI_GATEWAY_JAVA_HOME` | Java installation to use for the feddi Gateway; takes precedence over `JAVA_HOME` |
| `JAVA_HOME`               | Fallback Java installation if `FEDDI_GATEWAY_JAVA_HOME` is not set                 |
| `JAVA_OPTS`               | Extra JVM options appended to the launch command                                   |
| `FEDDI_GATEWAY_JVM_OPTS`  | JVM options that replace the launcher's defaults (e.g. another garbage collector)  |

The JSON parser uses the JDK Vector API. The distribution launchers, Docker image and Gradle
tasks enable `jdk.incubator.vector` automatically, even with custom JVM tuning. The JVM prints
an incubator warning at startup. If you launch the JAR directly, use
`java --add-modules=jdk.incubator.vector -jar app.jar`. Include the module in custom runtime
images and check compatibility when upgrading Java. The gateway exits at startup if the module is missing.

By default, the launcher configures a 2 GiB heap and lets the JVM touch pages on demand.
Resident memory can grow with load. To pre-touch the heap at startup and avoid first-touch page faults during requests,
append `-XX:+AlwaysPreTouch` to `JAVA_OPTS`.

## Repository Layout

- `gateway/engine` - Composition, validation, query planning, and execution
- `gateway/app` - Spring Boot application that serves the feddi Gateway over HTTP
- `gateway/extension` - Public extension API for integrating gateway behavior
- `e2e-tests` - Docker-based end-to-end tests
- `scripts` - Helper scripts for common local workflows

## Running Tests

Run everything in this repository:

```bash
./scripts/run-all-tests.sh
```

Run only the Docker-based end-to-end tests:

```bash
./scripts/run-e2e-tests.sh
```

Run targeted Gradle tasks:

```bash
cd gateway
./gradlew :engine:test
./gradlew :app:test
./gradlew :app:integrationTest
```

If you run `e2e-tests` directly (without `./scripts/run-e2e-tests.sh`) after changing `gateway/extension`, publish the API to your local Maven repository first so the e2e-tests subproject can resolve it:

```bash
cd gateway
./gradlew :extension:publishToMavenLocal
cd ../e2e-tests
./gradlew test
```

## Contributing

Pull requests are welcome. Keep changes focused — small, reviewable PRs are preferred over broad mixed refactors. If you change behavior, add or update tests in the same change. If you change public behavior, update the documentation in the same change.

### Expectations

- Add tests for new behavior and bug fixes.
- Keep names, comments, and documentation clear and generic.
- Avoid introducing product or vendor references in code comments unless they are required for correctness.
- Prefer incremental refactors over wide, mechanical rewrites.

### Pull Requests

- Describe the problem being solved and the approach you took.
- Include the tests you ran.
- Call out any follow-up work or known limitations.
- Make sure CI is passing before requesting review.

### Reporting Bugs

Open an issue with enough detail to reproduce the problem.

## Code of Conduct

See [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).

## License

This project is licensed under the Apache License 2.0. See [LICENSE](LICENSE).

---

Built by Andi Marek, creator of GraphQL Java, and the feddi team.
