package dev.feddi.federation.engine.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.feddi.federation.engine.IntrospectionFields;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonTreeReaderTest {

    private static final String JSON = """
        {"data":{"products":[{"upc":"1","price":899,"weight":10.5,"big":12345678901,"huge":123456789012345678901234,
        "inStock":true,"used":false,"note":null,"name":"Table \\"Oak\\" \\u00e4"}]},"errors":[]}
        """;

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
    void reusesOnlyIdenticalQuotedTokensWithinAnInput() throws Exception {
        String json = """
            ["a\\"b","a\\"b","a\\"bc","a","\\u0061","","",{"Aa":"one","BB":"two"},{"__typename":"two"}]""";
        List<?> read = (List<?>) JsonTreeReader.read(json.getBytes(StandardCharsets.UTF_8));
        assertThat(read.get(1)).isSameAs(read.get(0));
        assertThat(read.get(4)).isNotSameAs(read.get(3));
        assertThat(read.get(6)).isSameAs(read.get(5));
        assertThat(((Map<?, ?>) read.get(8)).get("__typename")).isEqualTo("two");
        JsonBuffer out = new JsonBuffer(16);
        out.writeValue(read);
        assertThat(new String(out.toByteArray(), StandardCharsets.UTF_8)).isEqualTo(json);
        assertThat(RawString.decodeAll(read)).isEqualTo(new ObjectMapper().readValue(json, List.class));
    }

    @Test
    void rejectsTruncatedRepeat() {
        assertThatThrownBy(() -> JsonTreeReader.read("[\"longer\",\"lon".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(java.io.IOException.class);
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
