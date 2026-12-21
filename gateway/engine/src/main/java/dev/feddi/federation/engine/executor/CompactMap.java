package dev.feddi.federation.engine.executor;

import org.jspecify.annotations.Nullable;

import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * An insertion-ordered map of string keys for response objects: three inline pairs and an overflow array, looked up by a scan
 * that compares references and hash codes before {@code equals}. GraphQL objects have few fields and their keys come
 * from interned field names, so this is faster and much smaller than a {@code LinkedHashMap}. Null keys are not
 * supported; null values are.
 */
public final class CompactMap extends AbstractMap<String, @Nullable Object> {

    private static final int INLINE = 3;
    private static final Object[] EMPTY = {};
    private String firstKey;
    private String secondKey;
    private String thirdKey;
    private @Nullable Object firstValue;
    private @Nullable Object secondValue;
    private @Nullable Object thirdValue;
    private @Nullable Object[] overflow;
    private int size;

    public CompactMap() {
        this(INLINE);
    }

    public CompactMap(int capacity) {
        overflow = capacity <= INLINE ? EMPTY : new Object[Math.multiplyExact(2, capacity - INLINE)];
    }

    private String keyAt(int index) {
        return switch (index) {
            case 0 -> firstKey;
            case 1 -> secondKey;
            case 2 -> thirdKey;
            default -> (String) overflow[2 * (index - INLINE)];
        };
    }

    private void setKeyAt(int index, String key) {
        switch (index) {
            case 0 -> firstKey = key;
            case 1 -> secondKey = key;
            case 2 -> thirdKey = key;
            default -> overflow[2 * (index - INLINE)] = key;
        }
    }

    /** A copy of a map, in its iteration order. */
    public CompactMap(Map<String, ?> source) {
        this(source.size());
        source.forEach(this::put);
    }

    private int indexOf(@Nullable Object key) {
        if (!(key instanceof String string)) {
            return -1;
        }
        int hash = string.hashCode();
        for (int i = 0; i < size; i++) {
            String candidate = keyAt(i);
            if (candidate == string || candidate.hashCode() == hash && candidate.equals(string)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The index of a key, trying the position {@code hint} first: objects usually hold their fields in the order in
     * which a writer asks for them. -1 if the map has no such key.
     */
    int indexOf(String key, int hint) {
        if (hint < size && keyAt(hint) == key) {
            return hint;
        }
        return indexOf(key);
    }

    /** The value at an index found with {@link #indexOf(String, int)}. */
    @Nullable Object valueAt(int index) {
        return switch (index) {
            case 0 -> firstValue;
            case 1 -> secondValue;
            case 2 -> thirdValue;
            default -> overflow[2 * (index - INLINE) + 1];
        };
    }

    /** Replaces the value at an index found with {@link #indexOf(String, int)}. */
    void setValueAt(int index, @Nullable Object value) {
        switch (index) {
            case 0 -> firstValue = value;
            case 1 -> secondValue = value;
            case 2 -> thirdValue = value;
            default -> overflow[2 * (index - INLINE) + 1] = value;
        }
    }

    /**
     * Adds an entry without looking for an existing one with the key: for building a map whose keys are known to be
     * distinct, such as a parsed JSON object.
     */
    void append(String key, @Nullable Object value) {
        if (2 * (size - INLINE) == overflow.length) {
            overflow = Arrays.copyOf(overflow, Math.max(8, Math.multiplyExact(2, overflow.length)));
        }
        setKeyAt(size, key);
        setValueAt(size, value);
        size++;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean containsKey(@Nullable Object key) {
        return indexOf(key) >= 0;
    }

    @Override
    public @Nullable Object get(@Nullable Object key) {
        int index = indexOf(key);
        return index < 0 ? null : valueAt(index);
    }

    @Override
    public @Nullable Object put(String key, @Nullable Object value) {
        int index = indexOf(key);
        if (index >= 0) {
            Object previous = valueAt(index);
            setValueAt(index, value);
            return previous;
        }
        Objects.requireNonNull(key, "map keys cannot be null");
        append(key, value);
        return null;
    }

    @Override
    public @Nullable Object remove(@Nullable Object key) {
        int index = indexOf(key);
        if (index < 0) {
            return null;
        }
        Object previous = valueAt(index);
        removeAt(index);
        return previous;
    }

    private void removeAt(int index) {
        for (int i = index + 1; i < size; i++) {
            setKeyAt(i - 1, keyAt(i));
            setValueAt(i - 1, valueAt(i));
        }
        size--;
        setKeyAt(size, null);
        setValueAt(size, null);
    }

    @Override
    public void clear() {
        while (size > 0) {
            removeAt(size - 1);
        }
    }

    @Override
    public void forEach(BiConsumer<? super String, ? super @Nullable Object> action) {
        for (int i = 0; i < size; i++) {
            action.accept(keyAt(i), valueAt(i));
        }
    }

    @Override
    public int hashCode() {
        int hash = 0;
        for (int i = 0; i < size; i++) {
            hash += keyAt(i).hashCode() ^ Objects.hashCode(valueAt(i));
        }
        return hash;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if (!(other instanceof Map<?, ?> map) || map.size() != size) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            Object value = valueAt(i);
            Object otherValue = map.get(keyAt(i));
            if (!Objects.equals(value, otherValue) || otherValue == null && !map.containsKey(keyAt(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Collection<@Nullable Object> values() {
        return new AbstractCollection<>() {
            @Override
            public Iterator<@Nullable Object> iterator() {
                return new Iterator<>() {
                    private int next;

                    @Override
                    public boolean hasNext() {
                        return next < size;
                    }

                    @Override
                    public @Nullable Object next() {
                        if (next >= size) {
                            throw new NoSuchElementException();
                        }
                        return valueAt(next++);
                    }
                };
            }

            @Override
            public int size() {
                return size;
            }
        };
    }

    @Override
    public Set<Entry<String, @Nullable Object>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<String, @Nullable Object>> iterator() {
                return new EntryIterator();
            }

            @Override
            public int size() {
                return size;
            }
        };
    }

    private final class EntryIterator implements Iterator<Entry<String, @Nullable Object>> {
        private int next;
        private int last = -1;

        @Override
        public boolean hasNext() {
            return next < size;
        }

        @Override
        public Entry<String, @Nullable Object> next() {
            if (next >= size) {
                throw new NoSuchElementException();
            }
            last = next++;
            return new MapEntry(last);
        }

        @Override
        public void remove() {
            if (last < 0) {
                throw new IllegalStateException();
            }
            removeAt(last);
            next = last;
            last = -1;
        }
    }

    private final class MapEntry implements Entry<String, @Nullable Object> {
        private final int index;

        MapEntry(int index) {
            this.index = index;
        }

        @Override
        public String getKey() {
            return keyAt(index);
        }

        @Override
        public @Nullable Object getValue() {
            return valueAt(index);
        }

        @Override
        public @Nullable Object setValue(@Nullable Object value) {
            Object previous = valueAt(index);
            setValueAt(index, value);
            return previous;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Entry<?, ?> entry && getKey().equals(entry.getKey())
                && Objects.equals(getValue(), entry.getValue());
        }

        @Override
        public int hashCode() {
            return getKey().hashCode() ^ Objects.hashCode(getValue());
        }

        @Override
        public String toString() {
            return getKey() + "=" + getValue();
        }
    }
}
