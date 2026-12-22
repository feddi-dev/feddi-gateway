package dev.feddi.federation.engine.executor;

import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import graphql.schema.GraphQLSchema;
import graphql.schema.idl.SchemaGenerator;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Fields that fragments select for some object types only. */
class ResponseWriterTest {

    private static final GraphQLSchema SCHEMA = SchemaGenerator.createdMockedSchema("""
        type Query { items: [Item] }
        union Item = Product | Review
        type Product { id: ID! name: String owner: User }
        type Review { id: ID! body: String owner: Team }
        type User { name: String! }
        type Team { title: String }
        """);

    @Test
    void leavesOutFieldsSelectedForOtherTypes() {
        String json = write("{ items { ... on Product { id name } ... on Review { body } } }", List.of(
            object("__typename", "Review", "id", "r1", "body", "good"),
            object("__typename", "Product", "id", "p1", "name", "Table", "body", "internal")));

        assertThat(json).isEqualTo("{\"data\":{\"items\":[{\"body\":\"good\"},{\"id\":\"p1\",\"name\":\"Table\"}]}}");
    }

    @Test
    void writesFieldsOfObjectsWithoutTypeAsTheyArePresent() {
        String json = write("{ items { ... on Product { id } ... on Review { body } } }", List.of(
            object("id", "p1", "body", "good")));

        assertThat(json).isEqualTo("{\"data\":{\"items\":[{\"id\":\"p1\",\"body\":\"good\"}]}}");
    }

    @Test
    void usesTheFieldTypeOfTheObjectsType() {
        // owner is a User (name non-null) below Product and a Team below Review
        String json = write("""
            { items { ... on Product { owner { name } } ... on Review { owner { title } } } }
            """, List.of(
            object("__typename", "Review", "owner", object("title", "Core", "name", "internal")),
            object("__typename", "Product", "owner", object("name", null, "title", "internal"))));

        assertThat(json)
            .contains("Cannot return null for non-nullable field User.name.")
            .endsWith("\"data\":{\"items\":[{\"owner\":{\"title\":\"Core\"}},{\"owner\":null}]}}");
    }

    @Test
    void nestedListsKeepSeparatorsAndErrorPathsWhenAnItemBubbles() {
        var schema = SchemaGenerator.createdMockedSchema("type Query { rows: [[Int!]] }");
        var operation = Parser.parse("{ rows }").getDefinitionsOfType(OperationDefinition.class).getFirst();
        var shape = ResponseShape.compile(schema, operation);
        for (var rows : List.of(List.of(), List.of(List.of(), List.of(1), List.of(2, 3)))) {
            var output = ResponseWriter.write(shape, Map.of("rows", rows), List.of(), null);
            assertThat(new String(output.json(), StandardCharsets.UTF_8))
                .isEqualTo(rows.isEmpty() ? "{\"data\":{\"rows\":[]}}" : "{\"data\":{\"rows\":[[],[1],[2,3]]}}");
        }
        var rows = List.of(List.of(1), java.util.Arrays.asList(2, null), List.of(3));
        var output = ResponseWriter.write(shape, Map.of("rows", rows), List.of(), null);
        assertThat(new String(output.json(), StandardCharsets.UTF_8))
            .contains("\"path\":[\"rows\",1,1]").endsWith("\"data\":{\"rows\":[[1],null,[3]]}}");
    }

    private static String write(String query, List<Object> items) {
        OperationDefinition operation = Parser.parse(query).getDefinitionsOfType(OperationDefinition.class).get(0);
        ResponseWriter.Output output = ResponseWriter.write(ResponseShape.compile(SCHEMA, operation),
            object("items", items), List.of(), null);
        return new String(output.json(), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> object(Object... keysAndValues) {
        CompactMap map = new CompactMap();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }
}
