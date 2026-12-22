package dev.feddi.federation.engine.executor;

import dev.feddi.federation.engine.planner.ExecutionStep;
import graphql.language.OperationDefinition;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SharedTargetsTest {
    private static final ExecutionStep FIRST = lookup(2, "items", Set.of("Book"));
    private static final ExecutionStep SECOND = lookup(1000, "items", Set.of("Book"));
    private static final Executor.TargetPaths PATHS = Executor.TargetPaths.compile(List.of(FIRST, SECOND), false);

    @Test
    void sharesMembershipButReadsCurrentFieldsAndPreservesOrderAndDuplicates() {
        var targets = new Executor.Targets(PATHS);
        Map<String, Object> book = new CompactMap();
        book.put("__typename", "Book");
        Map<String, Object> other = Map.of("id", 2);
        Map<String, Object> root = Map.of("items", List.of(book, Map.of("__typename", "Film"), other, book));
        var first = targets.select(FIRST, root);
        var fields = new CompactMap();
        fields.put("price", 42);
        targets.beforeMerge(Map.of("byId", fields));
        Executor.deepMerge(book, fields);

        var second = targets.select(SECOND, root);
        assertThat(second).isSameAs(first).containsExactly(book, other, book);
        assertThat(second.getFirst()).isSameAs(book).containsEntry("price", 42);
        assertThat(new Executor.Targets(PATHS).select(SECOND, Map.of())).isEmpty();
    }

    @Test
    void respectsFiltersAndAliasesAndDisablesSharingForMutations() {
        var steps = List.of(FIRST, SECOND, lookup(3, "items", Set.of("Film")),
            lookup(4, "alias", Set.of("Book")), lookup(5, "items", Set.of("Book"))
                .withEntityPathTypes(Map.of(1, Set.of("Book"))));
        assertThat(Executor.TargetPaths.compile(steps, false).slots()).containsOnlyKeys(2, 1000);
        assertThat(Executor.TargetPaths.compile(steps, true).slots()).isEmpty();
    }

    @Test
    void invalidatesEvenEmptySelectionsAfterAPathOrTypeChange() {
        var targets = new Executor.Targets(PATHS);
        Map<String, Object> root = new HashMap<>();
        assertThat(targets.select(FIRST, root)).isEmpty();
        Map<String, Object> item = new HashMap<>(Map.of("__typename", "Film"));
        targets.beforeMerge(Map.of("lookup", Map.of("items", List.of(item))));
        root.put("items", List.of(item));
        var filtered = targets.select(SECOND, root);
        assertThat(filtered).isEmpty();
        targets.beforeMerge(Map.of("lookup", Map.of("__typename", "Book")));
        item.put("__typename", "Book");
        assertThat(targets.select(FIRST, root)).containsExactly(item);

        targets.beforeMerge(Map.of("lookup", Map.of("items", "replacement")));
        root.put("items", "replacement");
        assertThat(targets.select(SECOND, root)).isEmpty();
    }

    @Test
    void invalidatesOnNestedMergesAndRootReplacement() {
        var targets = new Executor.Targets(PATHS);
        Map<String, Object> root = Map.of("items", List.of(Map.of("id", 1)));
        var initial = targets.select(FIRST, root);
        targets.beforeMerge(Map.of("lookup", Map.of("other", Map.of("id", 1))));
        assertThat(targets.select(SECOND, root)).isNotSameAs(initial);
        targets.invalidate();
        assertThat(targets.select(FIRST, Map.of())).isEmpty();
    }

    private static ExecutionStep lookup(int id, String field, Set<String> types) {
        return new ExecutionStep(id, "subgraph", OperationDefinition.newOperationDefinition().build(),
            List.of(1), List.of(), Map.of(), true, Set.of(), Set.of(), List.of(field), types, Map.of(), Map.of());
    }
}
