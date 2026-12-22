package dev.feddi.federation.engine.executor;

import graphql.language.Field;
import graphql.language.OperationDefinition;
import graphql.language.SelectionSet;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A prediction of a subgraph object's wire order. Only the reader can confirm that the input matches.
 * Fragments, duplicate response keys and selections over budget use the ordinary JSON reader.
 * All limits here affect optimization only. They do not restrict valid queries or responses.
 */
record SubgraphSelection(CompactMap.Layout layout, byte[][] prefixes, @Nullable SubgraphSelection[] children) {
    private static final int MAX_CACHED_OPERATIONS = 1024;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_WIDTH = 64;
    private static final int MAX_FIELDS = 512;

    private static final IdentityCache<OperationDefinition, Optional<SubgraphSelection>> CACHE =
        new IdentityCache<>(MAX_CACHED_OPERATIONS, operation ->
            Optional.ofNullable(new Compiler().compile(operation.getSelectionSet(), 0)));

    static @Nullable SubgraphSelection forOperation(@Nullable OperationDefinition operation) {
        return operation == null ? null : CACHE.get(operation).orElse(null);
    }

    /** Prefixes include the opening brace or comma. A miss consumes no bytes. */
    boolean matches(int index, byte[] input, int offset) {
        byte[] prefix = prefixes[index];
        return prefix.length <= input.length - offset
            && Arrays.equals(input, offset, offset + prefix.length, prefix, 0, prefix.length);
    }

    private static final class Compiler {
        private final Map<List<String>, CompactMap.Layout> layouts = new HashMap<>();
        private int remaining = MAX_FIELDS;

        private @Nullable SubgraphSelection compile(@Nullable SelectionSet set, int depth) {
            if (set == null || depth >= MAX_DEPTH) {
                return null;
            }
            int count = set.getSelections().size();
            if (count == 0 || count > MAX_WIDTH || count > remaining) {
                return null;
            }
            remaining -= count;
            String[] keys = new String[count];
            byte[][] prefixes = new byte[count][];
            SubgraphSelection[] children = new SubgraphSelection[count];
            var seen = new HashSet<String>();
            for (int i = 0; i < count; i++) {
                if (!(set.getSelections().get(i) instanceof Field field)) {
                    return null;
                }
                String key = field.getResultKey();
                if (key.length() > CompactMap.Layout.MAX_KEY_LENGTH || !seen.add(key)) {
                    return null;
                }
                keys[i] = key.intern();
                prefixes[i] = ((i == 0 ? "{\"" : ",\"") + key + "\":").getBytes(StandardCharsets.UTF_8);
                children[i] = compile(field.getSelectionSet(), depth + 1);
            }
            // Aliases can share positions despite having different child selections.
            var layout = layouts.computeIfAbsent(Arrays.asList(keys), ignored -> new CompactMap.Layout(keys));
            return new SubgraphSelection(layout, prefixes, children);
        }
    }
}
