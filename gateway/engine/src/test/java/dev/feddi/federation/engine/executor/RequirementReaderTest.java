package dev.feddi.federation.engine.executor;

import dev.feddi.federation.engine.parser.FieldSelectionMapParser;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Which entities can provide a lookup's requirements, including plain keys and alternatives. */
class RequirementReaderTest {

    private static final RequirementReader READER = new RequirementReader(Map.of());

    private static final List<Map<String, Object>> CONTEXTS = List.of(
        Map.of("id", "1"),
        Map.of("sku", "2"),
        Map.of("name", "3"),
        Map.of("dimension", Map.of("size", 1)));

    @Test
    void keepsContextsWithOneOfTheAlternatives() throws Exception {
        var requirements = Map.of("key", FieldSelectionMapParser.parseFieldSelectionMap("id | sku"));

        var lookup = READER.bind(requirements);
        assertThat(lookup.variables(CONTEXTS.get(0), Map.of())).containsEntry("key", "1");
        assertThat(lookup.variables(CONTEXTS.get(1), Map.of())).containsEntry("key", "2");
        assertThat(lookup.variables(CONTEXTS.get(2), Map.of())).isNull();
    }

    @Test
    void keepsContextsWithEveryRequirement() throws Exception {
        var lookup = READER.bind(Map.of(
            "key", FieldSelectionMapParser.parseFieldSelectionMap("id | sku"),
            "size", FieldSelectionMapParser.parseFieldSelectionMap("dimension.size | name")));
        for (var context : CONTEXTS) {
            assertThat(lookup.variables(context, Map.of())).isNull();
        }
        assertThat(lookup.variables(Map.of("id", "1", "name", "n"), Map.of()))
            .isEqualTo(Map.of("key", "1", "size", "n"));
    }

    @Test
    void directFieldsDistinguishNullFromMissingAndOverrideQueryVariables() throws Exception {
        var lookup = READER.bind(Map.of("key", FieldSelectionMapParser.parseFieldSelectionMap("id")));
        Map<String, Object> query = Map.of("key", "outer", "keep", 2);
        Map<String, Object> context = new HashMap<>();
        assertThat(lookup.variables(context, query)).isNull();
        context.put("id", null);
        assertThat(lookup.variables(context, Map.of())).containsEntry("key", null);
        assertThat(lookup.variables(context, query)).containsEntry("key", null).containsEntry("keep", 2);
        context.put("id", "inner");
        assertThat(lookup.variables(context, query)).isEqualTo(Map.of("key", "inner", "keep", 2));
        assertThat(query).containsEntry("key", "outer");
    }

    @Test
    void noRequirementsKeepQueryVariables() {
        var lookup = READER.bind(Map.of());
        assertThat(lookup.variables(Map.of(), Map.of())).isEmpty();
        assertThat(lookup.variables(Map.of(), Map.of("a", 1))).containsEntry("a", 1);
    }
}
