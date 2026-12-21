package dev.feddi.federation.engine.executor;

import dev.feddi.federation.engine.IntrospectionFields;
import dev.feddi.federation.engine.parser.FieldSelectionMap.Path;
import dev.feddi.federation.engine.parser.FieldSelectionMap.PathSegment;
import dev.feddi.federation.engine.parser.FieldSelectionMap.SelectedValue;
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
    void initialTypeConditionChecksTheEntityEvenWhenTheFieldExists() throws Exception {
        var lookup = READER.bind(Map.of("key", FieldSelectionMapParser.parseFieldSelectionMap("<Book>.id")));

        assertThat(lookup.variables(Map.of(IntrospectionFields.TYPENAME, "Book", "id", 1), Map.of()))
            .containsEntry("key", 1);
        assertThat(lookup.variables(Map.of(IntrospectionFields.TYPENAME, "Movie", "id", 1), Map.of())).isNull();
        assertThat(lookup.variables(Map.of("id", 1), Map.of())).isNull();
    }

    @Test
    void segmentTypeConditionChecksTheValueAndPreservesNullOnMismatch() {
        // The grammar requires another segment after an infix condition. Construct the single segment directly.
        var selection = new SelectedValue(new Path(new PathSegment("media", "Book")));
        var lookup = READER.bind(Map.of("key", selection));
        var book = Map.of(IntrospectionFields.TYPENAME, "Book");
        var movie = Map.of(IntrospectionFields.TYPENAME, "Movie");

        assertThat(lookup.variables(Map.of("media", book), Map.of())).containsEntry("key", book);
        assertThat(lookup.variables(Map.of("media", movie), Map.of())).containsEntry("key", null);
        assertThat(lookup.variables(Map.of(), Map.of())).isNull();
    }

    @Test
    void nestedFieldReadsTheLeafAndDistinguishesMissingRootFromMissingLeaf() throws Exception {
        var lookup = READER.bind(Map.of("key", FieldSelectionMapParser.parseFieldSelectionMap("dimension.size")));

        assertThat(lookup.variables(Map.of("dimension", Map.of("size", 3)), Map.of())).containsEntry("key", 3);
        assertThat(lookup.variables(Map.of("dimension", Map.of()), Map.of())).containsEntry("key", null);
        assertThat(lookup.variables(Map.of("size", 3), Map.of())).isNull();
    }

    @Test
    void objectAndListSelectionsProjectTheirFieldsAlongsideADirectKey() throws Exception {
        var lookup = READER.bind(Map.of(
            "key", FieldSelectionMapParser.parseFieldSelectionMap("id"),
            "input", FieldSelectionMapParser.parseFieldSelectionMap("{ productId: id }"),
            "codes", FieldSelectionMapParser.parseFieldSelectionMap("parts[code]")));

        var parts = List.of(Map.of("code", "a"), Map.of("code", "b"));
        assertThat(lookup.variables(Map.of("id", 1, "parts", parts), Map.of()))
            .isEqualTo(Map.of("key", 1, "input", Map.of("productId", 1), "codes", List.of("a", "b")));
    }

    @Test
    void emptySelectionExcludesTheEntityButAnEmptyPathSelectsTheWholeEntity() {
        var empty = READER.bind(Map.of("key", SelectedValue.empty()));
        var whole = READER.bind(Map.of("key", new SelectedValue(new Path())));
        Map<String, Object> entity = Map.of("id", 1);

        assertThat(empty.variables(entity, Map.of())).isNull();
        assertThat(whole.variables(entity, Map.of())).containsEntry("key", entity);
    }

    @Test
    void noRequirementsKeepQueryVariables() {
        var lookup = READER.bind(Map.of());
        assertThat(lookup.variables(Map.of(), Map.of())).isEmpty();
        assertThat(lookup.variables(Map.of(), Map.of("a", 1))).containsEntry("a", 1);
    }
}
