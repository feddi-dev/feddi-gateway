package dev.feddi.federation.engine.executor;

import org.jspecify.annotations.Nullable;

/**
 * A page of fields belonging to one subgraph input. Each selected object occupies a contiguous
 * range. Parents reserve their slots before parsing children, which may start a different page.
 * A string span includes its quotes. Zero means the value is in the object table, including null.
 */
final class IndexedDocument {
    private final byte[] input;
    private final long[] spans;
    private final @Nullable Object[] fields;
    private int next;

    IndexedDocument(byte[] input, int width) {
        this.input = input;
        int capacity = Math.max(width, Math.clamp(input.length / 16, 16, 128));
        spans = new long[capacity];
        fields = new Object[capacity];
    }

    boolean fits(int width) {
        return width <= fields.length - next;
    }

    int reserve(int width) {
        int start = next;
        next += width;
        return start;
    }

    void string(int index, int start, int end) {
        spans[index] = ((long) start << 32) | end;
    }

    void put(int index, @Nullable Object value) {
        fields[index] = value;
    }

    void replace(int index, @Nullable Object value) {
        spans[index] = 0;
        fields[index] = value;
    }

    @Nullable Object value(int index) {
        Object value = fields[index];
        if (value == null && spans[index] != 0) {
            long span = spans[index];
            value = new RawString(input, (int) (span >>> 32), (int) span);
            fields[index] = value;
        }
        return value;
    }

    boolean writeString(int index, JsonBuffer buffer) {
        long span = spans[index];
        if (span == 0) {
            return false;
        }
        int start = (int) (span >>> 32);
        buffer.write(input, start, (int) span - start);
        return true;
    }
}
