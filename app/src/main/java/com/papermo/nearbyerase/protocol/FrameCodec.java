package com.papermo.nearbyerase.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * SetupKit frame layer: a one-byte type followed by a 24-bit big-endian body
 * length. Frames below are carried as a raw byte stream over the BLE L2CAP
 * connection-oriented channel.
 */
public final class FrameCodec {
    public static final int FRAME_NOOP = 1;
    public static final int FRAME_PS_START = 2;
    public static final int FRAME_PS_NEXT = 3;
    public static final int FRAME_E_OPACK = 5;
    public static final int FRAME_PS_CONFIG = 8;

    /** Upper bound for a single frame body, including an AEAD tag. */
    public static final int MAX_BODY_LENGTH = 1 << 20;

    private FrameCodec() {
    }

    public static final class Frame {
        public final int type;
        public final byte[] header;
        public final byte[] payload;

        Frame(int type, byte[] header, byte[] payload) {
            this.type = type;
            this.header = header;
            this.payload = payload;
        }

        public int length() {
            return payload.length;
        }
    }

    public static byte[] buildHeader(int type, int bodyLength) {
        if (type < 0 || type > 0xFF) throw new IllegalArgumentException("frame type out of range: " + type);
        if (bodyLength < 0 || bodyLength > 0xFFFFFF) {
            throw new IllegalArgumentException("frame body length out of range: " + bodyLength);
        }
        return new byte[]{
                (byte) type,
                (byte) ((bodyLength >>> 16) & 0xFF),
                (byte) ((bodyLength >>> 8) & 0xFF),
                (byte) (bodyLength & 0xFF)
        };
    }

    public static Frame readFrame(InputStream input) throws IOException, ProtocolException {
        byte[] header = readExact(input, 4);
        int type = header[0] & 0xFF;
        int length = ((header[1] & 0xFF) << 16) | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
        if (length > MAX_BODY_LENGTH) {
            throw new ProtocolException("设备返回了过大的帧（" + length + " 字节）");
        }
        byte[] payload = length == 0 ? new byte[0] : readExact(input, length);
        return new Frame(type, header, payload);
    }

    public static void writeFrame(OutputStream output, int type, byte[] payload) throws IOException {
        byte[] header = buildHeader(type, payload == null ? 0 : payload.length);
        output.write(header);
        if (payload != null && payload.length > 0) output.write(payload);
        output.flush();
    }

    private static byte[] readExact(InputStream input, int count) throws IOException {
        byte[] result = new byte[count];
        int offset = 0;
        while (offset < count) {
            int read = input.read(result, offset, count - offset);
            if (read < 0) {
                throw new EOFException("连接已断开（在读取第 " + (offset + 1) + "/" + count + " 字节时）");
            }
            offset += read;
        }
        return result;
    }
}
