package dev.feddi.federation.engine.executor;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Which lookup results positions of other steps can share. */
class ResultCopiesTest {

    @Test
    void sharesLookupObjectsWithLeavesOnly() {
        Map<String, Object> data = Map.of("product", Map.of("name", "Table", "price", 899));
        Map<String, Object> nullLookup = new java.util.HashMap<>();
        nullLookup.put("product", null);

        assertThat(ResultCopies.forMerge(data)).isSameAs(data);
        assertThat(ResultCopies.forMerge(nullLookup)).isSameAs(nullLookup);
    }

    @Test
    void copiesLookupsWithObjectsOrLists() {
        // The merge links the nested objects and lists into the response, where later steps write into them
        Map<String, Object> nested = Map.of("product", Map.of("dimensions", Map.of("size", 1)));
        Map<String, Object> list = Map.of("product", Map.of("reviews", List.of()));
        Map<String, Object> listLookup = Map.of("products", List.of(Map.of("name", "Table")));

        for (Map<String, Object> data : List.of(nested, list, listLookup)) {
            Object copy = ResultCopies.forMerge(data);
            assertThat(copy).isNotSameAs(data).isEqualTo(data);
        }
    }

    @Test
    void sharedLeavesDetachInEitherDirection() {
        var leaf = new CompactMap(3);
        leaf.put("x", 1);
        leaf.put("y", 2);
        var copies = ResultCopies.deepCopy(List.of(leaf, leaf, leaf, leaf, leaf));
        leaf.setValueAt(0, 3);
        copies.get(0).put("z", 4);
        copies.get(1).entrySet().iterator().next().setValue(5);
        copies.get(2).remove("x");
        copies.get(3).clear();
        assertThat(leaf).isEqualTo(Map.of("x", 3, "y", 2));
        assertThat(copies.get(0)).isEqualTo(Map.of("x", 1, "y", 2, "z", 4));
        assertThat(copies.get(1)).isEqualTo(Map.of("x", 5, "y", 2));
        assertThat(copies.get(2)).isEqualTo(Map.of("y", 2));
        assertThat(copies.get(3)).isEmpty();
        assertThat(copies.get(4)).isEqualTo(Map.of("x", 1, "y", 2));
    }

    @Test
    void copiesDataThatIsNoObject() {
        List<Object> list = List.of(Map.of("name", "Table"));

        assertThat(ResultCopies.forMerge(list)).isNotSameAs(list).isEqualTo(list);
        assertThat(ResultCopies.<Object>forMerge(null)).isNull();
    }
}
