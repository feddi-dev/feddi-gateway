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
 * An insertion-ordered map of string keys for response objects: keys and values in two arrays, looked up by a scan
 * that compares references and hash codes before {@code equals}. GraphQL objects have few fields and their keys come
 * from interned field names, so this is faster and much smaller than a {@code LinkedHashMap}. Null keys are not
 * supported; null values are.
 */
public final class CompactMap extends AbstractMap<String, @Nullable Object> {

    static final int DEFAULT_CAPACITY = 8;

    private static final Object[] EMPTY = new Object[0];

    private String[] keys;
    // The page owns the first indexedSize fields. Only appended fields occupy values.
    private int indexedSize;
    private @Nullable Object[] values;
    private @Nullable IndexedDocument page;
    private int base;
    private int size;
    private @Nullable Layout layout;

    /** A verified, ordered set of response keys. Never stores response data. */
    static final class Layout {
        // Bound the names and the length of the single extension chain retained by a cached layout.
        static final int MAX_KEY_LENGTH = 128;
        static final int MAX_MERGED_FIELDS = 32;
        final String[] keys;
        // Keep one bounded merge transition. Different orders and overlapping fields use deepMerge.
        private volatile @Nullable Layout extension;

        Layout(String[] keys) {
            this.keys = keys;
        }

        private @Nullable Layout extend(CompactMap source) {
            Layout known = extension;
            int total = keys.length + source.size;
            if (known != null) {
                // Copied and reused lookup results may have private keys. Check the actual suffix.
                return total == known.keys.length
                    && Arrays.equals(known.keys, keys.length, total, source.keys, 0, source.size) ? known : null;
            }
            if (total > MAX_MERGED_FIELDS || source.size == 0) {
                return null;
            }
            for (int i = 0; i < source.size; i++) {
                String name = source.keys[i];
                if (name.length() > MAX_KEY_LENGTH || contains(keys, keys.length, name)
                    || contains(source.keys, i, name)) {
                    return null;
                }
            }
            String[] combined = Arrays.copyOf(keys, total);
            System.arraycopy(source.keys, 0, combined, keys.length, source.size);
            Layout result = new Layout(combined);
            extension = result;
            return result;
        }

        private static boolean contains(String[] keys, int length, String key) {
            for (int i = 0; i < length; i++) {
                if (key.equals(keys[i])) {
                    return true;
                }
            }
            return false;
        }
    }

    CompactMap(Layout layout, IndexedDocument page, int base, int size) {
        this.values = EMPTY;
        this.page = page;
        this.base = base;
        this.indexedSize = size;
        this.size = size;
        this.layout = layout;
        this.keys = layout.keys;
        if (size != keys.length) {
            detachKeys();
        }
    }

    /** Flatten the two ranges when detaching the shared keys for a structural change. */
    private void materialize(int capacity) {
        if (page != null) {
            Object[] suffix = values;
            values = new Object[Math.max(DEFAULT_CAPACITY, capacity)];
            for (int i = 0; i < indexedSize; i++) {
                values[i] = page.value(base + i);
            }
            System.arraycopy(suffix, 0, values, indexedSize, size - indexedSize);
            indexedSize = 0;
            page = null;
        }
    }

    boolean writeIndexedString(int index, JsonBuffer buffer) {
        return index < indexedSize && page != null && page.writeString(base + index, buffer);
    }

    @Nullable Layout layout() {
        return layout;
    }

    /** Disjoint selections can append their values in wire order without looking up any fields. */
    boolean appendSelection(CompactMap source) {
        if (layout == null) {
            return false;
        }
        Layout next = layout.extend(source);
        if (next == null) {
            return false;
        }
        int offset = size - indexedSize;
        int required = offset + source.size;
        if (values.length < required) {
            values = Arrays.copyOf(values, Math.max(offset * 2, required));
        }
        if (source.page == null) {
            System.arraycopy(source.values, 0, values, offset, source.size);
        } else {
            for (int i = 0; i < source.size; i++) {
                values[offset + i] = source.valueAt(i);
            }
        }
        layout = next;
        keys = next.keys;
        size = keys.length;
        return true;
    }

    private void detachKeys() {
        materialize(size);
        if (layout != null) {
            keys = Arrays.copyOf(keys, values.length);
            layout = null;
        }
    }

    public CompactMap() {
        this(DEFAULT_CAPACITY);
    }

    public CompactMap(int capacity) {
        keys = new String[Math.max(1, capacity)];
        values = new Object[keys.length];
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
        String[] keys = this.keys;
        int hash = string.hashCode();
        for (int i = 0; i < size; i++) {
            String candidate = keys[i];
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
        if (hint < size && keys[hint] == key) {
            return hint;
        }
        return indexOf(key);
    }

    /** The value at an index found with {@link #indexOf(String, int)}. */
    @Nullable Object valueAt(int index) {
        return index < indexedSize && page != null ? page.value(base + index) : values[index - indexedSize];
    }

    /** Replaces the value at an index found with {@link #indexOf(String, int)}. */
    void setValueAt(int index, @Nullable Object value) {
        if (index < indexedSize && page != null) {
            page.replace(base + index, value);
        } else {
            values[index - indexedSize] = value;
        }
    }

    /**
     * Adds an entry without looking for an existing one with the key: for building a map whose keys are known to be
     * distinct, such as a parsed JSON object.
     */
    void append(String key, @Nullable Object value) {
        detachKeys();
        if (size == keys.length) {
            keys = Arrays.copyOf(keys, size * 2);
            values = Arrays.copyOf(values, size * 2);
        }
        keys[size] = key;
        values[size] = value;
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
        detachKeys();
        int moved = size - index - 1;
        System.arraycopy(keys, index + 1, keys, index, moved);
        System.arraycopy(values, index + 1, values, index, moved);
        size--;
        keys[size] = null;
        values[size] = null;
    }

    @Override
    public void clear() {
        detachKeys();
        Arrays.fill(keys, 0, size, null);
        Arrays.fill(values, 0, size, null);
        size = 0;
    }

    @Override
    public void forEach(BiConsumer<? super String, ? super @Nullable Object> action) {
        for (int i = 0; i < size; i++) {
            action.accept(keys[i], valueAt(i));
        }
    }

    @Override
    public int hashCode() {
        int hash = 0;
        for (int i = 0; i < size; i++) {
            hash += keys[i].hashCode() ^ Objects.hashCode(valueAt(i));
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
            Object otherValue = map.get(keys[i]);
            if (!Objects.equals(value, otherValue) || otherValue == null && !map.containsKey(keys[i])) {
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
            return keys[index];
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
