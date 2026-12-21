package dev.feddi.federation.engine.benchmark;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.feddi.federation.engine.executor.BatchingOptions;
import dev.feddi.federation.engine.executor.Executor;
import dev.feddi.federation.engine.executor.JsonTreeReader;
import dev.feddi.federation.engine.executor.OperationTexts;
import dev.feddi.federation.engine.executor.ResponseWriter;
import dev.feddi.federation.engine.executor.SubgraphClient;
import graphql.ExecutionResult;
import graphql.language.OperationDefinition;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Cached-plan execution including subgraph request encoding, response parsing, merges and output. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
public class GatewayReplay {
    @Param({"HEAVY", "PRODUCTS", "USERS"})
    public String workload;

    private BenchmarkQuery query;
    private Executor executor;

    @Setup
    public void setup() throws Exception {
        String text = switch (workload) {
            case "HEAVY" -> BenchmarkHeavyQueryTest.HEAVY_QUERY;
            case "PRODUCTS" -> "{ topProducts { upc name price weight inStock shippingEstimate reviews { id body } } }";
            case "USERS" -> "{ users { id username name } }";
            default -> throw new IllegalArgumentException(workload);
        };
        query = BenchmarkQuery.prepare(text);
        Map<String, ReplayClient> clients = new LinkedHashMap<>();
        for (String name : BenchmarkSubgraphs.NAMES) {
            clients.put(name, new ReplayClient(name));
        }
        executor = new Executor(new LinkedHashMap<>(clients));
        byte[] recorded = execute();
        clients.values().forEach(client -> client.recording = false);
        var expected = BenchmarkSubgraphs.monolith().execute(text);
        assertThat(expected.getErrors()).isEmpty();
        assertThat(recorded).isEqualTo(ResponseWriter.write(query.shape(), expected.getData(), List.of(), null).json());
        assertThat(execute()).isEqualTo(recorded);
    }

    @Benchmark
    public byte[] execute() {
        var result = executor.executeWithInternalFields(query.plan(), Map.of()).block();
        if (!result.getErrors().isEmpty()) {
            throw new IllegalStateException(result.getErrors().toString());
        }
        return ResponseWriter.write(query.shape(), result.getData(), result.getErrors(), null).json();
    }

    private record Exchange(byte[] request, byte[] response) {
    }

    private static final class ReplayClient implements SubgraphClient {
        private static final ObjectMapper JSON = new ObjectMapper();
        private static final BatchingOptions ALIAS =
            new BatchingOptions(BatchingOptions.Mode.ALIAS, BatchingOptions.DEFAULT_MAX_BATCH_SIZE);

        private final SimulatedSubgraphClient delegate;
        private final List<Exchange> exchanges = new ArrayList<>();
        private boolean recording = true;

        ReplayClient(String name) {
            delegate = new SimulatedSubgraphClient(BenchmarkSubgraphs.subgraph(name), 0, ALIAS);
        }

        @Override
        public BatchingOptions batching() {
            return ALIAS;
        }

        @Override
        public Mono<ExecutionResult> execute(OperationDefinition operation, Map<String, Object> variables) {
            byte[] request = OperationTexts.requestBody(operation, variables);
            if (recording) {
                return delegate.execute(operation, variables).flatMap(result -> Mono.fromCallable(() -> {
                    assertThat(result.getErrors()).isEmpty();
                    byte[] response = JSON.writeValueAsBytes(result.toSpecification());
                    exchanges.add(new Exchange(request, response));
                    return decode(response);
                }));
            }
            for (int i = 0; i < exchanges.size(); i++) {
                Exchange exchange = exchanges.get(i);
                if (Arrays.equals(request, exchange.request())) {
                    return Mono.fromCallable(() -> decode(exchange.response()));
                }
            }
            return Mono.error(new IllegalStateException("Unrecorded subgraph request"));
        }

        // The executor mutates the parsed objects during merges. Only the wire bytes are reusable.
        private static ExecutionResult decode(byte[] bytes) throws Exception {
            var envelope = (Map<?, ?>) JsonTreeReader.read(bytes);
            return ExecutionResult.newExecutionResult().data(envelope.get("data")).build();
        }
    }
}
