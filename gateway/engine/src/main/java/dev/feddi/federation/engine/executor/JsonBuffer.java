package dev.feddi.federation.engine.executor;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;

/**
 * A growable buffer of UTF-8 JSON. Writing can be undone back to a {@link #position() position}, which is how the
 * {@link ResponseWriter} replaces a value with null when a non-null field inside it turns out to be null.
 */
final class JsonBuffer {

    private static final byte[] NULL = {'n', 'u', 'l', 'l'};
    private static final byte[] TRUE = {'t', 'r', 'u', 'e'};
    private static final byte[] FALSE = {'f', 'a', 'l', 's', 'e'};
    private static final byte[] HEX = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);

    private ByteBuffer bytes;
    private int size;

    JsonBuffer(int capacity) {
        this(ByteBuffer.allocate(Math.max(16, capacity)));
    }

    JsonBuffer(ByteBuffer bytes) {
        this.bytes = bytes;
    }

    boolean isDirect() {
        return bytes.isDirect();
    }

    int position() {
        return size;
    }

    /** Discards everything written after the position. */
    void reset(int position) {
        size = position;
    }

    byte[] toByteArray() {
        return copy(0);
    }

    /** A copy of the bytes written from a position on. */
    byte[] copy(int from) {
        byte[] result = new byte[size - from];
        bytes.get(from, result);
        return result;
    }

    /** The internal array; valid up to {@link #position()}. */
    byte[] array() {
        return bytes.array();
    }

    void write(byte b) {
        if (size == bytes.capacity()) {
            grow(1);
        }
        bytes.put(size++, b);
    }

    void write(byte[] raw) {
        if (size + raw.length > bytes.capacity()) {
            grow(raw.length);
        }
        bytes.put(size, raw);
        size += raw.length;
    }

    void write(byte[] raw, int offset, int length) {
        if (size + length > bytes.capacity()) {
            grow(length);
        }
        bytes.put(size, raw, offset, length);
        size += length;
    }

    void writeNull() {
        write(NULL);
    }

    /** Writes the bytes of another buffer from a position on. */
    void write(JsonBuffer other, int from) {
        int length = other.size - from;
        if (size + length > bytes.capacity()) {
            grow(length);
        }
        bytes.put(size, other.bytes, from, length);
        size += length;
    }

    /**
     * Writes a JSON string. Most strings need no escaping: their UTF-8 bytes (encoded by the JDK's vectorized
     * encoder) are copied as they are.
     */
    void writeString(String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        if (!needsEscaping(utf8)) {
            if (size + utf8.length + 2 > bytes.capacity()) {
                grow(utf8.length + 2);
            }
            bytes.put(size++, (byte) '"');
            bytes.put(size, utf8);
            size += utf8.length;
            bytes.put(size++, (byte) '"');
            return;
        }
        writeEscapedString(value);
    }

    /** Whether UTF-8 bytes contain a quote, a backslash or a control character (bytes of other characters are negative). */
    private static boolean needsEscaping(byte[] utf8) {
        for (byte b : utf8) {
            if (b < 0x20 && b >= 0 || b == '"' || b == '\\') {
                return true;
            }
        }
        return false;
    }

    /** Writes a JSON string that needs escaping. */
    private void writeEscapedString(String value) {
        int length = value.length();
        // At most 6 bytes per char (an escaped control character), plus the quotes
        if (size + length * 6 + 2 > bytes.capacity()) {
            grow(length * 6 + 2);
        }
        ByteBuffer out = bytes;
        int at = size;
        out.put(at++, (byte) '"');
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                if (c >= 0x20 && c != '"' && c != '\\') {
                    out.put(at++, (byte) c);
                } else {
                    at = escape(out, at, c);
                }
            } else if (c < 0x800) {
                out.put(at++, (byte) (0xC0 | (c >> 6)));
                out.put(at++, (byte) (0x80 | (c & 0x3F)));
            } else if (Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(value.charAt(i + 1))) {
                int codePoint = Character.toCodePoint(c, value.charAt(++i));
                out.put(at++, (byte) (0xF0 | (codePoint >> 18)));
                out.put(at++, (byte) (0x80 | ((codePoint >> 12) & 0x3F)));
                out.put(at++, (byte) (0x80 | ((codePoint >> 6) & 0x3F)));
                out.put(at++, (byte) (0x80 | (codePoint & 0x3F)));
            } else if (Character.isSurrogate(c)) {
                // A lone surrogate has no UTF-8 encoding: escape it, as JSON allows
                at = escape(out, at, c);
            } else {
                out.put(at++, (byte) (0xE0 | (c >> 12)));
                out.put(at++, (byte) (0x80 | ((c >> 6) & 0x3F)));
                out.put(at++, (byte) (0x80 | (c & 0x3F)));
            }
        }
        out.put(at++, (byte) '"');
        size = at;
    }

    private static int escape(ByteBuffer out, int at, char c) {
        out.put(at++, (byte) '\\');
        switch (c) {
            case '"' -> out.put(at++, (byte) '"');
            case '\\' -> out.put(at++, (byte) '\\');
            case '\n' -> out.put(at++, (byte) 'n');
            case '\r' -> out.put(at++, (byte) 'r');
            case '\t' -> out.put(at++, (byte) 't');
            case '\b' -> out.put(at++, (byte) 'b');
            case '\f' -> out.put(at++, (byte) 'f');
            default -> {
                out.put(at++, (byte) 'u');
                out.put(at++, HEX[(c >> 12) & 0xF]);
                out.put(at++, HEX[(c >> 8) & 0xF]);
                out.put(at++, HEX[(c >> 4) & 0xF]);
                out.put(at++, HEX[c & 0xF]);
            }
        }
        return at;
    }

    /**
     * Writes any value as JSON: strings, numbers, booleans, null, maps (keys as strings) and collections; other
     * values as their string.
     */
    void writeValue(Object value) {
        switch (value) {
            case null -> writeNull();
            case String string -> writeString(string);
            case RawString raw -> raw.writeTo(this);
            case Integer number -> writeLong(number);
            case Long number -> writeLong(number);
            case Boolean bool -> write(bool ? TRUE : FALSE);
            case Double number -> writeFloating(number);
            case Float number -> writeFloating(number.doubleValue());
            case Short number -> writeLong(number);
            case Byte number -> writeLong(number);
            case BigInteger number -> writeAscii(number.toString());
            case BigDecimal number -> writeAscii(number.toString());
            case Map<?, ?> map -> {
                write((byte) '{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) {
                        write((byte) ',');
                    }
                    first = false;
                    writeString(String.valueOf(entry.getKey()));
                    write((byte) ':');
                    writeValue(entry.getValue());
                }
                write((byte) '}');
            }
            case Collection<?> collection -> {
                write((byte) '[');
                boolean first = true;
                for (Object item : collection) {
                    if (!first) {
                        write((byte) ',');
                    }
                    first = false;
                    writeValue(item);
                }
                write((byte) ']');
            }
            case Enum<?> constant -> writeString(constant.name());
            default -> writeString(String.valueOf(value));
        }
    }

    /** Writes an integer's digits straight into the buffer, without a String. */
    void writeLong(long number) {
        if (number == Long.MIN_VALUE) {
            writeAscii(Long.toString(number));
            return;
        }
        if (size + 20 > bytes.capacity()) {
            grow(20);
        }
        if (number < 0) {
            bytes.put(size++, (byte) '-');
            number = -number;
        }
        int digits = 1;
        for (long rest = number / 10; rest != 0; rest /= 10) {
            digits++;
        }
        int at = size + digits;
        size = at;
        do {
            bytes.put(--at, (byte) ('0' + number % 10));
            number /= 10;
        } while (number != 0);
    }

    private void writeFloating(double number) {
        if (Double.isFinite(number)) {
            writeAscii(Double.toString(number));
        } else {
            writeNull();
        }
    }

    private void writeAscii(String ascii) {
        int length = ascii.length();
        if (size + length > bytes.capacity()) {
            grow(length);
        }
        for (int i = 0; i < length; i++) {
            bytes.put(size++, (byte) ascii.charAt(i));
        }
    }

    private void grow(int needed) {
        ByteBuffer larger = ByteBuffer.allocate(Math.max(bytes.capacity() * 2, size + needed));
        larger.put(0, bytes, 0, size);
        bytes = larger;
    }
}
