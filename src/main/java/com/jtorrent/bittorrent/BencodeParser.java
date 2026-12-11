package com.jtorrent.bittorrent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal Bencode decoder.
 * <ul>
 *   <li>byte strings &rarr; {@code byte[]} (binary-safe), dictionary keys &rarr; {@code String}</li>
 *   <li>integers &rarr; {@code Long}, lists &rarr; {@code List}, dictionaries &rarr; {@code LinkedHashMap}</li>
 * </ul>
 * The raw bytes of the top-level {@code info} dictionary are captured exactly as they appear in the
 * input, because the info hash must be computed over the original encoding.
 * Malformed input throws {@link IllegalArgumentException}.
 */
public class BencodeParser {

    /** Guards against stack overflow from maliciously deep nesting. */
    private static final int MAX_DEPTH = 512;

    private final byte[] data;
    private int index = 0;
    private int depth = 0;

    private byte[] infoBytes; // raw bytes of the top-level 'info' dictionary

    public BencodeParser(byte[] data) {
        this.data = data;
    }

    public byte[] getInfoBytes() {
        return infoBytes;
    }

    public Object parse() {
        if (index >= data.length) return null;
        return parseValue();
    }

    private Object parseValue() {
        if (index >= data.length) {
            throw error("Unexpected end of input");
        }
        byte current = data[index];
        if (current >= '0' && current <= '9') {
            return parseString();
        } else if (current == 'i') {
            return parseInteger();
        } else if (current == 'l') {
            return parseList();
        } else if (current == 'd') {
            return parseMap();
        }
        throw error("Unknown type: '" + (char) current + "'");
    }

    private List<Object> parseList() {
        enter();
        index++; // skip 'l'
        List<Object> list = new ArrayList<>();
        while (peek() != 'e') {
            list.add(parseValue());
        }
        index++; // skip 'e'
        depth--;
        return list;
    }

    private Map<String, Object> parseMap() {
        enter();
        boolean topLevel = depth == 1;
        index++; // skip 'd'
        Map<String, Object> map = new LinkedHashMap<>();

        while (peek() != 'e') {
            if (data[index] < '0' || data[index] > '9') {
                throw error("Dictionary key must be a byte string");
            }
            String key = new String(parseString(), StandardCharsets.UTF_8);

            int valueStart = index;
            Object value = parseValue();

            // Only the top-level "info" dict defines the info hash; nested "info" keys are ignored.
            if (topLevel && "info".equals(key)) {
                this.infoBytes = Arrays.copyOfRange(data, valueStart, index);
            }
            map.put(key, value);
        }

        index++; // skip 'e'
        depth--;
        return map;
    }

    private byte[] parseString() {
        int colon = indexOf((byte) ':', index);
        if (colon == -1) throw error("Unterminated string length");
        long length = parseDecimal(index, colon, false);
        int start = colon + 1;
        if (length > data.length - start) {
            throw error("String length " + length + " exceeds remaining input");
        }
        index = start + (int) length;
        return Arrays.copyOfRange(data, start, index);
    }

    private Long parseInteger() {
        index++; // skip 'i'
        int end = indexOf((byte) 'e', index);
        if (end == -1) throw error("Unterminated integer");
        long value = parseDecimal(index, end, true);
        index = end + 1;
        return value;
    }

    /** Parses ASCII digits in [from, to), rejecting empty input, leading zeros and "-0". */
    private long parseDecimal(int from, int to, boolean allowNegative) {
        if (from >= to) throw error("Empty number");
        boolean negative = data[from] == '-';
        if (negative && !allowNegative) throw error("Negative length");
        int digitsStart = negative ? from + 1 : from;
        if (digitsStart >= to) throw error("Empty number");
        if (data[digitsStart] == '0' && (to - digitsStart > 1 || negative)) {
            throw error("Invalid leading zero");
        }
        for (int i = digitsStart; i < to; i++) {
            if (data[i] < '0' || data[i] > '9') throw error("Invalid digit");
        }
        try {
            return Long.parseLong(new String(data, from, to - from, StandardCharsets.US_ASCII));
        } catch (NumberFormatException e) {
            throw error("Number out of range");
        }
    }

    private int indexOf(byte target, int from) {
        for (int i = from; i < data.length; i++) {
            if (data[i] == target) return i;
        }
        return -1;
    }

    private byte peek() {
        if (index >= data.length) throw error("Unexpected end of input");
        return data[index];
    }

    private void enter() {
        if (++depth > MAX_DEPTH) throw error("Nesting too deep");
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException("Bencode error at byte " + index + ": " + message);
    }
}
