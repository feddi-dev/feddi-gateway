package dev.feddi.federation.app;

import dev.feddi.federation.extension.DocumentProvider;
import dev.feddi.federation.extension.FeddiGatewayDefinition;
import dev.feddi.federation.extension.FeddiGatewaySettings;
import dev.feddi.federation.extension.SubgraphClient;
import dev.feddi.federation.extension.SubgraphClientFactory;
import dev.feddi.federation.extension.SubgraphDefinition;
import dev.feddi.federation.engine.executor.BatchingOptions;
import dev.feddi.federation.extension.SubgraphSettings;
import dev.feddi.federation.engine.compose.Composer.SubgraphInput;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rebuilds the feddi Gateway from a logical gateway definition.
 */
@Service
public class FeddiGatewayReloadService {

    /** The subgraph config key for the largest response body read, in bytes. */
    static final String MAX_RESPONSE_BYTES = "maxResponseBytes";
    /** The gateway config keys of the connections to subgraphs, also in each subgraph's config for the factory. */
    static final String CONNECT_TIMEOUT_MS = "connectTimeoutMs";
    static final String MAX_IDLE_TIME_MS = "maxIdleTimeMs";
    static final String MAX_CONNECTIONS = "maxConnections";
    static final String REUSE_RESULTS = "reuseResults";

    private final FeddiGatewayHolder gatewayHolder;
    private static final Logger log = LoggerFactory.getLogger(FeddiGatewayReloadService.class);
    private static final Duration VARIABLE_BATCHING_CHECK_TIMEOUT = Duration.ofSeconds(10);

    private final SubgraphClientFactory clientFactory;
    private final FeddiGatewayMetrics gatewayMetrics;
    private final DocumentProvider documentProvider;
    private final boolean introspectionEnabled;

    public FeddiGatewayReloadService(FeddiGatewayHolder gatewayHolder, SubgraphClientFactory clientFactory,
                                     FeddiGatewayMetrics gatewayMetrics,
                                     @Nullable DocumentProvider documentProvider,
                                     FeddiGatewayConfigFile gatewayConfigFile) {
        this.gatewayHolder = gatewayHolder;
        this.clientFactory = clientFactory;
        this.gatewayMetrics = gatewayMetrics;
        this.documentProvider = documentProvider;
        this.introspectionEnabled = gatewayConfigFile.isIntrospectionEnabled();
    }

    /**
     * Rebuilds the gateway and swaps it in once subgraphs configured with {@code batching: variables}
     * are checked. Never blocks, so it can run on an event-loop thread.
     *
     * @param gatewayDefinition logical feddi Gateway definition
     * @return completes when the new gateway is active; fails with a
     *         {@link FeddiGatewayDefinitionException} if the definition is invalid, in which case the
     *         active gateway is kept
     */
    public Mono<Void> reload(FeddiGatewayDefinition gatewayDefinition) {
        return Mono.using(FeddiGatewayHolder.Pools::new, pools -> Mono.fromCallable(() -> build(gatewayDefinition, pools))
            .flatMap(built -> lackingVariableBatching(built.variableBatchingClients())
                .map(lacking -> withAliasFallback(built, lacking)))
            .flatMap(gateway -> Mono.fromRunnable(() -> gatewayHolder.publish(gateway, pools))),
            FeddiGatewayHolder.Pools::release);
    }

    private record BuiltGateway(FeddiFederationGateway gateway, Map<String, BatchingOptions> batching,
                                Map<String, DefaultSubgraphClient> variableBatchingClients) {
    }

    /**
     * The gateway with alias batching for subgraphs configured with {@code batching: variables} whose check says
     * they lack it. Alias batching works with every GraphQL server, so a wrong configuration (or a check that
     * misreads an answer) costs a little performance instead of stopping the gateway.
     */
    private static FeddiFederationGateway withAliasFallback(BuiltGateway built, List<String> lacking) {
        if (lacking.isEmpty()) {
            return built.gateway();
        }
        log.error("Subgraph(s) {} are configured with 'batching: variables' but do not seem to support variable "
            + "batching; using 'batching: alias' for them instead. Set 'batching: alias' or 'none' to silence "
            + "this.", lacking);
        Map<String, BatchingOptions> batching = new HashMap<>(built.batching());
        for (String name : lacking) {
            batching.put(name, new BatchingOptions(BatchingOptions.Mode.ALIAS, batching.get(name).maxBatchSize()));
        }
        return built.gateway().withSubgraphBatching(batching);
    }

    private BuiltGateway build(FeddiGatewayDefinition gatewayDefinition, FeddiGatewayHolder.Pools pools) {
        if (gatewayDefinition == null) {
            throw new FeddiGatewayDefinitionException("Gateway definition must not be null");
        }
        if (gatewayDefinition.subgraphs().isEmpty()) {
            throw new FeddiGatewayDefinitionException("No subgraphs defined");
        }

        List<SubgraphInput> inputs = new ArrayList<>();
        Map<String, SubgraphClient> clients = new HashMap<>();
        Map<String, BatchingOptions> batching = new HashMap<>();
        Map<String, DefaultSubgraphClient> variableBatchingClients = new HashMap<>();
        Set<String> withoutResultReuse = new HashSet<>();
        Duration timeout = gatewayDefinition.gatewaySettings().timeout();
        FeddiGatewaySettings gatewaySettings = gatewayDefinition.gatewaySettings();
        long responseLimit = positive("maxResponseBytes", gatewaySettings.responseLimit());
        // The connection settings of the definition, which client factories find in every subgraph's config
        Map<String, Object> connectionSettings = new LinkedHashMap<>();
        connectionSettings.put(CONNECT_TIMEOUT_MS,
            positive(CONNECT_TIMEOUT_MS, gatewaySettings.connectTimeout().toMillis()));
        connectionSettings.put(MAX_IDLE_TIME_MS, positive(MAX_IDLE_TIME_MS, gatewaySettings.maxIdleTime().toMillis()));
        if (gatewaySettings.maxConnections() != null) {
            connectionSettings.put(MAX_CONNECTIONS, positive(MAX_CONNECTIONS, gatewaySettings.maxConnections()));
        }

        for (Map.Entry<String, SubgraphDefinition> entry : gatewayDefinition.subgraphs().entrySet()) {
            String name = entry.getKey();
            SubgraphDefinition subgraphDefinition = entry.getValue();
            validateSubgraph(name, subgraphDefinition);

            SubgraphSettings settings = subgraphDefinition.settings();
            String url = settings.config().get("url") != null ? settings.config().get("url").toString() : "";
            inputs.add(new SubgraphInput(name, url, subgraphDefinition.sdl()));

            try {
                batching.put(name, BatchingOptions.fromSettings(settings.config(), BatchingOptions.NONE));
            } catch (IllegalArgumentException e) {
                throw new FeddiGatewayDefinitionException(
                    "Invalid batching config for subgraph " + name + ": " + e.getMessage(), e);
            }
            if (!reusesResults(name, settings.config().get(REUSE_RESULTS))) {
                withoutResultReuse.add(name);
            }

            SubgraphClient baseClient;
            try {
                baseClient = clientFactory.create(name,
                    withClientSettings(name, settings, responseLimit, connectionSettings));
            } catch (IllegalArgumentException e) {
                // E.g. an invalid URL or sslBundle
                throw new FeddiGatewayDefinitionException(e.getMessage(), e);
            }
            if (clientFactory.getClass() == DefaultSubgraphClientFactory.class
                && baseClient instanceof DefaultSubgraphClient builtIn && builtIn.directMetrics() != null) {
                pools.register(builtIn::closePools);
                log.info("Using direct HTTP for subgraph '{}'", name);
            }
            if (batching.get(name).mode() == BatchingOptions.Mode.VARIABLES) {
                if (baseClient instanceof DefaultSubgraphClient defaultClient) {
                    variableBatchingClients.put(name, defaultClient);
                } else {
                    log.warn("Subgraph '{}' is configured with 'batching: variables' but uses a custom "
                        + "SubgraphClient ({}). Variable batching only takes effect if its executeBatch sends "
                        + "a variables array; with SubgraphClient.executeEach every entity is sent separately and "
                        + "one slow request times out the whole batch. Use 'batching: alias' or 'none' for such "
                        + "clients.", name, baseClient.getClass().getName());
                }
            }
            clients.put(name, new TimeoutAwareSubgraphClient(baseClient, name, timeout));
        }

        FeddiFederationGateway gateway;
        if (gatewayDefinition.supergraphSdl() != null) {
            // Pre-composed supergraph from control plane — skip composition
            gateway = FeddiFederationGateway.createWithPreComposedSupergraph(
                    gatewayDefinition.supergraphSdl(), inputs, clients,
                    gatewayMetrics, gatewayMetrics, documentProvider, introspectionEnabled);
        } else {
            // No pre-composed supergraph — compose from subgraph schemas
            gateway = FeddiFederationGateway.create(inputs, clients, gatewayMetrics,
                    gatewayMetrics, documentProvider, introspectionEnabled);
        }
        return new BuiltGateway(gateway.withSubgraphBatching(batching).withoutResultReuse(withoutResultReuse), batching,
            variableBatchingClients);
    }

    /** A subgraph's {@code reuseResults} setting: true (the default) or false. */
    private static boolean reusesResults(String subgraph, Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        String text = value.toString().trim();
        if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")) {
            return Boolean.parseBoolean(text);
        }
        throw new FeddiGatewayDefinitionException("Invalid " + REUSE_RESULTS + " for subgraph " + subgraph + ": '"
            + value + "' (expected true or false)");
    }

    /**
     * The subgraphs configured with {@code batching: variables} whose check says they lack it (they reject a
     * variable batch or do not answer with one result per variable set). An unreachable subgraph or an
     * inconclusive answer (authentication failure, rate limiting, server error) keeps the configured mode with a
     * warning: the subgraph probably supports it, the check just could not tell.
     */
    private Mono<List<String>> lackingVariableBatching(Map<String, DefaultSubgraphClient> clients) {
        return Flux.fromIterable(clients.entrySet())
            .flatMap(entry -> entry.getValue().supportsVariableBatching()
                .timeout(VARIABLE_BATCHING_CHECK_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("Could not verify variable batching support of subgraph '{}': {}",
                        entry.getKey(), e.getMessage());
                    return Mono.empty();
                })
                .filter(supported -> !supported)
                .map(unsupported -> entry.getKey()))
            .sort()
            .collectList();
    }

    private static long positive(String setting, long value) {
        if (value <= 0) {
            throw new FeddiGatewayDefinitionException(
                "Invalid " + setting + ": " + value + " (expected a positive number)");
        }
        return value;
    }

    /**
     * The subgraph's settings with its effective {@code maxResponseBytes} (its own if it has one, the gateway's
     * otherwise) and the gateway's connection settings, so that client factories find them in the subgraph's config.
     */
    private static SubgraphSettings withClientSettings(String name, SubgraphSettings settings, long gatewayLimit,
                                                       Map<String, Object> connectionSettings) {
        Object value = settings.config().get(MAX_RESPONSE_BYTES);
        long limit = gatewayLimit;
        if (value != null) {
            if (!(value instanceof Number number) || number.longValue() <= 0
                || number.doubleValue() != number.longValue()) {
                throw new FeddiGatewayDefinitionException("Invalid maxResponseBytes for subgraph " + name + ": "
                    + value + " (expected a positive number of bytes)");
            }
            limit = number.longValue();
        }
        Map<String, Object> config = new LinkedHashMap<>(settings.config());
        config.put(MAX_RESPONSE_BYTES, limit);
        config.putAll(connectionSettings);
        return new SubgraphSettings(config);
    }

    private void validateSubgraph(String name, SubgraphDefinition subgraphDefinition) {
        if (subgraphDefinition == null) {
            throw new FeddiGatewayDefinitionException("Missing definition for subgraph: " + name);
        }
        if (subgraphDefinition.sdl().isBlank()) {
            throw new FeddiGatewayDefinitionException("Missing SDL for subgraph: " + name);
        }
        if (subgraphDefinition.settings() == null) {
            throw new FeddiGatewayDefinitionException("Missing settings for subgraph: " + name);
        }
        Object url = subgraphDefinition.settings().config().get("url");
        if (url == null || url.toString().isBlank()) {
            throw new FeddiGatewayDefinitionException("Missing URL in config for subgraph: " + name);
        }
    }
}
