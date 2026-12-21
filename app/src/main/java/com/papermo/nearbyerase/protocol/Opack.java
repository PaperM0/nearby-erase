package com.papermo.nearbyerase.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OPACK binary object codec used inside SetupKit frames.
 *
 * <p>The value model used here is: {@code null}, {@link Boolean}, integral
 * {@link Number} (encoded/decoded as {@link Long}), {@link String},
 * {@code byte[]}, {@link List} and {@link Map}. Maps keep insertion order.
 *
 * <p>The decoder mirrors the reference implementation's object cache: extended
 * integers, non-empty strings, byte strings of at least two bytes, and floats
 * are referenceable by a later UID tag (up to 256 cached objects per message).
 * Containers are not referenceable. Limits on depth, node count and input size
 * keep a malformed or hostile frame from exhausting the app.
 */
public final class Opack {
    private static final int MAX_DEPTH = 32;
    private static final int MAX_NODES = 65536;
    private static final int MAX_UID_CACHE = 256;
    private static final int MAX_INPUT = 8 << 20;

    private Opack() {
    }

    public static byte[] encode(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        encodeValue(value, out, 0);
        return out.toByteArray();
    }

    public static Object decode(byte[] data) throws ProtocolException {
        if (data == null || data.length == 0) throw new ProtocolException("OPACK 数据为空");
        if (data.length > MAX_INPUT) throw new ProtocolException("OPACK 数据过大");
        Decoder decoder = new Decoder(data);
        Object value = decoder.readValue(0);
        if (decoder.offset != data.length) {
            throw new ProtocolException("OPACK 数据末尾有多余字节");
        }
        return value;
    }

    /** Convenience for tests and diagnostics: hex of the encoded form. */
    public static String encodeHex(Object value) {
        return Hex.encode(encode(value));
    }

    private static void encodeValue(Object value, ByteArrayOutputStream out, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("OPACK nesting too deep");
        if (value == null) {
            out.write(0x04);
            return;
        }
        if (value instanceof Boolean) {
            out.write(((Boolean) value) ? 0x01 : 0x02);
            return;
        }
        if (value instanceof Number) {
            if (value instanceof Float || value instanceof Double) {
                throw new IllegalArgumentException("OPACK floats are not supported by this encoder");
            }
            encodeInteger(((Number) value).longValue(), out);
            return;
        }
        if (value instanceof String) {
            byte[] bytes = ((String) value).getBytes(StandardCharsets.UTF_8);
            encodeStringHeader(bytes.length, out);
            out.write(bytes, 0, bytes.length);
            return;
        }
        if (value instanceof byte[]) {
            byte[] bytes = (byte[]) value;
            encodeDataHeader(bytes.length, out);
            out.write(bytes, 0, bytes.length);
            return;
        }
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            int size = list.size();
            if (size < 15) {
                out.write(0xD0 | size);
            } else {
                out.write(0xDF);
            }
            for (Object item : list) encodeValue(item, out, depth + 1);
            if (size >= 15) out.write(0x03);
            return;
        }
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            int size = map.size();
            if (size < 15) {
                out.write(0xE0 | size);
            } else {
                out.write(0xEF);
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                encodeValue(entry.getKey(), out, depth + 1);
                encodeValue(entry.getValue(), out, depth + 1);
            }
            if (size >= 15) out.write(0x03);
            return;
        }
        throw new IllegalArgumentException("Unsupported OPACK value type: " + value.getClass().getName());
    }

    private static void encodeInteger(long value, ByteArrayOutputStream out) {
        if (value >= -1 && value <= 39) {
            out.write((int) (value + 8));
            return;
        }
        if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            out.write(0x30);
            writeLittleEndian(out, value, 1);
            return;
        }
        if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            out.write(0x31);
            writeLittleEndian(out, value, 2);
            return;
        }
        if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
            out.write(0x32);
            writeLittleEndian(out, value, 4);
            return;
        }
        out.write(0x33);
        writeLittleEndian(out, value, 8);
    }

    private static void encodeStringHeader(int length, ByteArrayOutputStream out) {
        if (length <= 32) {
            out.write(0x40 | length);
        } else if (length <= 0xFF) {
            out.write(0x61);
            out.write(length);
        } else if (length <= 0xFFFF) {
            out.write(0x62);
            writeLittleEndian(out, length, 2);
        } else if (length <= 0xFFFFFFFFL) {
            out.write(0x63);
            writeLittleEndian(out, length, 4);
        } else {
            out.write(0x64);
            writeLittleEndian(out, length, 8);
        }
    }

    private static void encodeDataHeader(int length, ByteArrayOutputStream out) {
        if (length <= 32) {
            out.write(0x70 | length);
        } else if (length <= 0xFF) {
            out.write(0x91);
            out.write(length);
        } else if (length <= 0xFFFF) {
            out.write(0x92);
            writeLittleEndian(out, length, 2);
        } else if (length <= 0xFFFFFFFFL) {
            out.write(0x93);
            writeLittleEndian(out, length, 4);
        } else {
            out.write(0x94);
            writeLittleEndian(out, length, 8);
        }
    }

    private static void writeLittleEndian(ByteArrayOutputStream out, long value, int bytes) {
        for (int i = 0; i < bytes; i++) {
            out.write((int) ((value >>> (i * 8)) & 0xFF));
        }
    }

    private static final class Decoder {
        private final byte[] buffer;
        private final List<Object> uidCache = new ArrayList<>();
        private int offset;
        private int nodes;

        Decoder(byte[] buffer) {
            this.buffer = buffer;
        }

        Object readValue(int depth) throws ProtocolException {
            if (depth > MAX_DEPTH) throw new ProtocolException("OPACK 嵌套过深");
            if (offset >= buffer.length) throw new ProtocolException("OPACK 数据意外结束");
            if (++nodes > MAX_NODES) throw new ProtocolException("OPACK 节点过多");
            int tag = readByte();
            if (tag == 0x01) return Boolean.TRUE;
            if (tag == 0x02) return Boolean.FALSE;
            if (tag == 0x04) return null;
            if (tag >= 0x07 && tag <= 0x2F) return (long) (tag - 8);
            if (tag >= 0x30 && tag <= 0x33) {
                int width = 1 << (tag - 0x30);
                long value = readSignedLittleEndian(width);
                cache(Long.valueOf(value));
                return value;
            }
            if (tag == 0x35) {
                int bits = (int) readUnsignedLittleEndian(4);
                float value = Float.intBitsToFloat(bits);
                cache(value);
                return value;
            }
            if (tag == 0x36) {
                long bits = readUnsignedLittleEndian(8);
                double value = Double.longBitsToDouble(bits);
                cache(value);
                return value;
            }
            if (tag >= 0x40 && tag <= 0x64) {
                int length = readLength(tag, 0x40, 32, 0x61, 0x62, 0x63, 0x64);
                byte[] bytes = readBytes(length);
                String value = new String(bytes, StandardCharsets.UTF_8);
                if (!value.isEmpty()) cache(value);
                return value;
            }
            if (tag >= 0x70 && tag <= 0x94) {
                int length = readLength(tag, 0x70, 32, 0x91, 0x92, 0x93, 0x94);
                byte[] value = readBytes(length);
                if (value.length >= 2) cache(value);
                return value;
            }
            if (tag >= 0xA0 && tag <= 0xC4) {
                long index = tag - 0xA0;
                if (tag >= 0xC1) {
                    int width = tag - 0xC0;
                    index = readUnsignedLittleEndian(width);
                }
                if (index < 0 || index >= uidCache.size()) {
                    throw new ProtocolException("OPACK 引用了不存在的对象 #" + index);
                }
                return uidCache.get((int) index);
            }
            if (tag >= 0xD0 && tag <= 0xDF) {
                ArrayList<Object> list = new ArrayList<>();
                if (tag < 0xDF) {
                    int count = tag - 0xD0;
                    for (int i = 0; i < count; i++) list.add(readValue(depth + 1));
                } else {
                    while (true) {
                        if (offset >= buffer.length) throw new ProtocolException("OPACK 数组缺少结束标记");
                        if ((buffer[offset] & 0xFF) == 0x03) {
                            offset++;
                            break;
                        }
                        list.add(readValue(depth + 1));
                    }
                }
                return list;
            }
            if (tag >= 0xE0 && tag <= 0xEF) {
                LinkedHashMap<Object, Object> map = new LinkedHashMap<>();
                if (tag < 0xEF) {
                    int count = tag - 0xE0;
                    for (int i = 0; i < count; i++) {
                        Object key = readValue(depth + 1);
                        Object value = readValue(depth + 1);
                        // Match the reference decoder, which looks up the first
                        // matching key; a duplicate key must not overwrite it.
                        map.putIfAbsent(key, value);
                    }
                } else {
                    while (true) {
                        if (offset >= buffer.length) throw new ProtocolException("OPACK 字典缺少结束标记");
                        if ((buffer[offset] & 0xFF) == 0x03) {
                            offset++;
                            break;
                        }
                        Object key = readValue(depth + 1);
                        Object value = readValue(depth + 1);
                        map.putIfAbsent(key, value);
                    }
                }
                return map;
            }
            throw new ProtocolException("不支持的 OPACK 标签 0x" + Integer.toHexString(tag));
        }

        private void cache(Object value) {
            if (uidCache.size() < MAX_UID_CACHE) uidCache.add(value);
        }

        private int readLength(int tag, int inlineBase, int inlineMax,
                               int oneByteTag, int twoByteTag, int fourByteTag, int eightByteTag)
                throws ProtocolException {
            if (tag <= inlineBase + inlineMax) return tag - inlineBase;
            if (tag == oneByteTag) {
                long value = readUnsignedLittleEndian(1);
                return checkedLength(value);
            }
            if (tag == twoByteTag) {
                long value = readUnsignedLittleEndian(2);
                return checkedLength(value);
            }
            if (tag == fourByteTag) {
                long value = readUnsignedLittleEndian(4);
                return checkedLength(value);
            }
            if (tag == eightByteTag) {
                long value = readUnsignedLittleEndian(8);
                return checkedLength(value);
            }
            throw new ProtocolException("OPACK 长度标签无效 0x" + Integer.toHexString(tag));
        }

        private int checkedLength(long value) throws ProtocolException {
            if (value < 0 || value > MAX_INPUT || value > Integer.MAX_VALUE) {
                throw new ProtocolException("OPACK 长度越界");
            }
            return (int) value;
        }

        private int readByte() throws ProtocolException {
            if (offset >= buffer.length) throw new ProtocolException("OPACK 数据意外结束");
            return buffer[offset++] & 0xFF;
        }

        private byte[] readBytes(int length) throws ProtocolException {
            if (length < 0 || buffer.length - offset < length) {
                throw new ProtocolException("OPACK 数据意外结束（需要 " + length + " 字节）");
            }
            byte[] result = new byte[length];
            System.arraycopy(buffer, offset, result, 0, length);
            offset += length;
            return result;
        }

        private long readUnsignedLittleEndian(int width) throws ProtocolException {
            if (width < 1 || width > 8 || buffer.length - offset < width) {
                throw new ProtocolException("OPACK 整数字段不完整");
            }
            long value = 0;
            for (int i = 0; i < width; i++) {
                value |= ((long) (buffer[offset++] & 0xFF)) << (i * 8);
            }
            return value;
        }

        private long readSignedLittleEndian(int width) throws ProtocolException {
            long value = readUnsignedLittleEndian(width);
            if (width == 8) return value;
            long signBit = 1L << (width * 8 - 1);
            if ((value & signBit) != 0) value |= (-(signBit << 1));
            return value;
        }
    }
}
