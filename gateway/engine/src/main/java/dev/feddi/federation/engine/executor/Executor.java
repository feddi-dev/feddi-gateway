package dev.feddi.federation.engine.executor;

import dev.feddi.federation.engine.IntrospectionFields;
import dev.feddi.federation.engine.planner.ExecutionPlan;
import dev.feddi.federation.engine.planner.ExecutionStep;
import dev.feddi.federation.engine.parser.FieldSelectionMap.Alternative;
import dev.feddi.federation.engine.parser.FieldSelectionMap.ListSelection;
import dev.feddi.federation.engine.parser.FieldSelectionMap.ObjectField;
import dev.feddi.federation.engine.parser.FieldSelectionMap.ObjectSelection;
import dev.feddi.federation.engine.parser.FieldSelectionMap.Path;
import dev.feddi.federation.engine.parser.FieldSelectionMap.PathSegment;
import dev.feddi.federation.engine.parser.FieldSelectionMap.SelectedValue;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import graphql.GraphQL;
import graphql.GraphQLError;
import graphql.language.AstPrinter;
import graphql.language.Document;
import graphql.language.Field;
import graphql.language.NonNullType;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import graphql.language.SelectionSet;
import graphql.language.VariableDefinition;
import graphql.schema.GraphQLSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.core.publisher.Sinks;
import reactor.util.context.Context;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executes a query plan against subgraph clients and merges results.
 *
 * The executor uses true dependency-based parallel execution:
 * 1. Builds a reactive graph where each step waits only for its direct dependencies
 * 2. Steps start executing as soon as all their dependencies complete
 * 3. For repeated execution steps, executes all entity calls in parallel
 * 4. Merges all subgraph responses into a unified result
 *
 * Introspection queries (__schema, __type) targeting the virtual "$introspection"
 * subgraph are handled internally using graphql-java against the supergraph schema.
 */
public final class Executor {

    private static final Logger log = LoggerFactory.getLogger(Executor.class);

    /**
     * The name of the virtual introspection subgraph.
     */
    public static final String INTROSPECTION_SUBGRAPH = "$introspection";

    private final Map<String, SubgraphClient> subgraphClients;
    /** The supergraph schema for introspection, or null without introspection support. */
    private final GraphQLSchema supergraphSchema;
    private final ExecutionListener listener;

    /**
     * Creates an Executor without introspection support.
     * Introspection queries will fail with "No client for subgraph: $introspection".
     */
    public Executor(Map<String, SubgraphClient> subgraphClients) {
        this(subgraphClients, null, ExecutionListener.NOOP);
    }

    /**
     * Creates an Executor with introspection support.
     *
     * @param subgraphClients the subgraph clients for external subgraphs
     * @param supergraphSchema the supergraph schema for introspection (may be null)
     */
    public Executor(Map<String, SubgraphClient> subgraphClients, GraphQLSchema supergraphSchema) {
        this(subgraphClients, supergraphSchema, ExecutionListener.NOOP);
    }

    /**
     * Creates an Executor with introspection support and an execution listener.
     *
     * @param subgraphClients the subgraph clients for external subgraphs
     * @param supergraphSchema the supergraph schema for introspection (may be null)
     * @param listener listener for execution events (metrics, logging, etc.)
     */
    public Executor(Map<String, SubgraphClient> subgraphClients, GraphQLSchema supergraphSchema,
                    ExecutionListener listener) {
        this.subgraphClients = new LinkedHashMap<>(subgraphClients);
        // The GraphQL instance for introspection is built when a step needs it: executors are created per request
        this.supergraphSchema = supergraphSchema;
        this.listener = listener != null ? listener : ExecutionListener.NOOP;
    }

    /**
     * Executes the given plan with the provided variables.
     *
     * @param plan the execution plan to execute
     * @param variables the query variables
     * @return the merged execution result wrapped in a Mono
     */
    public Mono<ExecutionResult> execute(ExecutionPlan plan, Map<String, Object> variables) {
        return executeWithInternalFields(plan, variables)
            .map(result -> withoutArtificialFields(decodeStrings(result), plan));
    }

    /**
     * Executes the plan like {@link #execute}, but leaves the fields the planner added for its own use (keys,
     * requirements, type names) in the data, for a writer that only writes the selected fields anyway, such as the
     * {@link ResponseWriter}.
     *
     * @param plan the execution plan to execute
     * @param variables the query variables
     * @return the merged execution result wrapped in a Mono
     */
    public Mono<ExecutionResult> executeWithInternalFields(ExecutionPlan plan, Map<String, Object> variables) {
        if (plan.isEmpty()) {
            return Mono.just(ExecutionResultImpl.newExecutionResult()
                .data(Map.of())
                .build());
        }

        // Each step starts as soon as its dependencies are done; the request completes with the last step
        return Mono.<ExecutionContext>create(sink -> new StepScheduler(plan, variables, sink).start())
            .map(this::buildResult);
    }

    /**
     * Runs the steps of one execution: each step (or group of steps that run together) starts its subgraph call as
     * soon as the steps it depends on are done, and the execution completes when all are. Replaces a graph of
     * Reactor operators per step (zip of the dependencies, cache, error recovery), which cost about a twentieth of
     * the gateway's CPU: the counters of open dependencies are atomic, so a step starts exactly once, from the
     * callback of its last dependency, on whichever thread delivers it.
     *
     * <p>A failed step does not fail the execution: its error goes into the result and the steps depending on it
     * still run (their entities get null fields). Every call is subscribed with the execution's subscriber
     * context, and cancelling the execution cancels the running calls.
     */
    private final class StepScheduler {

        /** A step, or steps that run together (see {@link StepGroup}). */
        private final class Node {
            final List<ExecutionStep> steps;
            final List<Node> dependents = new ArrayList<>(2);
            final AtomicInteger openDependencies;
            final AtomicBoolean finished = new AtomicBoolean();
            volatile StepResult result;
            volatile Disposable call;

            /** Whether the node's steps send different operations: lookups merged into one request. */
            final boolean mergedLookups;

            Node(List<ExecutionStep> steps, int dependencies) {
                this.steps = steps;
                this.openDependencies = new AtomicInteger(dependencies);
                this.mergedLookups = steps.size() > 1 && steps.stream()
                    .anyMatch(step -> step.operation() != steps.get(0).operation()
                        && !OperationTexts.compact(step.operation()).equals(OperationTexts.compact(steps.get(0)
                            .operation())));
            }

            ExecutionStep first() {
                return steps.get(0);
            }
        }

        private final Map<String, Object> queryVariables;
        private final MonoSink<ExecutionContext> sink;
        private final ExecutionContext sharedContext;
        private final Map<String, SubgraphClient> clients = new HashMap<>();
        /** The nodes in topological order. */
        private final List<Node> nodes;
        private final AtomicInteger openNodes;
        /** The execution's subscriber context, for every call. */
        private final Context context;
        private volatile boolean cancelled;

        StepScheduler(ExecutionPlan plan, Map<String, Object> queryVariables, MonoSink<ExecutionContext> sink) {
            this.queryVariables = queryVariables;
            this.sink = sink;
            this.context = Context.of(sink.contextView());
            Schedule schedule = SCHEDULES.get(plan);
            Set<String> aliasSubgraphs = new HashSet<>();
            subgraphClients.forEach((name, client) -> {
                if (client.batching().mode() == BatchingOptions.Mode.ALIAS) {
                    aliasSubgraphs.add(name);
                }
            });
            if (!aliasSubgraphs.isEmpty()) {
                Schedule base = schedule;
                schedule = MERGED_SCHEDULES.get(base).computeIfAbsent(aliasSubgraphs, base::mergeLookups);
            }
            nodes = new ArrayList<>(schedule.nodes().size());
            for (int i = 0; i < schedule.nodes().size(); i++) {
                nodes.add(new Node(schedule.nodes().get(i), schedule.dependencyCounts()[i]));
            }
            for (int i = 0; i < nodes.size(); i++) {
                for (int dependent : schedule.dependents()[i]) {
                    nodes.get(i).dependents.add(nodes.get(dependent));
                }
            }
            openNodes = new AtomicInteger(nodes.size());

            Map<String, Set<String>> repeated = schedule.repeatedOperations();
            this.sharedContext = new ExecutionContext(!schedule.mutation(), repeated);
            sharedContext.reuseSources = plan.reuseSources();
            // Per-execution clients that share identical query calls between steps
            subgraphClients.forEach((name, client) -> {
                SubgraphClient listening = new ListeningSubgraphClient(client, name, listener);
                Set<String> operations = repeated.getOrDefault(name, Set.of());
                clients.put(name, operations.isEmpty() ? listening : new SharedCallSubgraphClient(listening, operations));
            });
            sink.onCancel(this::cancel);
        }

        void start() {
            // Collected first: a call that completes synchronously starts its dependents right away
            List<Node> ready = nodes.stream().filter(node -> node.openDependencies.get() == 0).toList();
            ready.forEach(this::run);
        }

        private void run(Node node) {
            if (cancelled) {
                return;
            }
            Mono<StepResult> execution;
            try {
                execution = execute(node);
            } catch (RuntimeException e) {
                // An invalid plan (e.g. a lookup step without an entity path) fails the execution
                cancel();
                sink.error(e);
                return;
            }
            StepCall call = new StepCall(node);
            node.call = call;
            execution.subscribe(call);
        }

        /**
         * Receives a node's result, with the execution's subscriber context (without a context operator per call,
         * and read from the sink once per execution).
         */
        private final class StepCall extends BaseSubscriber<StepResult> {
            private final Node node;

            StepCall(Node node) {
                this.node = node;
            }

            @Override
            protected void hookOnNext(StepResult result) {
                done(node, result);
            }

            @Override
            protected void hookOnError(Throwable error) {
                done(node, failed(node.first(), error));
            }

            @Override
            protected void hookOnComplete() {
                done(node, new StepResult());
            }

            @Override
            public Context currentContext() {
                return context;
            }
        }

        private Mono<StepResult> execute(Node node) {
            ExecutionStep step = node.first();
            if (step.isRoot()) {
                return executeRootStep(step, queryVariables, clients);
            }
            if (node.mergedLookups) {
                return executeMergedLookups(node.steps, sharedContext, queryVariables, clients);
            }
            if (node.steps.size() > 1 || step.repeatedExecution()) {
                return executeGroup(node.steps, sharedContext, queryVariables, clients);
            }
            return executeStepWithContext(step, sharedContext, queryVariables, clients);
        }

        private void done(Node node, StepResult result) {
            if (!node.finished.compareAndSet(false, true)) {
                return;
            }
            node.result = result;
            try {
                // Dependents read the shared response tree, so a result enters it before they start
                sharedContext.merge(result);
                node.steps.forEach(step -> sharedContext.finishedSteps.add(step.id()));
            } catch (RuntimeException e) {
                cancel();
                sink.error(e);
                return;
            }
            for (Node dependent : node.dependents) {
                if (dependent.openDependencies.decrementAndGet() == 0) {
                    run(dependent);
                }
            }
            if (openNodes.decrementAndGet() == 0 && !cancelled) {
                sink.success(mergeAllStepResults(nodes.stream().map(n -> (Object) n.result).toArray()));
            }
        }

        private void cancel() {
            cancelled = true;
            for (Node node : nodes) {
                Disposable call = node.call;
                if (call != null) {
                    call.dispose();
                }
            }
        }
    }

    /**
     * The result of a step that failed (e.g. a timeout): its error, instead of failing the entire execution.
     */
    private StepResult failed(ExecutionStep step, Throwable e) {
        log.error("Step {} to subgraph '{}' failed: {}", step.id(), step.subgraph(), e.getMessage(), e);
        StepResult errorResult = new StepResult();
        errorResult.addError(subgraphError(step.subgraph(), e));
        return errorResult;
    }

    private static final IdentityCache<ExecutionPlan, Schedule> SCHEDULES = new IdentityCache<>(Schedule::of);
    /** The schedules with merged lookups, by schedule and the subgraphs in alias mode. */
    private static final IdentityCache<Schedule, Map<Set<String>, Schedule>> MERGED_SCHEDULES =
        new IdentityCache<>(schedule -> new ConcurrentHashMap<>());

    /**
     * How a plan's steps run, worked out once per plan: the nodes (steps, or groups of steps that run together) in
     * topological order, how many nodes each waits for and which wait for it, and the operations that several nodes
     * send, whose calls and entities can be shared.
     *
     * @param lookups  whether each node's steps are lookups that may run together ({@link #isGroupable})
     * @param mutation whether the plan has mutation steps: the lookups after one top-level field must see what it
     *                 changed, so nothing fetched before it is reused, neither calls nor entities
     */
    private record Schedule(List<List<ExecutionStep>> nodes, int[] dependencyCounts, int[][] dependents,
                            boolean[] lookups, boolean mutation, Map<String, Set<String>> repeatedOperations) {

        /**
         * This schedule with the lookup nodes to each of the given subgraphs (in alias mode) at the same depth merged
         * into one node, which waits for all their dependencies and sends their lookups as one request (like Fusion).
         * A lookup's depth is the length of the longest chain of nodes before it, so merged nodes never depend on
         * each other.
         */
        Schedule mergeLookups(Set<String> subgraphs) {
            if (mutation) {
                return this;
            }
            int count = nodes.size();
            List<List<Integer>> dependencies = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                dependencies.add(new ArrayList<>());
            }
            for (int i = 0; i < count; i++) {
                for (int dependent : dependents[i]) {
                    dependencies.get(dependent).add(i);
                }
            }
            // Nodes are in topological order: a node's dependencies come before it
            int[] depth = new int[count];
            for (int i = 0; i < count; i++) {
                for (int dependency : dependencies.get(i)) {
                    depth[i] = Math.max(depth[i], depth[dependency] + 1);
                }
            }
            int[] target = new int[count];
            Map<List<Object>, Integer> rounds = new HashMap<>();
            boolean merged = false;
            for (int i = 0; i < count; i++) {
                ExecutionStep step = nodes.get(i).get(0);
                target[i] = i;
                // Lookups that cannot be aliased are sent on their own by the merged node
                if (lookups[i] && subgraphs.contains(step.subgraph())) {
                    Integer first = rounds.putIfAbsent(List.of(step.subgraph(), depth[i]), i);
                    if (first != null) {
                        target[i] = first;
                        merged = true;
                    }
                }
            }
            if (!merged) {
                return this;
            }
            // The merged graph, with the nodes in topological order again
            Map<Integer, List<ExecutionStep>> steps = new LinkedHashMap<>();
            Map<Integer, Set<Integer>> waitsFor = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                steps.computeIfAbsent(target[i], t -> new ArrayList<>()).addAll(nodes.get(i));
                Set<Integer> targetDependencies = waitsFor.computeIfAbsent(target[i], t -> new LinkedHashSet<>());
                for (int dependency : dependencies.get(i)) {
                    targetDependencies.add(target[dependency]);
                }
            }
            // By depth: a node's dependencies are less deep than it
            List<Integer> order = new ArrayList<>(steps.keySet());
            order.sort(Comparator.comparingInt(node -> depth[node]));
            Map<Integer, Integer> index = new HashMap<>();
            for (int i = 0; i < order.size(); i++) {
                index.put(order.get(i), i);
            }
            int[] counts = new int[order.size()];
            List<List<Integer>> mergedDependents = new ArrayList<>();
            order.forEach(node -> mergedDependents.add(new ArrayList<>()));
            for (Integer node : order) {
                counts[index.get(node)] = waitsFor.get(node).size();
                for (Integer dependency : waitsFor.get(node)) {
                    mergedDependents.get(index.get(dependency)).add(index.get(node));
                }
            }
            boolean[] mergedLookups = new boolean[order.size()];
            for (int i = 0; i < order.size(); i++) {
                mergedLookups[i] = lookups[order.get(i)];
            }
            return new Schedule(order.stream().map(node -> List.copyOf(steps.get(node))).toList(), counts,
                mergedDependents.stream().map(list -> list.stream().mapToInt(Integer::intValue).toArray())
                    .toArray(int[][]::new),
                mergedLookups, mutation, repeatedOperations);
        }

        static Schedule of(ExecutionPlan plan) {
            boolean mutation = plan.steps().stream()
                .anyMatch(step -> step.operation().getOperation() == OperationDefinition.Operation.MUTATION);
            // Lookup steps that send the same operation to the same subgraph once the same steps are done run as one
            // (entities deduplicated together, one batch)
            List<List<ExecutionStep>> nodes = new ArrayList<>();
            List<Boolean> lookups = new ArrayList<>();
            List<List<Integer>> dependencies = new ArrayList<>();
            Map<Integer, Integer> nodeOfStep = new HashMap<>();
            Map<StepGroup, Integer> groups = new HashMap<>();
            for (ExecutionStep step : topologicalSort(plan.steps())) {
                List<Integer> stepDependencies = step.dependsOn().stream().map(nodeOfStep::get).distinct().toList();
                Integer node = null;
                StepGroup group = null;
                if (!step.isRoot() && isGroupable(step)) {
                    group = new StepGroup(step.subgraph(), OperationTexts.compact(step.operation()),
                        stepDependencies.stream().map(index -> nodes.get(index).get(0).id()).sorted().toList());
                    node = groups.get(group);
                }
                if (node == null) {
                    node = nodes.size();
                    nodes.add(new ArrayList<>(List.of(step)));
                    lookups.add(group != null);
                    dependencies.add(stepDependencies);
                    if (group != null) {
                        groups.put(group, node);
                    }
                } else {
                    nodes.get(node).add(step);
                }
                nodeOfStep.put(step.id(), node);
            }

            int[] dependencyCounts = new int[nodes.size()];
            boolean[] nodeLookups = new boolean[nodes.size()];
            List<List<Integer>> dependents = new ArrayList<>();
            nodes.forEach(node -> dependents.add(new ArrayList<>()));
            for (int node = 0; node < nodes.size(); node++) {
                dependencyCounts[node] = dependencies.get(node).size();
                nodeLookups[node] = lookups.get(node);
                for (int dependency : dependencies.get(node)) {
                    dependents.get(dependency).add(node);
                }
            }

            // Calls and entities can only be shared between nodes that send the same operation to the same subgraph
            Map<String, Set<String>> seen = new HashMap<>();
            Map<String, Set<String>> repeated = new HashMap<>();
            if (!mutation) {
                for (List<ExecutionStep> node : nodes) {
                    ExecutionStep step = node.get(0);
                    String text = OperationTexts.compact(step.operation());
                    if (!seen.computeIfAbsent(step.subgraph(), s -> new HashSet<>()).add(text)) {
                        repeated.computeIfAbsent(step.subgraph(), s -> new HashSet<>()).add(text);
                    }
                }
            }
            return new Schedule(nodes.stream().map(List::copyOf).toList(), dependencyCounts,
                dependents.stream().map(list -> list.stream().mapToInt(Integer::intValue).toArray())
                    .toArray(int[][]::new),
                nodeLookups, mutation, repeated);
        }
    }

    /** Lookup steps that can run together: the same operation to the same subgraph after the same steps. */
    private record StepGroup(String subgraph, String operation, List<Integer> dependencies) {
    }

    private static boolean isGroupable(ExecutionStep step) {
        return step.repeatedExecution() && step.entityPath() != null
            && step.operation().getOperation() == OperationDefinition.Operation.QUERY
            && !INTROSPECTION_SUBGRAPH.equals(step.subgraph());
    }

    private Mono<StepResult> executeGroup(List<ExecutionStep> steps, ExecutionContext ctx,
                                          Map<String, Object> queryVariables, Map<String, SubgraphClient> clients) {
        SubgraphClient client = clients.get(steps.get(0).subgraph());
        if (client == null) {
            return Mono.error(new ExecutionException("No client for subgraph: " + steps.get(0).subgraph()));
        }
        return executeRepeatedSteps(steps, client, ctx, queryVariables);
    }

    /**
     * Executes a step with a pre-built context from its dependencies.
     */
    private Mono<StepResult> executeStepWithContext(ExecutionStep step, ExecutionContext ctx,
                                                     Map<String, Object> queryVariables,
                                                     Map<String, SubgraphClient> clients) {
        // Introspection steps should always be root steps, but handle it just in case
        if (INTROSPECTION_SUBGRAPH.equals(step.subgraph())) {
            return executeIntrospectionStep(step, Map.of());
        }

        SubgraphClient client = clients.get(step.subgraph());
        if (client == null) {
            return Mono.error(new ExecutionException("No client for subgraph: " + step.subgraph()));
        }

        // Entity lookups, which run once per entity, are executed as groups. Other dependent steps are root steps
        // that wait for others: a root field with @require arguments, which reads them from the response root, or a
        // group of a mutation's top-level fields, which runs after the group before it
        if (step.entityPath() != null) {
            throw new ExecutionException("Lookup step " + step.id() + " has no requirements to run per entity; "
                + "execution plans must be created by the OperationPlanner");
        }
        Map<String, Object> stepVariables = new LinkedHashMap<>(queryVariables == null ? Map.of() : queryVariables);
        synchronized (ctx) {
            stepVariables.putAll(new RequirementReader(step.possibleTypes())
                .extractVariables(step.requirements(), ctx.getMergedData()));
        }
        if (lacksNonNullVariable(step.operation(), stepVariables)) {
            return Mono.just(nullRootFields(step.operation()));
        }
        return executeRootStep(step, stepVariables, clients);
    }

    /** The GraphQL error for a failed subgraph request; a timeout is also reported to the listener. */
    private GraphQLError subgraphError(String subgraph, Throwable e) {
        if (e instanceof SubgraphTimeoutException timeout) {
            log.warn("Subgraph '{}' timed out", timeout.subgraphName());
            listener.onSubgraphTimeout(timeout.subgraphName());
            return new SubgraphTimeoutError(timeout.subgraphName());
        }
        log.warn("Subgraph '{}' execution error: {}", subgraph, e.getMessage());
        return new SubgraphExecutionError(subgraph, e.getMessage());
    }

    /**
     * Merges all step results into a final execution context.
     */
    private ExecutionContext mergeAllStepResults(Object[] results) {
        ExecutionContext ctx = new ExecutionContext();
        for (Object result : results) {
            ctx.merge((StepResult) result);
        }
        return ctx;
    }

    /**
     * Sorts steps topologically based on dependencies.
     * Steps with no dependencies come first.
     */
    private static List<ExecutionStep> topologicalSort(List<ExecutionStep> steps) {
        Map<Integer, ExecutionStep> stepMap = new HashMap<>();
        for (ExecutionStep step : steps) {
            stepMap.put(step.id(), step);
        }

        Map<Integer, Integer> inDegree = new HashMap<>();
        for (ExecutionStep step : steps) {
            inDegree.put(step.id(), step.dependsOn().size());
        }

        List<ExecutionStep> sorted = new ArrayList<>();
        List<Integer> queue = new ArrayList<>();

        for (ExecutionStep step : steps) {
            if (step.isRoot()) {
                queue.add(step.id());
            }
        }

        while (!queue.isEmpty()) {
            int stepId = queue.remove(0);
            sorted.add(stepMap.get(stepId));

            for (ExecutionStep step : steps) {
                if (step.dependsOn().contains(stepId)) {
                    int newDegree = inDegree.get(step.id()) - 1;
                    inDegree.put(step.id(), newDegree);
                    if (newDegree == 0) {
                        queue.add(step.id());
                    }
                }
            }
        }

        if (sorted.size() != steps.size()) {
            throw new ExecutionException("Circular dependency detected in execution plan");
        }

        return sorted;
    }

    /**
     * Executes a root step with the query variables.
     */
    private Mono<StepResult> executeRootStep(ExecutionStep step, Map<String, Object> variables,
                                             Map<String, SubgraphClient> clients) {
        // Handle introspection subgraph internally
        if (INTROSPECTION_SUBGRAPH.equals(step.subgraph())) {
            return executeIntrospectionStep(step, variables);
        }

        SubgraphClient client = clients.get(step.subgraph());
        if (client == null) {
            return Mono.error(new ExecutionException("No client for subgraph: " + step.subgraph()));
        }

        // Filter variables to only those defined in the step's operation
        Map<String, Object> filteredVariables = filterVariablesForOperation(step.operation(), variables);
        return client.execute(step.operation(), filteredVariables)
            .map(result -> {
                StepResult stepResult = new StepResult();
                if (result.getData() != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = (Map<String, Object>) result.getData();
                    // The response is completed in place (null propagation): data of a client that returns other
                    // maps than the parsed compact ones (which may be immutable) is copied
                    stepResult.setRootData(data instanceof CompactMap ? data : ResultCopies.deepCopy(data));
                    log.debug("Step {} received data from subgraph '{}'", step.id(), step.subgraph());
                }
                // Capture any GraphQL errors from the subgraph response
                if (result.getErrors() != null && !result.getErrors().isEmpty()) {
                    log.info("Step {} received {} error(s) from subgraph '{}'",
                        step.id(), result.getErrors().size(), step.subgraph());
                    for (graphql.GraphQLError error : result.getErrors()) {
                        log.info("Subgraph '{}' error: {} (type: {})",
                            step.subgraph(), error.getMessage(), error.getErrorType());
                        stepResult.addError(error);
                    }
                }
                return stepResult;
            });
    }

    /**
     * Executes an introspection step against the supergraph schema.
     */
    private Mono<StepResult> executeIntrospectionStep(ExecutionStep step, Map<String, Object> variables) {
        if (supergraphSchema == null) {
            return Mono.error(new ExecutionException(
                "Introspection not supported: no supergraph schema provided to executor"));
        }

        // Convert operation to query string
        OperationDefinition operation = step.operation();
        Document document = Document.newDocument()
            .definition(operation)
            .build();
        String queryString = AstPrinter.printAst(document);

        ExecutionInput input = ExecutionInput.newExecutionInput()
            .query(queryString)
            .variables(variables != null ? variables : Map.of())
            .build();

        return Mono.fromFuture(GraphQL.newGraphQL(supergraphSchema).build().executeAsync(input))
            .map(result -> {
                StepResult stepResult = new StepResult();
                if (result.getData() != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = (Map<String, Object>) result.getData();
                    stepResult.setRootData(data);
                }
                return stepResult;
            });
    }

    /**
     * Executes lookup steps that send the same operation to the same subgraph and wait for the same steps (a
     * {@link StepGroup}) as one: their entities are deduplicated together and fetched in the same batches.
     */
    private Mono<StepResult> executeRepeatedSteps(List<ExecutionStep> steps, SubgraphClient client,
                                                  ExecutionContext ctx, Map<String, Object> queryVariables) {
        Lookup lookup = prepare(steps, client, ctx, queryVariables);
        if (lookup == null) {
            return Mono.just(new StepResult());
        }
        return finish(lookup, ctx, fetch(lookup, client));
    }

    /**
     * A lookup prepared for fetching: its entities (to fetch, or reused from other steps' fetches) and the positions
     * it skips.
     */
    private record Lookup(ExecutionStep step, Set<String> nullFieldNames, List<String> wrapperPath,
                          List<UniqueEntity> toFetch, List<UniqueEntity> reused,
                          List<Mono<ExecutionResult>> reusedResults, List<EntityResult> skipped) {
    }

    // When the whole group uses one required variable, its value alone identifies an entity.
    // Members can read that value from different paths, but must use the same variable name.
    private static @Nullable String singleRequiredKey(List<ExecutionStep> steps, Map<String, Object> variables,
                                                       String[] required) {
        if (!variables.isEmpty() || required.length != 1) {
            return null;
        }
        for (ExecutionStep member : steps) {
            if (member.requirements().size() != 1 || !member.requirements().containsKey(required[0])) {
                return null;
            }
        }
        return required[0];
    }

    /** Collects the entities of steps that send the same operation; null if there is nothing to do. */
    private @Nullable Lookup prepare(List<ExecutionStep> steps, SubgraphClient client, ExecutionContext ctx,
                                     Map<String, Object> queryVariables) {
        // The steps share the operation, so its properties are the first step's
        ExecutionStep step = steps.get(0);
        final Set<String> nullFieldNames = getFirstLevelFieldNames(step.operation());
        final List<String> wrapperPath = lookupWrapperPath(step.operation());
        final Map<String, Object> operationVariables = filterVariablesForOperation(step.operation(), queryVariables);
        final String[] requiredVariables = requiredVariables(step.operation());

        // Group entities by the variables their lookup needs: the same entity often appears
        // at many positions (e.g. one product under many reviews), but is fetched only once.
        String singleKey = singleRequiredKey(steps, operationVariables, requiredVariables);
        Map<Object, UniqueEntity> uniqueEntities = new LinkedHashMap<>();
        List<EntityResult> skipped = new ArrayList<>();
        // The entities' objects are read under the lock of the merges: steps running in parallel merge their
        // results into the same objects
        synchronized (ctx) {
            for (int memberIndex = 0; memberIndex < steps.size(); memberIndex++) {
                ExecutionStep member = steps.get(memberIndex);
                List<Map<String, Object>> parentContexts = selectParentContexts(member, ctx);
                RequirementReader reader = new RequirementReader(member.possibleTypes());
                if (singleKey != null) {
                    SelectedValue selection = member.requirements().get(singleKey);
                    for (Map<String, Object> context : parentContexts) {
                        Object value = reader.extractFromSelectedValue(context, selection);
                        if (value == null) {
                            skipped.add(new EntityResult(context, null));
                        } else {
                            uniqueEntities.computeIfAbsent(value, key -> {
                                CompactMap variables = new CompactMap(1);
                                variables.append(singleKey, key);
                                return new UniqueEntity(variables);
                            }).add(context, memberIndex);
                        }
                    }
                    continue;
                }
                for (Map<String, Object> context : parentContexts) {
                    // Start with filtered query variables, then overlay requirement variables
                    // Requirement variables take precedence since they're entity-specific
                    Map<String, Object> stepVariables =
                        new CompactMap(operationVariables.size() + member.requirements().size());
                    stepVariables.putAll(operationVariables);
                    reader.putVariables(member.requirements(), context, stepVariables);
                    if (lacksAny(requiredVariables, stepVariables)) {
                        skipped.add(new EntityResult(context, null));
                        continue;
                    }
                    uniqueEntities.computeIfAbsent(stepVariables, key -> new UniqueEntity(stepVariables))
                        .add(context, memberIndex);
                }
            }
            if (ctx.reuseEntities && client.reusesResults() && !uniqueEntities.isEmpty()) {
                reuseFetchedObjects(step, ctx, operationVariables, wrapperPath, singleKey, uniqueEntities, skipped);
            }
        }
        if (uniqueEntities.isEmpty() && skipped.isEmpty()) {
            return null;
        }

        // Entities that another step of this execution fetches or fetched with the same operation are reused; the
        // others are registered, so that later steps can reuse them in turn
        List<UniqueEntity> toFetch = new ArrayList<>(uniqueEntities.size());
        List<UniqueEntity> reused = new ArrayList<>(0);
        List<Mono<ExecutionResult>> reusedResults = new ArrayList<>(0);
        String operationText = OperationTexts.compact(step.operation());
        if (ctx.reuseEntities && step.operation().getOperation() == OperationDefinition.Operation.QUERY
            && ctx.isRepeated(step.subgraph(), operationText)) {
            for (UniqueEntity entity : uniqueEntities.values()) {
                Sinks.One<ExecutionResult> result = Sinks.one();
                Sinks.One<ExecutionResult> existing = ctx.entityResults.putIfAbsent(
                    new EntityKey(step.subgraph(), operationText, entity.variables()), result);
                if (existing == null) {
                    entity.shareResultWith(result);
                    toFetch.add(entity);
                } else {
                    reused.add(entity);
                    reusedResults.add(existing.asMono());
                }
            }
        } else {
            toFetch.addAll(uniqueEntities.values());
        }

        return new Lookup(step, nullFieldNames, wrapperPath, toFetch, reused, reusedResults, skipped);
    }

    /** Fetches a lookup's entities. */
    private static Mono<List<EntityResult>> fetch(Lookup lookup, SubgraphClient client) {
        ExecutionStep step = lookup.step();
        List<UniqueEntity> toFetch = lookup.toFetch();
        // Fetch the unique entities: one request each, or batched as configured for the subgraph. Most steps
        // fit into one batch, which needs no Flux.
        List<List<UniqueEntity>> batches = batches(toFetch, step.operation(), client.batching());
        Mono<List<EntityResult>> fetched = batches.isEmpty() ? Mono.just(List.of())
            : batches.size() == 1
            ? fetchBatchOrFail(step, client, batches.get(0))
            : Flux.fromIterable(batches)
                .flatMap(batch -> fetchBatchOrFail(step, client, batch))
                .collectList()
                .map(lists -> {
                    List<EntityResult> all = new ArrayList<>();
                    lists.forEach(all::addAll);
                    return all;
                });
        return fetched;
    }

    /** Merges a lookup's fetched (and reused and skipped) entities into the response. */
    private Mono<StepResult> finish(Lookup lookup, ExecutionContext ctx, Mono<List<EntityResult>> fetched) {
        ExecutionStep step = lookup.step();
        if (!lookup.reused().isEmpty()) {
            fetched = Mono.zip(fetched, reuse(lookup.reused(), lookup.reusedResults()), (own, others) -> {
                List<EntityResult> all = new ArrayList<>(own.size() + others.size());
                all.addAll(own);
                all.addAll(others);
                return all;
            });
        }
        return fetched.map(entityResults -> {
            StepResult stepResult = new StepResult();
            for (EntityResult entityResult : entityResults) {
                mergeEntityResult(entityResult, step, ctx, lookup.wrapperPath(), lookup.nullFieldNames(), stepResult);
            }
            for (EntityResult entityResult : lookup.skipped()) {
                mergeEntityResult(entityResult, step, ctx, lookup.wrapperPath(), lookup.nullFieldNames(), stepResult);
            }
            return stepResult;
        });
    }

    /**
     * Executes lookups of different operations to one subgraph in alias mode that run together ({@link Schedule}):
     * the lookups that fit into one batch are sent as one aliased operation, the others as they would be on their
     * own.
     */
    private Mono<StepResult> executeMergedLookups(List<ExecutionStep> steps, ExecutionContext ctx,
                                                 Map<String, Object> queryVariables,
                                                 Map<String, SubgraphClient> clients) {
        // Only the subgraphs of the gateway's clients in alias mode have merged lookups
        SubgraphClient client = clients.get(steps.get(0).subgraph());
        Map<String, List<ExecutionStep>> byOperation = new LinkedHashMap<>();
        for (ExecutionStep step : steps) {
            byOperation.computeIfAbsent(OperationTexts.compact(step.operation()), text -> new ArrayList<>()).add(step);
        }
        List<Lookup> lookups = new ArrayList<>();
        for (List<ExecutionStep> group : byOperation.values()) {
            Lookup lookup = prepare(group, client, ctx, queryVariables);
            if (lookup != null) {
                lookups.add(lookup);
            }
        }
        int maxBatchSize = client.batching().maxBatchSize();
        List<Lookup> combined = lookups.stream()
            .filter(lookup -> !lookup.toFetch().isEmpty() && lookup.toFetch().size() <= maxBatchSize
                && AliasBatch.supports(lookup.step().operation()))
            .toList();
        Mono<List<List<ExecutionResult>>> combinedResults = combined.size() < 2 ? null
            : fetchCombined(combined, client).cache();
        List<Mono<StepResult>> results = new ArrayList<>(lookups.size());
        for (Lookup lookup : lookups) {
            int part = combinedResults == null ? -1 : combined.indexOf(lookup);
            Mono<List<EntityResult>> fetched = part < 0 ? fetch(lookup, client)
                : distribute(lookup, combinedResults.map(parts -> parts.get(part)));
            results.add(finish(lookup, ctx, fetched));
        }
        return Flux.merge(results).collectList().map(Executor::combineStepResults);
    }

    private static Mono<List<List<ExecutionResult>>> fetchCombined(List<Lookup> lookups, SubgraphClient client) {
        List<AliasBatch.Part> parts = lookups.stream()
            .map(lookup -> new AliasBatch.Part(lookup.step().operation(),
                lookup.toFetch().stream().map(UniqueEntity::variables).toList()))
            .toList();
        AliasBatch batch = AliasBatch.combine(parts);
        return client.execute(batch.operation(), batch.variables()).map(batch::splitParts);
    }

    /**
     * Hands a lookup's part of a combined batch to its entities; a failed batch nulls every position, reported once
     * per lookup (like {@link #fetchBatchOrFail}).
     */
    private static Mono<List<EntityResult>> distribute(Lookup lookup, Mono<List<ExecutionResult>> results) {
        List<UniqueEntity> batch = lookup.toFetch();
        // A part has one result per entity of the lookup (AliasBatch#splitParts)
        return results.map(list -> {
            List<EntityResult> entityResults = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).shareResult(list.get(i));
                entityResults.addAll(fanOut(batch.get(i), list.get(i)));
            }
            return entityResults;
        }).onErrorResume(e -> {
            for (UniqueEntity entity : batch) {
                entity.shareError(e);
            }
            List<EntityResult> failed = new ArrayList<>();
            for (UniqueEntity entity : batch) {
                for (Map<String, Object> context : entity.positions()) {
                    failed.add(new EntityResult(context, null, failed.isEmpty() ? e : null));
                }
            }
            return Mono.just(failed);
        });
    }

    private static StepResult combineStepResults(List<StepResult> results) {
        StepResult combined = new StepResult();
        // Lookups have no root data
        for (StepResult result : results) {
            result.getErrors().forEach(combined::addError);
        }
        return combined;
    }

    /**
     * Takes the entities that steps which are already done fetched from the same subgraph with every field of this
     * lookup ({@link ExecutionPlan#reuseSources()}) out of the entities to fetch: an object there whose key
     * variables (read with this step's requirements) are an entity's, and whose fields are all set, is the entity's
     * lookup result. Called under the lock of the merges.
     */
    private void reuseFetchedObjects(ExecutionStep step, ExecutionContext ctx, Map<String, Object> operationVariables,
                                     List<String> wrapperPath, @Nullable String singleKey,
                                     Map<Object, UniqueEntity> uniqueEntities, List<EntityResult> results) {
        List<ExecutionPlan.ReuseSource> sources = ctx.reuseSources.get(step.id());
        if (sources == null) {
            return;
        }
        String lookupKey = lookupFieldResponseKey(step.operation(), wrapperPath.size());
        RequirementReader reader = new RequirementReader(step.possibleTypes());
        for (ExecutionPlan.ReuseSource source : sources) {
            if (!ctx.finishedSteps.contains(source.step())) {
                continue;
            }
            List<Map<String, Object>> objects = new ArrayList<>();
            @SuppressWarnings("unchecked")
            Set<String>[] noTypes = new Set[source.path().size() + 1];
            collectEntityTargets(ctx.getMergedData(), source.path(), noTypes, 0, objects);
            for (Map<String, Object> object : objects) {
                Object key;
                if (singleKey != null) {
                    key = reader.extractFromSelectedValue(object, step.requirements().get(singleKey));
                } else {
                    CompactMap variables = new CompactMap(operationVariables.size() + step.requirements().size());
                    variables.putAll(operationVariables);
                    reader.putVariables(step.requirements(), object, variables);
                    key = variables;
                }
                UniqueEntity entity = uniqueEntities.get(key);
                if (entity == null) {
                    continue;
                }
                CompactMap found = new CompactMap(source.fields().size());
                for (Map.Entry<String, String> field : source.fields().entrySet()) {
                    Object value = object.get(field.getValue());
                    if (value == null) {
                        // Null, maybe for an error the other step reported: looked up
                        found = null;
                        break;
                    }
                    found.append(field.getKey(), value);
                }
                if (found == null) {
                    continue;
                }
                uniqueEntities.remove(key);
                Map<String, Object> data = new CompactMap(1);
                data.put(lookupKey, found);
                for (int i = wrapperPath.size() - 1; i >= 0; i--) {
                    Map<String, Object> wrapper = new CompactMap(1);
                    wrapper.put(wrapperPath.get(i), data);
                    data = wrapper;
                }
                results.addAll(fanOut(entity, ExecutionResultImpl.newExecutionResult().data(data).build()));
                if (uniqueEntities.isEmpty()) {
                    return;
                }
            }
        }
    }

    /** The response key of a lookup operation's lookup field, below its wrapper fields. */
    private static String lookupFieldResponseKey(OperationDefinition operation, int wrappers) {
        SelectionSet level = operation.getSelectionSet();
        for (int i = 0; i < wrappers; i++) {
            level = ((Field) level.getSelections().get(0)).getSelectionSet();
        }
        return ((Field) level.getSelections().get(0)).getResultKey();
    }

    /**
     * Fetches a batch; a failure does not fail the step: it is reported once, and every position of the batch's
     * entities gets null fields.
     */
    private static Mono<List<EntityResult>> fetchBatchOrFail(ExecutionStep step, SubgraphClient client,
                                                             List<UniqueEntity> batch) {
        return fetchBatch(step.operation(), client, batch)
            .onErrorResume(e -> {
                for (UniqueEntity entity : batch) {
                    entity.shareError(e);
                }
                List<EntityResult> failed = new ArrayList<>();
                for (UniqueEntity entity : batch) {
                    for (Map<String, Object> context : entity.positions()) {
                        failed.add(new EntityResult(context, null, failed.isEmpty() ? e : null));
                    }
                }
                return Mono.just(failed);
            });
    }

    /**
     * Merges one entity's lookup result into its position in the response: the lookup's data, or null for the
     * step's fields when the entity was skipped, its lookup returned null (e.g. {@code {bookByUpc: null}}) or its
     * request failed. The subgraph's errors and the failure go into {@code stepResult}.
     */
    private void mergeEntityResult(EntityResult entityResult, ExecutionStep step, ExecutionContext ctx,
                                   List<String> wrapperPath, Set<String> nullFieldNames, StepResult stepResult) {
        ExecutionResult result = entityResult.result();
        if (result != null && result.getErrors() != null) {
            result.getErrors().forEach(stepResult::addError);
        }
        if (entityResult.error() != null) {
            stepResult.addError(subgraphError(step.subgraph(), entityResult.error()));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = result == null || result.getData() == null ? null
            : unwrapLookup((Map<String, Object>) result.getData(), wrapperPath);
        // One lock for all merges (root and lookup results are merged deeply, so they can write to the same
        // nested objects)
        synchronized (ctx) {
            if (data == null || hasNullValue(data)) {
                nullFieldNames.forEach(fieldName -> entityResult.context().put(fieldName, null));
            } else {
                mergeIntoContext(entityResult.context(), data);
            }
        }
    }

    private static boolean hasNullValue(Map<String, Object> data) {
        for (Object value : data.values()) {
            if (value == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a variable that the operation declares non-null (without default) has no value, e.g. a key or a
     * {@code @require} value that resolved to null. Such a request is invalid, so it is not sent and the fields it
     * would fetch become null, as in ChilliCream's Fusion federation gateway; the null propagation of the response
     * reports non-null fields among them. Nullable variables are sent with null.
     */
    private static boolean lacksNonNullVariable(OperationDefinition operation, Map<String, Object> variables) {
        return lacksAny(requiredVariables(operation), variables);
    }

    /** The variables an operation declares non-null without a default value (interned, as map keys are). */
    private static String[] requiredVariables(OperationDefinition operation) {
        return REQUIRED_VARIABLES.get(operation);
    }

    // What the executor reads from a step's operation, worked out once per operation instance
    private static final IdentityCache<OperationDefinition, String[]> REQUIRED_VARIABLES =
        new IdentityCache<>(Executor::computeRequiredVariables);
    private static final IdentityCache<OperationDefinition, List<String>> WRAPPER_PATHS =
        new IdentityCache<>(operation -> List.copyOf(computeLookupWrapperPath(operation)));
    private static final IdentityCache<OperationDefinition, Set<String>> FIRST_LEVEL_FIELD_NAMES =
        new IdentityCache<>(operation -> Set.copyOf(computeFirstLevelFieldNames(operation)));

    private static String[] computeRequiredVariables(OperationDefinition operation) {
        return operation.getVariableDefinitions().stream()
            .filter(definition -> definition.getType() instanceof NonNullType && definition.getDefaultValue() == null)
            .map(definition -> definition.getName().intern())
            .toArray(String[]::new);
    }

    private static boolean lacksAny(String[] names, Map<String, Object> variables) {
        for (String name : names) {
            if (variables.get(name) == null) {
                return true;
            }
        }
        return false;
    }

    /**
     * The result of a root step that is not sent: null for each of its top-level fields.
     */
    private static StepResult nullRootFields(OperationDefinition operation) {
        Map<String, Object> data = new LinkedHashMap<>();
        for (Selection<?> selection : operation.getSelectionSet().getSelections()) {
            if (selection instanceof Field field) {
                data.put(field.getResultKey(), null);
            }
        }
        StepResult stepResult = new StepResult();
        stepResult.setRootData(data);
        return stepResult;
    }

    /**
     * Builds the ExecutionResult from the execution context.
     */
    private ExecutionResult buildResult(ExecutionContext ctx) {
        ExecutionResultImpl.Builder builder = ExecutionResultImpl.newExecutionResult()
            .data(ctx.getMergedData());
        for (GraphQLError error : ctx.getErrors()) {
            builder.addError(error);
        }
        return builder.build();
    }

    /**
     * A result whose data has {@link RawString}s (as parsed from subgraph responses) with {@code String}s instead,
     * for consumers of the data as maps.
     */
    public static ExecutionResult decodeStrings(ExecutionResult result) {
        Object data = result.getData();
        Object decoded = RawString.decodeAll(data);
        return decoded == data ? result
            : ExecutionResultImpl.newExecutionResult().from(result).data(decoded).build();
    }

    /**
     * Removes the fields the planner added for its own use from a result of {@link #executeWithInternalFields}:
     * those that are artificial and not requested, for the object's type (paths are "parent.field" or
     * "parent<Type>.field").
     */
    public static ExecutionResult withoutArtificialFields(ExecutionResult result, ExecutionPlan plan) {
        Set<String> artificial = plan.allArtificialFieldPaths();
        if (artificial.isEmpty() || !(result.getData() instanceof Map<?, ?> data)) {
            return result;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> mergedData = (Map<String, Object>) data;
        return ExecutionResultImpl.newExecutionResult()
            .from(result)
            .data(filterArtificialFields(mergedData, artificial, plan.allRequestedFieldPaths(), ""))
            .build();
    }

    /**
     * Recursively filters artificial fields from the response data.
     *
     * @param data the data map to filter
     * @param artificialPaths set of dot-notation paths that are artificial
     * @param currentPath the current path prefix for nested fields
     * @return a new map with artificial fields removed
     */
    private static Map<String, Object> filterArtificialFields(Map<String, Object> data, Set<String> artificial,
                                                        Set<String> requested, String currentPath) {
        String typename = data.get(IntrospectionFields.TYPENAME) instanceof String name ? name : null;
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            String fieldPath = currentPath.isEmpty() ? key : currentPath + "." + key;
            String typedPath = typename == null ? null
                : (currentPath.isEmpty() ? "" : currentPath) + "<" + typename + ">." + key;
            boolean isArtificial = artificial.contains(fieldPath) || (typedPath != null && artificial.contains(typedPath));
            boolean isRequested = requested.contains(fieldPath) || (typedPath != null && requested.contains(typedPath));
            if (isArtificial && !isRequested) {
                continue;
            }
            if (value instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> mapValue = (Map<String, Object>) value;
                result.put(key, filterArtificialFields(mapValue, artificial, requested, fieldPath));
            } else if (value instanceof List<?> list) {
                result.put(key, filterArtificialFieldsInList(list, artificial, requested, fieldPath));
            } else {
                result.put(key, value);
            }
        }
        return result;
    }

    /**
     * Filters artificial fields from a list of values.
     * Each item in the list uses the same path prefix for filtering.
     */
    private static List<?> filterArtificialFieldsInList(List<?> list, Set<String> artificial, Set<String> requested,
                                                 String currentPath) {
        return list.stream()
            .map(item -> {
                if (item instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mapItem = (Map<String, Object>) item;
                    return filterArtificialFields(mapItem, artificial, requested, currentPath);
                }
                if (item instanceof List<?> nested) {
                    return filterArtificialFieldsInList(nested, artificial, requested, currentPath);
                }
                return item;
            })
            .toList();
    }

    /**
     * Filters query variables to only include those defined in the step's operation.
     * This ensures subgraphs only receive the variables they expect.
     */
    private Map<String, Object> filterVariablesForOperation(OperationDefinition operation, Map<String, Object> variables) {
        if (variables == null || variables.isEmpty()) {
            return Map.of();
        }

        Set<String> definedVars = new HashSet<>();
        for (var varDef : operation.getVariableDefinitions()) {
            definedVars.add(varDef.getName());
        }

        if (definedVars.isEmpty()) {
            return Map.of();
        }

        Map<String, Object> filtered = new LinkedHashMap<>();
        for (String varName : definedVars) {
            if (variables.containsKey(varName)) {
                filtered.put(varName, variables.get(varName));
            }
        }
        return filtered;
    }

    /**
     * Extracts a value from a SelectedValue, trying alternatives in order.
     * Package-private for testing.
     */
    Object extractFromSelectedValue(Map<String, Object> context, SelectedValue selectedValue) {
        return new RequirementReader(Map.of()).extractFromSelectedValue(context, selectedValue);
    }

    /**
     * Extracts a value from a context following a path.
     * Package-private for testing.
     */
    Object extractValueFromPath(Map<String, Object> context, Path path) {
        return new RequirementReader(Map.of()).extractValueFromPath(context, path);
    }

    /**
     * Selects the concrete response objects that should drive a repeated lookup: the
     * objects at the step's entity path. An absent target must not fall back to unrelated
     * objects that happen to have the same key fields (see #49).
     */
    private List<Map<String, Object>> selectParentContexts(ExecutionStep step, ExecutionContext ctx) {
        if (step.entityPath() == null) {
            throw new ExecutionException("Repeated step " + step.id() + " has no entity path; "
                + "execution plans must be created by the OperationPlanner");
        }
        List<Map<String, Object>> targets = new ArrayList<>();
        // The types required along the path, by depth (looked up once per object)
        @SuppressWarnings("unchecked")
        Set<String>[] pathTypes = new Set[step.entityPath().size() + 1];
        step.entityPathTypes().forEach((depth, types) -> {
            if (depth < pathTypes.length) {
                pathTypes[depth] = types;
            }
        });
        // Read under the lock of the merges, which write into these objects
        synchronized (ctx) {
            collectEntityTargets(ctx.getMergedData(), step.entityPath(), pathTypes, 0, targets);
            if (!step.entityTypes().isEmpty()) {
                // A lookup for one concrete type (e.g. below "... on Book") skips entities of other types.
                targets.removeIf(target -> target.get(IntrospectionFields.TYPENAME) instanceof String typename
                    && !step.entityTypes().contains(typename));
            }
            return new RequirementReader(step.possibleTypes())
                .filterContextsForRequirements(targets, step.requirements());
        }
    }

    /**
     * Follow response keys, traversing lists without consuming a path segment, and skipping objects whose
     * {@code __typename} is not one of the types required at their position.
     */
    @SuppressWarnings("unchecked")
    private void collectEntityTargets(Object value, List<String> path, Set<String>[] pathTypes,
                                      int index, List<Map<String, Object>> targets) {
        if (value instanceof List<?> list) {
            for (Object item : list) {
                collectEntityTargets(item, path, pathTypes, index, targets);
            }
        } else if (value instanceof Map<?, ?> map) {
            Set<String> types = pathTypes[index];
            if (types != null && map.get(IntrospectionFields.TYPENAME) instanceof String typename
                && !types.contains(typename)) {
                return;
            }
            if (index == path.size()) {
                targets.add((Map<String, Object>) map);
            } else {
                collectEntityTargets(map.get(path.get(index)), path, pathTypes, index + 1, targets);
            }
        }
    }

    /**
     * Merges data from a lookup result into a context.
     */
    private void mergeIntoContext(Map<String, Object> context, Map<String, Object> lookupData) {
        for (Object value : lookupData.values()) {
            if (value instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> innerData = (Map<String, Object>) value;
                deepMerge(context, innerData);
            }
        }
    }

    /**
     * Merges {@code source} into {@code target} in place: objects that several steps return for the same response
     * path (e.g. {@code category} with {@code details} from one subgraph and {@code id} from another) are combined
     * field by field, also inside lists of the same length. Nested objects are updated in place, because later
     * steps may already hold them as lookup targets. A null does not replace a value another step returned.
     */
    @SuppressWarnings("unchecked")
    static void deepMerge(Map<String, Object> target, Map<String, Object> source) {
        if (target instanceof CompactMap compactTarget) {
            source.forEach((key, incoming) -> deepMergeField(compactTarget, key, incoming));
            return;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            Object existing = target.get(entry.getKey());
            Object incoming = entry.getValue();
            if (existing instanceof Map<?, ?> existingMap && incoming instanceof Map<?, ?> incomingMap) {
                deepMerge((Map<String, Object>) existingMap, (Map<String, Object>) incomingMap);
            } else if (existing instanceof List<?> existingList && incoming instanceof List<?> incomingList
                && existingList.size() == incomingList.size()) {
                for (int i = 0; i < existingList.size(); i++) {
                    if (existingList.get(i) instanceof Map<?, ?> existingItem
                        && incomingList.get(i) instanceof Map<?, ?> incomingItem) {
                        deepMerge((Map<String, Object>) existingItem, (Map<String, Object>) incomingItem);
                    }
                }
            } else if (incoming != null || !target.containsKey(entry.getKey())) {
                target.put(entry.getKey(), incoming);
            }
        }
    }

    /** {@link #deepMerge} of one field into a compact map, with one lookup of the key. */
    @SuppressWarnings("unchecked")
    private static void deepMergeField(CompactMap target, String key, Object incoming) {
        int index = target.indexOf(key, 0);
        if (index < 0) {
            target.append(key, incoming);
            return;
        }
        Object existing = target.valueAt(index);
        if (existing instanceof Map<?, ?> existingMap && incoming instanceof Map<?, ?> incomingMap) {
            deepMerge((Map<String, Object>) existingMap, (Map<String, Object>) incomingMap);
        } else if (existing instanceof List<?> existingList && incoming instanceof List<?> incomingList
            && existingList.size() == incomingList.size()) {
            for (int i = 0; i < existingList.size(); i++) {
                if (existingList.get(i) instanceof Map<?, ?> existingItem
                    && incomingList.get(i) instanceof Map<?, ?> incomingItem) {
                    deepMerge((Map<String, Object>) existingItem, (Map<String, Object>) incomingItem);
                }
            }
        } else if (incoming != null) {
            target.setValueAt(index, incoming);
        }
    }

    /**
     * The argument-less fields that lead from a lookup operation's root to its lookup field, as for a lookup nested
     * below Query ({@code lookups { brandById(id: $id) { ... } }} gives ["lookups"]); empty for a lookup on Query.
     */
    static List<String> lookupWrapperPath(OperationDefinition operation) {
        return WRAPPER_PATHS.get(operation);
    }

    private static List<String> computeLookupWrapperPath(OperationDefinition operation) {
        List<String> path = new ArrayList<>();
        SelectionSet level = operation.getSelectionSet();
        while (level != null && level.getSelections().size() == 1 && level.getSelections().get(0) instanceof Field field
            && field.getArguments().isEmpty() && field.getSelectionSet() != null) {
            path.add(field.getResultKey());
            level = field.getSelectionSet();
        }
        return path;
    }

    /**
     * The lookup field's result below a nested lookup's wrapper fields, as {lookupField: result}; a null on the way
     * counts as a null lookup result.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> unwrapLookup(Map<String, Object> data, List<String> wrapperPath) {
        Map<String, Object> current = data;
        for (String key : wrapperPath) {
            if (!(current.get(key) instanceof Map<?, ?> next)) {
                Map<String, Object> nullResult = new HashMap<>();
                nullResult.put(key, null);
                return nullResult;
            }
            current = (Map<String, Object>) next;
        }
        return current;
    }

    /**
     * Extracts the first-level field names from a lookup operation.
     * For an operation like "query { bookById { author { name } } }",
     * this returns ["author"] - the fields directly under the lookup root.
     * These are the fields that should be set to null when a lookup is skipped.
     */
    private static Set<String> getFirstLevelFieldNames(OperationDefinition operation) {
        return FIRST_LEVEL_FIELD_NAMES.get(operation);
    }

    private static Set<String> computeFirstLevelFieldNames(OperationDefinition operation) {
        Set<String> fieldNames = new HashSet<>();
        if (operation.getSelectionSet() == null) {
            return fieldNames;
        }
        SelectionSet lookupLevel = operation.getSelectionSet();
        for (int i = 0; i < lookupWrapperPath(operation).size(); i++) {
            lookupLevel = ((Field) lookupLevel.getSelections().get(0)).getSelectionSet();
        }
        // The first selection is typically the lookup field (e.g., bookById)
        for (Selection<?> selection : lookupLevel.getSelections()) {
            if (selection instanceof Field rootField && rootField.getSelectionSet() != null) {
                // Get the fields under the root (e.g., author under bookById)
                for (Selection<?> innerSelection : rootField.getSelectionSet().getSelections()) {
                    if (innerSelection instanceof Field innerField) {
                        fieldNames.add(innerField.getName());
                    }
                }
            }
        }
        return fieldNames;
    }

    /**
     * Holds result from executing a single step.
     */
    private static class StepResult {
        private Map<String, Object> rootData;
        private final List<GraphQLError> errors = new ArrayList<>();


        Map<String, Object> getRootData() { return rootData; }
        List<GraphQLError> getErrors() { return errors; }

        void setRootData(Map<String, Object> data) { this.rootData = data; }
        void addError(GraphQLError error) { this.errors.add(error); }
    }

    /**
     * An entity to fetch once: the variables of its lookup and every position where it appears.
     */
    private record UniqueEntity(Map<String, Object> variables, List<Map<String, Object>> positions,
                                List<Integer> steps, Sinks.One<ExecutionResult>[] shared) {
        @SuppressWarnings("unchecked")
        UniqueEntity(Map<String, Object> variables) {
            this(variables, new ArrayList<>(), new ArrayList<>(), new Sinks.One[1]);
        }

        /** Adds a position, of the step with this index in a group of steps that run together. */
        void add(Map<String, Object> context, int step) {
            positions.add(context);
            steps.add(step);
        }

        /** Hands this entity's result to other steps of the execution that need the same entity. */
        void shareResultWith(Sinks.One<ExecutionResult> result) {
            shared[0] = result;
        }

        /**
         * Shares the result: a copy, taken before the result is merged into this step's positions (later steps
         * merge their fields into those), unless merging leaves it as it is ({@link ResultCopies#forMerge}).
         */
        void shareResult(ExecutionResult result) {
            if (shared[0] != null) {
                shared[0].tryEmitValue(ExecutionResultImpl.newExecutionResult()
                    .data(ResultCopies.forMerge(result.getData())).build());
            }
        }

        void shareError(Throwable error) {
            if (shared[0] != null) {
                shared[0].tryEmitError(error);
            }
        }
    }

    /**
     * Splits the unique entities of a step into the requests to send: one entity per request
     * without batching (or when the operation can't be alias-batched), otherwise chunks of at
     * most {@link BatchingOptions#maxBatchSize()} entities.
     */
    private static List<List<UniqueEntity>> batches(List<UniqueEntity> entities, OperationDefinition operation,
                                                    BatchingOptions batching) {
        boolean batched = switch (batching.mode()) {
            case NONE -> false;
            case ALIAS -> AliasBatch.supports(operation);
            case VARIABLES -> true;
        };
        int size = batched ? batching.maxBatchSize() : 1;
        List<List<UniqueEntity>> batches = new ArrayList<>();
        for (int start = 0; start < entities.size(); start += size) {
            batches.add(entities.subList(start, Math.min(start + size, entities.size())));
        }
        return batches;
    }

    /**
     * Fetches one batch of unique entities and distributes the results to their positions.
     */
    private static Mono<List<EntityResult>> fetchBatch(OperationDefinition operation, SubgraphClient client,
                                                       List<UniqueEntity> batch) {
        List<Map<String, Object>> variableSets = batch.stream().map(UniqueEntity::variables).toList();
        Mono<List<ExecutionResult>> results;
        if (variableSets.size() == 1) {
            results = client.execute(operation, variableSets.get(0)).map(List::of);
        } else if (client.batching().mode() == BatchingOptions.Mode.VARIABLES) {
            results = client.executeBatch(operation, variableSets);
        } else {
            AliasBatch aliasBatch = AliasBatch.create(operation, variableSets);
            results = client.execute(aliasBatch.operation(), aliasBatch.variables()).map(aliasBatch::split);
        }
        return results.map(list -> {
            if (list.size() != batch.size()) {
                throw new ExecutionException("Subgraph returned " + list.size() + " results for a batch of "
                    + batch.size());
            }
            int positions = 0;
            for (UniqueEntity entity : batch) {
                positions += entity.positions().size();
            }
            List<EntityResult> entityResults = new ArrayList<>(positions);
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).shareResult(list.get(i));
                entityResults.addAll(fanOut(batch.get(i), list.get(i)));
            }
            return entityResults;
        });
    }

    /**
     * Distributes one subgraph result to every position of a deduplicated entity. Errors are
     * reported once, with the first position.
     *
     * <p>The positions of one step share the result's data: they all lie on the step's entity path, so every
     * later step merges the same fields into all of them. Positions of other steps that ran together with it lie
     * on other paths, where later steps may merge other fields: each of those steps gets its own copy. (See also
     * {@link SharedCallSubgraphClient}, which copies for the same reason.)
     */
    private static List<EntityResult> fanOut(UniqueEntity entity, ExecutionResult result) {
        List<Map<String, Object>> contexts = entity.positions();
        List<EntityResult> results = new ArrayList<>(contexts.size());
        results.add(new EntityResult(contexts.get(0), result));
        if (contexts.size() > 1) {
            int firstStep = entity.steps().get(0);
            ExecutionResult withoutErrors = ExecutionResultImpl.newExecutionResult().data(result.getData()).build();
            Map<Integer, ExecutionResult> copies = null;
            for (int i = 1; i < contexts.size(); i++) {
                int step = entity.steps().get(i);
                ExecutionResult shared = withoutErrors;
                if (step != firstStep) {
                    if (copies == null) {
                        copies = new HashMap<>();
                    }
                    shared = copies.computeIfAbsent(step, s -> ExecutionResultImpl.newExecutionResult()
                        .data(ResultCopies.forMerge(result.getData())).build());
                }
                results.add(new EntityResult(contexts.get(i), shared));
            }
        }
        return results;
    }

    /** An entity looked up by a step of an execution: the operation, its subgraph and the lookup's variables. */
    private record EntityKey(String subgraph, String operation, Map<String, Object> variables) {
    }

    /**
     * The results of entities that other steps of the execution fetch: every position gets a copy, as it lies on
     * another response path than the fetching step's (subgraph errors were reported by that step). If that fetch
     * failed, the positions get null fields.
     */
    private static Mono<List<EntityResult>> reuse(List<UniqueEntity> entities, List<Mono<ExecutionResult>> results) {
        return Flux.range(0, entities.size())
            .flatMap(i -> results.get(i)
                .map(result -> copies(entities.get(i), result))
                .onErrorResume(e -> Mono.just(entities.get(i).positions().stream()
                    .map(context -> new EntityResult(context, null)).toList())))
            .collectList()
            .map(lists -> {
                List<EntityResult> all = new ArrayList<>();
                lists.forEach(all::addAll);
                return all;
            });
    }

    /** One copy of the result per step that the entity's positions belong to. */
    private static List<EntityResult> copies(UniqueEntity entity, ExecutionResult result) {
        List<EntityResult> results = new ArrayList<>(entity.positions().size());
        Map<Integer, ExecutionResult> copies = new HashMap<>();
        for (int i = 0; i < entity.positions().size(); i++) {
            ExecutionResult copy = copies.computeIfAbsent(entity.steps().get(i), step ->
                ExecutionResultImpl.newExecutionResult().data(ResultCopies.forMerge(result.getData())).build());
            results.add(new EntityResult(entity.positions().get(i), copy));
        }
        return results;
    }

    /**
     * Result from a single entity execution in a repeated step.
     * @param context the entity context that was used for this execution
     * @param result the execution result, or null if skipped/failed
     * @param error optional error if the execution failed (e.g., timeout)
     */
    private record EntityResult(Map<String, Object> context, ExecutionResult result, Throwable error) {
        EntityResult(Map<String, Object> context, ExecutionResult result) {
            this(context, result, null);
        }
    }

    /**
     * Holds execution state across steps.
     * Uses concurrent collections since steps may complete in parallel.
     */
    private class ExecutionContext {
        // Use regular HashMap for mergedData since it may contain null values from GraphQL responses
        // (e.g., when a field resolver throws an error, the field value is null).
        // ConcurrentHashMap doesn't allow null values, but we protect access with synchronized merge().
        private final Map<String, Object> mergedData = new CompactMap();
        private final List<GraphQLError> errors = new CopyOnWriteArrayList<>();
        /** The results of the entities looked up so far (or in flight), for steps that need the same entities. */
        private final Map<EntityKey, Sinks.One<ExecutionResult>> entityResults = new ConcurrentHashMap<>();

        /** Whether steps reuse the entities other steps fetch (not in mutations). */
        final boolean reuseEntities;
        /** The operations (compact text, by subgraph) that several steps send: only their entities can be reused. */
        private final Map<String, Set<String>> repeatedOperations;
        /** Where lookups find entities other steps fetched ({@link ExecutionPlan#reuseSources()}). */
        Map<Integer, List<ExecutionPlan.ReuseSource>> reuseSources = Map.of();
        /** The steps whose results are merged. */
        final Set<Integer> finishedSteps = ConcurrentHashMap.newKeySet();

        ExecutionContext() {
            this(true, Map.of());
        }

        ExecutionContext(boolean reuseEntities, Map<String, Set<String>> repeatedOperations) {
            this.reuseEntities = reuseEntities;
            this.repeatedOperations = repeatedOperations;
        }

        /** Whether other steps send this operation (compact text) to the subgraph too. */
        boolean isRepeated(String subgraph, String operationText) {
            Set<String> operations = repeatedOperations.get(subgraph);
            return operations != null && operations.contains(operationText);
        }

        synchronized void merge(StepResult result) {
            if (result.getRootData() != null) {
                deepMerge(mergedData, result.getRootData());
            }
            if (result.getErrors() != null && !result.getErrors().isEmpty()) {
                errors.addAll(result.getErrors());
            }
        }

        Map<String, Object> getMergedData() { return mergedData; }
        List<GraphQLError> getErrors() { return errors; }
    }

    /**
     * Exception thrown during execution.
     */
    public static class ExecutionException extends RuntimeException {
        public ExecutionException(String message) {
            super(message);
        }

        public ExecutionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * GraphQL error for general subgraph execution failures.
     */
    private record SubgraphExecutionError(String subgraphName, String errorMessage) implements GraphQLError {
        @Override
        public String getMessage() {
            return "Subgraph '" + subgraphName + "' execution failed: " + errorMessage;
        }

        @Override
        public List<graphql.language.SourceLocation> getLocations() {
            return null;
        }

        @Override
        public graphql.ErrorClassification getErrorType() {
            return graphql.ErrorClassification.errorClassification("SUBGRAPH_ERROR");
        }

        @Override
        public Map<String, Object> getExtensions() {
            return Map.of(
                "code", "SUBGRAPH_ERROR",
                "subgraph", subgraphName
            );
        }
    }
}
