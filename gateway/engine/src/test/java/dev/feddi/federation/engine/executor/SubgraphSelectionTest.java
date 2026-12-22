package dev.feddi.federation.engine.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;
import graphql.schema.idl.SchemaGenerator;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubgraphSelectionTest {

    @Test
    void partiallyMatchedMapsCanBeMergedAndRemovedWithoutChangingThePlan() throws Exception {
        var operation = operation("{ a b c }");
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
        var operation = operation("{ rows { label: name id } }");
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
            .isInstanceOf(IOException.class);
    }

    @Test
    void verifiedSelectionsUsePositionsThroughMergeAndSerialization() throws Exception {
        var ids = operation("{ items { id } }");
        var names = operation("{ name }");
        var schema = SchemaGenerator.createdMockedSchema(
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
        var schema = SchemaGenerator.createdMockedSchema(
            "type Query { items: [Item] } type Item { id: Int price: Int stock: Int }");
        var shape = ResponseShape.compile(schema, operation("{ items { stock price id } }"));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = IntStream.range(0, 64).mapToObj(id -> pool.submit(() -> {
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
            assertThatThrownBy(() -> data(op, bad)).isInstanceOf(IOException.class);
        }
    }

    @Test
    void unsupportedAndWideSelectionsUseTheOrdinaryReader() throws Exception {
        String wide = IntStream.range(0, 65).mapToObj(i -> "f" + i).collect(Collectors.joining(" "));
        for (String query : List.of("id id", "... on Product { id }", "x".repeat(129), wide)) {
            var op = operation("{ " + query + " }");
            assertThat(SubgraphSelection.forOperation(op)).isNull();
            assertThat(data(op, "{\"id\":1}")).containsEntry("id", 1);
        }
    }

    @Test
    void depthAndFieldBudgetsDoNotLimitTheResponse() throws Exception {
        String query = "{ " + "item { ".repeat(70) + "id" + " }".repeat(71);
        String json = "{\"item\":".repeat(70) + "{\"id\":5}" + "}".repeat(70);
        assertThat(data(operation(query), json)).isEqualTo(new ObjectMapper().readValue(json, Map.class));

        String fields = IntStream.range(0, 64).mapToObj(i -> "v" + i).collect(Collectors.joining(" "));
        String groups = IntStream.range(0, 9).mapToObj(i -> "g" + i + " { " + fields + " }")
            .collect(Collectors.joining(" "));
        var large = operation("{ " + groups + " }");
        assertThat(SubgraphSelection.forOperation(large).children()[8]).isNull();
        assertThat(data(large, "{\"g8\":{\"v0\":7}}")).containsEntry("g8", Map.of("v0", 7));
    }

    @Test
    void largeOrOverlappingSuffixesFallBackWithoutLosingOrDuplicatingEntries() throws Exception {
        var op = operation("{ id }");
        for (int count : List.of(0, 8, 32)) {
            var target = data(op, "{\"id\":1}");
            var fields = new CompactMap();
            for (int i = 0; i < count; i++) {
                fields.put("f" + i, i);
            }
            Executor.deepMerge(target, fields);
            assertThat(target).hasSize(count + 1).containsEntry("id", 1).containsAllEntriesOf(fields);
        }
        var longKey = "x".repeat(129);
        var row = data(operation("{ price }"), "{\"price\":5}");
        var source = new CompactMap();
        source.put(longKey, 3);
        Executor.deepMerge(row, source);
        assertThat(row.layout()).isNull();
        assertThat(row).containsEntry(longKey, 3);
    }

    @Test
    void cachedAndUncachedReadersAgreeAtEveryTruncation() {
        var op = operation("{ a b { c d } }");
        String json = "{\"data\":{\"a\":1,\"b\":[{\"c\":true,\"d\":\"text\"}]}}";
        for (int i = 0; i < json.length(); i++) {
            byte[] bytes = json.substring(0, i).getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> JsonTreeReader.read(bytes, op)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> JsonTreeReader.read(bytes)).isInstanceOf(IOException.class);
        }
    }

    @Test
    void indexedRowsKeepTheirValuesAcrossPageBoundariesAndMutations() throws Exception {
        var op = operation("{ items { id text } next }");
        String items = IntStream.range(0, 180)
            .mapToObj(i -> "{\"id\":" + i + ",\"text\":\"v" + i + "\"}")
            .collect(Collectors.joining(","));
        var root = data(op, "{\"items\":[" + items + "],\"next\":\"after\"}");
        var rows = (List<?>) root.get("items");
        assertThat(root.get("next")).hasToString("after");
        for (int i = 0; i < rows.size(); i++) {
            var row = (CompactMap) rows.get(i);
            assertThat(row.get("id")).isEqualTo(i);
            assertThat(row.get("text")).hasToString("v" + i);
            assertThat(row.hashCode()).isEqualTo(new CompactMap(row).hashCode());
            if (i % 3 == 0) {
                row.entrySet().iterator().next().setValue(-i);
                assertThat(row.put("text", "changed")).hasToString("v" + i);
            } else if (i % 3 == 1) {
                row.remove("id");
                row.put("more", i);
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            var row = (CompactMap) rows.get(i);
            assertThat(row.get("text")).hasToString(i % 3 == 0 ? "changed" : "v" + i);
            if (i % 3 == 1) {
                assertThat(row).doesNotContainKey("id").containsEntry("more", i);
            } else {
                assertThat(row.get("id")).isEqualTo(i % 3 == 0 ? -i : i);
            }
        }
    }

    @Test
    void writesUntouchedStringsFromTheirExactInputSliceThenHonorsUpdates() throws Exception {
        var op = operation("{ label other }");
        var shape = ResponseShape.compile(SchemaGenerator.createdMockedSchema(
            "type Query { label: String! other: String }"), op);
        String fields = "{\"label\":\"a\\\"b\\u0041☃\",\"other\":null}";
        var object = data(op, fields);
        var out = ResponseWriter.write(shape, object, List.of(), null);
        assertThat(new String(out.json(), StandardCharsets.UTF_8)).isEqualTo("{\"data\":" + fields + "}");
        assertThat(object.get("label")).hasToString("a\"bA☃");
        object.setValueAt(0, null);
        assertThat(new String(ResponseWriter.write(shape, object, List.of(), null).json(), StandardCharsets.UTF_8))
            .contains("Cannot return null for non-nullable field Query.label.");
    }

    @Test
    void bulkMergeCanCopyFromAnIndexedRowInAnotherDocument() throws Exception {
        var a = data(operation("{ a }"), "{\"a\":\"first\"}");
        var b = data(operation("{ b }"), "{\"b\":\"second\"}");
        Executor.deepMerge(a, b);
        b.clear();
        assertThat(RawString.decodeAll(a)).isEqualTo(Map.of("a", "first", "b", "second"));
    }

    @Test
    void repeatedMergesPreserveIndexedFieldsAndAllowChangesInBothRanges() throws Exception {
        var a = data(operation("{ a }"), "{\"a\":\"first\"}");
        var b = data(operation("{ b }"), "{\"b\":\"second\"}");
        var c = new CompactMap();
        c.put("c", 3);
        assertThat(a.appendSelection(b)).isTrue();
        assertThat(a.appendSelection(c)).isTrue();
        assertThat(a.writeIndexedString(0, new JsonBuffer(32))).isTrue();
        assertThat(a.writeIndexedString(1, new JsonBuffer(32))).isFalse();
        var target = data(operation("{ x }"), "{\"x\":true}");
        assertThat(target.appendSelection(a)).isTrue();
        a.put("a", null);
        a.put("b", "changed");
        assertThat(a.writeIndexedString(0, new JsonBuffer(32))).isFalse();
        assertThat(a).containsEntry("a", null).containsEntry("b", "changed");
        a.remove("a");
        assertThat(a.keySet()).containsExactly("b", "c");
        assertThat(a).containsEntry("b", "changed").containsEntry("c", 3);
        assertThat(RawString.decodeAll(target)).isEqualTo(Map.of("x", true, "a", "first", "b", "second", "c", 3));
    }

    private static OperationDefinition operation(String query) {
        return Parser.parse(query).getDefinitionsOfType(OperationDefinition.class).getFirst();
    }

    private static CompactMap data(OperationDefinition operation, String fields) throws IOException {
        byte[] json = ("{\"data\":" + fields + "}").getBytes(StandardCharsets.UTF_8);
        return (CompactMap) ((Map<?, ?>) JsonTreeReader.read(json, operation)).get("data");
    }
}
