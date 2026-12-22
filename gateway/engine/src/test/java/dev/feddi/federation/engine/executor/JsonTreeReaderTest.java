package dev.feddi.federation.engine.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.feddi.federation.engine.IntrospectionFields;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonTreeReaderTest {

    private static final String JSON = """
        {"data":{"products":[{"upc":"1","price":899,"weight":10.5,"big":12345678901,"huge":123456789012345678901234,
        "inStock":true,"used":false,"note":null,"name":"Table \\"Oak\\" \\u00e4"}]},"errors":[]}
        """;

    @Test
    void partiallyMatchedMapsCanBeMergedAndRemovedWithoutChangingThePlan() throws Exception {
        var operation = Parser.parse("{ a b c }").getDefinitionsOfType(OperationDefinition.class).getFirst();
        byte[] bytes = "{\"data\":{\"a\":1,\"b\":null}}".getBytes(StandardCharsets.UTF_8);
        var first = (CompactMap) ((Map<?, ?>) JsonTreeReader.read(bytes, operation)).get("data");
        var other = (CompactMap) ((Map<?, ?>) JsonTreeReader.read(bytes, operation)).get("data");
        assertThat(first.containsKey("c")).isFalse();
        first.put("extra", 3);
        first.remove("a");
        other.put("c", 4);
        other.put("extra", 5);
        first.clear();
        assertThat(other.keySet()).containsExactly("a", "b", "c", "extra");
        var next = (CompactMap) ((Map<?, ?>) JsonTreeReader.read(bytes, operation)).get("data");
        assertThat(next.keySet()).containsExactly("a", "b");
        assertThat(next.get("a")).isEqualTo(1);
    }

    @Test
    void predictedFieldsRespectWireOrderEscapesAndUnexpectedData() throws Exception {
        var operation = Parser.parse("{ rows { label: name id } }")
            .getDefinitionsOfType(OperationDefinition.class).getFirst();
        for (String input : List.of(
            "{\"data\":{\"rows\":[{\"label\":\"a\",\"id\":1},{\"id\":2,\"label\":\"b\"}]}}",
            "{\"data\":{\"rows\":[{\"label\": null},{\"label\" :\"x\",\"other\":3}]},\"errors\":[]}",
            "{\"errors\":[{\"message\":\"err\"}],\"data\":null}",
            "{\"data\":{\"rows\":[{\"la\\u0062el\":\"c\",\"id\":4}]}}")) {
            byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
            assertThat(RawString.decodeAll(JsonTreeReader.read(bytes, operation)))
                .isEqualTo(new ObjectMapper().readValue(bytes, Map.class));
        }
        assertThatThrownBy(() -> JsonTreeReader.read("{\"data\":{\"rows\"".getBytes(StandardCharsets.UTF_8), operation))
            .isInstanceOf(java.io.IOException.class);
    }

    @Test
    void verifiedSelectionsUsePositionsThroughMergeAndSerialization() throws Exception {
        var ids = operation("{ items { id } }");
        var names = operation("{ name }");
        var schema = graphql.schema.idl.SchemaGenerator.createdMockedSchema(
            "type Query { items: [Item] } type Item { id: Int name: String hidden: Int }");
        ResponseShape shape = ResponseShape.compile(schema, operation("{ items { name id hidden } }"));
        var data = data(ids, "{\"items\":[{\"id\":1},{\"id\":2},{\"id\":3}]}");
        var items = (List<?>) data.get("items");
        var first = (CompactMap) items.get(0);
        var second = (CompactMap) items.get(1);
        var third = (CompactMap) items.get(2);
        assertThat(first.layout()).isNotNull().isSameAs(second.layout());
        Executor.deepMerge(first, data(names, "{\"name\":\"one\"}"));
        Executor.deepMerge(second, data(names, "{\"name\":\"two\"}"));
        assertThat(first.layout()).isNotNull().isSameAs(second.layout());
        assertThat(first.keySet()).containsExactly("id", "name");
        assertThat(third.keySet()).containsExactly("id");
        var out = ResponseWriter.write(shape, data, List.of(), null);
        assertThat(new String(out.json(), StandardCharsets.UTF_8))
            .isEqualTo("{\"data\":{\"items\":[{\"name\":\"one\",\"id\":1},{\"name\":\"two\",\"id\":2},{\"id\":3}]}}");
        first.remove("id");
        second.put("hidden", 7);
        third.clear();
        out = ResponseWriter.write(shape, data, List.of(), null);
        assertThat(new String(out.json(), StandardCharsets.UTF_8))
            .isEqualTo("{\"data\":{\"items\":[{\"name\":\"one\"},{\"name\":\"two\",\"id\":2,\"hidden\":7},{}]}}");
    }

    @Test
    void aliasRowsShareKeysButCheckTheOrderOfEachCopiedSuffix() throws Exception {
        var op = operation("{ a: item { id } b: item { id } c: item { id } }");
        var data = data(op, "{\"a\":{\"id\":1},\"b\":{\"id\":2},\"c\":{\"id\":3}}");
        var a = (CompactMap) data.get("a");
        var b = (CompactMap) data.get("b");
        var c = (CompactMap) data.get("c");
        assertThat(a.layout()).isNotNull().isSameAs(b.layout()).isSameAs(c.layout());
        CompactMap source = new CompactMap();
        source.put("price", 2);
        source.put("stock", null);
        Executor.deepMerge(a, source);
        source.put("price", 3);
        Executor.deepMerge(b, source);
        assertThat(a.layout()).isNotNull().isSameAs(b.layout());
        source.clear();
        source.put("stock", 1);
        source.put("price", 4);
        Executor.deepMerge(c, source);
        assertThat(a).containsEntry("price", 2).containsEntry("stock", null);
        assertThat(b).containsEntry("price", 3);
        assertThat(c.keySet()).containsExactly("id", "stock", "price");
        assertThat(c).containsEntry("price", 4).containsEntry("stock", 1);
        assertThat(c.layout()).isNull();
    }

    @Test
    void overlappingSelectionsStillDeepMergeAndKeepExistingNonNullFields() throws Exception {
        var target = data(operation("{ item { id } label }"), "{\"item\":{\"id\":1},\"label\":\"a\"}");
        var source = data(operation("{ item { price } label }"), "{\"item\":{\"price\":5},\"label\":null}");
        Executor.deepMerge(target, source);
        assertThat(target.get("item")).isEqualTo(Map.of("id", 1, "price", 5));
        assertThat(target.get("label")).hasToString("a");
    }

    @Test
    void concurrentMergesAndProjectionsDoNotShareValuesOrAssumeTheSameMergeOrder() throws Exception {
        var op = operation("{ items { id } }");
        var schema = graphql.schema.idl.SchemaGenerator.createdMockedSchema(
            "type Query { items: [Item] } type Item { id: Int price: Int stock: Int }");
        var shape = ResponseShape.compile(schema, operation("{ items { stock price id } }"));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = java.util.stream.IntStream.range(0, 64).mapToObj(id -> pool.submit(() -> {
                var row = data(op, "{\"items\":[{\"id\":" + id + "}]}");
                var item = (CompactMap) ((List<?>) row.get("items")).getFirst();
                CompactMap fields = new CompactMap();
                fields.put(id % 2 == 0 ? "stock" : "price", id + 1);
                fields.put(id % 2 == 0 ? "price" : "stock", id + 2);
                Executor.deepMerge(item, fields);
                var out = ResponseWriter.write(shape, row, List.of(), null);
                String expected = "{\"data\":{\"items\":[{\"stock\":" + (id + 1 + id % 2)
                    + ",\"price\":" + (id + 2 - id % 2) + ",\"id\":" + id + "}]}}";
                assertThat(new String(out.json(), StandardCharsets.UTF_8)).isEqualTo(expected);
                return id;
            })).toList();
            for (var task : tasks) {
                task.get();
            }
        }
    }

    @Test
    void readsBatchesAndFallsBackAfterVerifiedFields() throws Exception {
        var op = operation("{ a b }");
        String lines = """
            {"variableIndex":1,"data":{"a":1,"b":2}}
            {"data":{"a":1, "extra":3,"b":null},"variableIndex":0}
            """;
        var results = JsonTreeReader.readSequence(lines.getBytes(StandardCharsets.UTF_8), op);
        assertThat(((CompactMap) ((Map<?, ?>) results.getFirst()).get("data")).layout()).isNotNull();
        String array = "[" + lines.strip().replace("\n", ",") + "]";
        assertThat(JsonTreeReader.read(array.getBytes(StandardCharsets.UTF_8), op)).isEqualTo(results);
        for (String bad : List.of("{\"a\":1, }", "{\"a\":1 \"b\":2}", "{\"a\":1,\"b\":2,}", "{\"a\":1,")) {
            assertThatThrownBy(() -> data(op, bad)).isInstanceOf(java.io.IOException.class);
        }
    }

    private static OperationDefinition operation(String query) {
        return Parser.parse(query).getDefinitionsOfType(OperationDefinition.class).getFirst();
    }

    private static CompactMap data(OperationDefinition operation, String fields) throws java.io.IOException {
        byte[] json = ("{\"data\":" + fields + "}").getBytes(StandardCharsets.UTF_8);
        return (CompactMap) ((Map<?, ?>) JsonTreeReader.read(json, operation)).get("data");
    }

    @Test
    void readsLikeJackson() throws Exception {
        Object read = JsonTreeReader.read(JSON.getBytes(StandardCharsets.UTF_8));

        assertThat(read).isInstanceOf(CompactMap.class);
        assertThat(RawString.decodeAll(read)).isEqualTo(new ObjectMapper().readValue(JSON, Map.class));
    }

    @Test
    void readsJsonLines() throws Exception {
        List<Object> lines = JsonTreeReader.readSequence("{\"a\":1}\n{\"a\":2}\r\n".getBytes(StandardCharsets.UTF_8));

        assertThat(lines).containsExactly(Map.of("a", 1), Map.of("a", 2));
    }

    @Test
    void keepsStringsAsTheirJsonTextExceptTypeNames() throws Exception {
        byte[] json = ("{\"" + IntrospectionFields.TYPENAME + "\":\"Product\",\"name\":\"a \\\"b\\\"\"}")
            .getBytes(StandardCharsets.UTF_8);
        Map<?, ?> object = (Map<?, ?>) JsonTreeReader.read(json);

        assertThat(object.get(IntrospectionFields.TYPENAME)).isEqualTo("Product");
        assertThat(object.get("name")).isInstanceOf(RawString.class).hasToString("a \"b\"");
        JsonBuffer buffer = new JsonBuffer(16);
        buffer.writeValue(object);
        assertThat(new String(buffer.toByteArray(), StandardCharsets.UTF_8)).isEqualTo(new String(json, StandardCharsets.UTF_8));
    }

    @Test
    void rawStringsAreEqualByValue() throws Exception {
        Object plain = ((Map<?, ?>) JsonTreeReader.read("{\"a\":\"\u00e4\"}".getBytes(StandardCharsets.UTF_8))).get("a");
        Object escaped = ((Map<?, ?>) JsonTreeReader.read("{\"a\":\"ä\"}".getBytes(StandardCharsets.UTF_8))).get("a");

        assertThat(plain).isEqualTo(escaped).hasSameHashCodeAs(escaped).hasToString("ä");
        for (String value : List.of("", "upc-1", "a\\\"b", "ä")) {
            String json = new ObjectMapper().writeValueAsString(List.of(value));
            Object raw = ((List<?>) JsonTreeReader.read(json.getBytes(StandardCharsets.UTF_8))).get(0);
            assertThat(raw.hashCode()).as(value).isEqualTo(value.hashCode());
        }
    }

    @Test
    void rawStringHashesAreTheDecodedStringsAlsoAfterDecoding() throws Exception {
        for (String value : List.of("upc-1", "a\\\"b", "ä")) {
            String json = new ObjectMapper().writeValueAsString(List.of(value));
            Object raw = ((List<?>) JsonTreeReader.read(json.getBytes(StandardCharsets.UTF_8))).get(0);
            // Decoded before the hash is computed, then hashed again from the cache
            assertThat(raw).hasToString(value);
            assertThat(raw.hashCode()).as(value).isEqualTo(value.hashCode()).isEqualTo(raw.hashCode());
        }
    }

    @Test
    void readsStringsAcrossVectorBoundaries() throws Exception {
        ObjectMapper jackson = new ObjectMapper();
        for (int offset = 0; offset <= 80; offset++) {
            String prefix = "x".repeat(offset);
            for (String special : List.of("", "\\\"", "\\\\", "\\n", "ä€🦊", "\\u0041")) {
                String json = "[\"" + prefix + special + "y".repeat(80) + "\",\"" + "z".repeat(offset) + "\"]";
                Object read = RawString.decodeAll(JsonTreeReader.read(json.getBytes(StandardCharsets.UTF_8)));
                assertThat(read).as(json).isEqualTo(jackson.readValue(json, List.class));
            }
        }
    }

    @Test
    void rejectsTruncatedStringsAcrossVectorBoundaries() {
        for (int offset = 0; offset <= 80; offset++) {
            for (String suffix : List.of("", "\\", "\\\"")) {
                String json = "\"" + "x".repeat(offset) + suffix;
                assertThatThrownBy(() -> JsonTreeReader.read(json.getBytes(StandardCharsets.UTF_8)))
                    .as(json).isInstanceOf(java.io.IOException.class);
            }
        }
    }

    @Test
    void rejectsControlCharactersInStrings() {
        for (int offset = 0; offset <= 80; offset++) {
            String json = "\"" + "x".repeat(offset) + "\t" + "y".repeat(80) + "\"";
            assertThatThrownBy(() -> JsonTreeReader.read(json.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Control character in string at " + (offset + 1));
        }
    }

    @Test
    void readsUpToTheNestingLimit() throws Exception {
        int limit = JsonTreeReader.MAX_DEPTH;
        String nested = "[".repeat(limit / 2) + "{\"a\":".repeat(limit / 2) + "1" + "}".repeat(limit / 2)
            + "]".repeat(limit / 2);
        assertThat(JsonTreeReader.read(nested.getBytes(StandardCharsets.UTF_8))).isInstanceOf(List.class);

        String deeper = "[".repeat(limit + 1) + "]".repeat(limit + 1);
        assertThatThrownBy(() -> JsonTreeReader.read(deeper.getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(java.io.IOException.class)
            .hasMessageContaining("nested deeper than " + limit);
        // Far deeper than the stack would allow
        String deepest = "{\"a\":".repeat(100_000);
        assertThatThrownBy(() -> JsonTreeReader.read(deepest.getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(java.io.IOException.class);
    }

    @Test
    void readsNumbersUpToTheLengthLimit() throws Exception {
        int limit = JsonTreeReader.MAX_NUMBER_LENGTH;
        assertThat(JsonTreeReader.read(("1".repeat(limit)).getBytes(StandardCharsets.UTF_8)))
            .isEqualTo(new java.math.BigInteger("1".repeat(limit)));

        for (String number : List.of("1".repeat(limit + 1), "1." + "1".repeat(limit))) {
            assertThatThrownBy(() -> JsonTreeReader.read(number.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("longer than " + limit);
        }
    }

    @Test
    void rejectsInvalidJson() {
        assertThatThrownBy(() -> JsonTreeReader.read("{\"a\":".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> JsonTreeReader.read("{} {}".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(java.io.IOException.class);
    }
}
