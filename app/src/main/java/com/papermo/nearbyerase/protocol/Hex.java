package com.papermo.nearbyerase.protocol;

/** Small hex helpers used by protocol diagnostics and offline tests. */
public final class Hex {
    private static final char[] DIGITS = "0123456789abcdef".toCharArray();

    private Hex() {
    }

    public static String encode(byte[] data) {
        if (data == null) return "";
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xFF;
            out[i * 2] = DIGITS[v >>> 4];
            out[i * 2 + 1] = DIGITS[v & 0x0F];
        }
        return new String(out);
    }

    public static byte[] decode(String text) {
        if (text == null) throw new IllegalArgumentException("null hex");
        String clean = text.replace(" ", "").replace(":", "").replace("\n", "");
        if ((clean.length() & 1) != 0) throw new IllegalArgumentException("odd hex length");
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(clean.charAt(i * 2), 16);
            int lo = Character.digit(clean.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("bad hex digit");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** Formats at most {@code maxBytes} bytes, useful for error messages. */
    public static String shortEncode(byte[] data, int maxBytes) {
        if (data == null) return "<null>";
        if (data.length <= maxBytes) return encode(data);
        byte[] head = new byte[maxBytes];
        System.arraycopy(data, 0, head, 0, maxBytes);
        return encode(head) + "...(" + data.length + " bytes)";
    }
}
