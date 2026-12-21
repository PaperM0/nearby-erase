package com.papermo.nearbyerase.protocol;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal TLV8 codec, as used by Apple's pairing messages.
 *
 * <p>Each item is {@code type (1 byte) || length (1 byte) || value}. Values
 * longer than 255 bytes are split into consecutive chunks of the same type;
 * the parser joins adjacent chunks back together. This is deliberately strict:
 * a truncated item or trailing garbage is an error, not a partial success.
 */
public final class Tlv8 {
    public static final int MAX_VALUE_LENGTH = 1 << 20;

    private Tlv8() {
    }

    public static byte[] encode(Map<Integer, byte[]> items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<Integer, byte[]> entry : items.entrySet()) {
            int type = entry.getKey();
            if (type < 0 || type > 255) throw new IllegalArgumentException("TLV type out of range: " + type);
            byte[] value = entry.getValue();
            if (value == null) value = new byte[0];
            if (value.length > MAX_VALUE_LENGTH) throw new IllegalArgumentException("TLV value too large");
            if (value.length == 0) {
                out.write(type);
                out.write(0);
                continue;
            }
            for (int offset = 0; offset < value.length; offset += 255) {
                int chunk = Math.min(255, value.length - offset);
                out.write(type);
                out.write(chunk);
                out.write(value, offset, chunk);
            }
        }
        return out.toByteArray();
    }

    public static Map<Integer, byte[]> parse(byte[] data) throws ProtocolException {
        if (data == null) throw new ProtocolException("设备返回了空的配对数据");
        LinkedHashMap<Integer, ByteArrayOutputStream> chunks = new LinkedHashMap<>();
        int offset = 0;
        while (offset < data.length) {
            if (data.length - offset < 2) {
                throw new ProtocolException("配对数据不完整（TLV 头被截断）");
            }
            int type = data[offset++] & 0xFF;
            int length = data[offset++] & 0xFF;
            if (length > data.length - offset) {
                throw new ProtocolException("配对数据不完整（TLV 长度越界）");
            }
            ByteArrayOutputStream value = chunks.get(type);
            if (value == null) {
                value = new ByteArrayOutputStream();
                chunks.put(type, value);
            }
            value.write(data, offset, length);
            offset += length;
        }
        LinkedHashMap<Integer, byte[]> result = new LinkedHashMap<>();
        for (Map.Entry<Integer, ByteArrayOutputStream> entry : chunks.entrySet()) {
            result.put(entry.getKey(), entry.getValue().toByteArray());
        }
        return result;
    }

    /** Builds an ordered TLV list from alternating type/value pairs. */
    public static Map<Integer, byte[]> items(int... typeValuePairs) {
        if ((typeValuePairs.length & 1) != 0) throw new IllegalArgumentException("expected type/value pairs");
        LinkedHashMap<Integer, byte[]> out = new LinkedHashMap<>();
        for (int i = 0; i < typeValuePairs.length; i += 2) {
            int value = typeValuePairs[i + 1];
            out.put(typeValuePairs[i], new byte[]{(byte) value});
        }
        return out;
    }

    public static LinkedHashMap<Integer, byte[]> newOrdered() {
        return new LinkedHashMap<>();
    }
}
