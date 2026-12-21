package com.papermo.nearbyerase.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The device's BasicConfig response and the strict profile gate.
 *
 * <p>The gate intentionally mirrors the reviewed macOS prototype: only a
 * nearby-recovery-menu session, protocol version 2, messaging and OOB
 * messaging enabled, and EACS advertised as unsupported is considered a
 * match. Other device-reported fields are shown but are not used to unlock
 * the erase command.
 */
public final class BasicConfig {
    public static final String KEY_INTENT = "NeRDIntent";
    public static final String KEY_VERSION = "NeRDVersionKey";
    public static final String KEY_MESSAGING = "NeRDSupportsMessaging";
    public static final String KEY_OOB = "NeRDSupportsOOBMessaging";
    public static final String KEY_EACS = "NeRDSupportsEACS";
    public static final String KEY_SUPPORTS_ERASE = "NeRDSupportsErase";
    public static final String KEY_ERASE_ENABLED = "NeRDEraseEnabled";
    public static final String EXPECTED_INTENT = "NeRDIntentRecoveryMenu";

    private static final String[] PREFERRED_ORDER = {
            KEY_INTENT, KEY_VERSION, KEY_MESSAGING, KEY_OOB, KEY_EACS,
            KEY_SUPPORTS_ERASE, KEY_ERASE_ENABLED
    };

    private BasicConfig() {
    }

    public static boolean isAudited(Map<String, Object> config) {
        return auditReasons(config).isEmpty();
    }

    /** Returns an empty list for a matching profile; otherwise every mismatch found. */
    public static List<String> auditReasons(Map<String, Object> config) {
        ArrayList<String> reasons = new ArrayList<>();
        if (config == null) {
            reasons.add("设备没有返回配置");
            return reasons;
        }
        Object intent = config.get(KEY_INTENT);
        if (!(intent instanceof String) || !EXPECTED_INTENT.equals(intent)) {
            reasons.add(KEY_INTENT + " 必须为 " + EXPECTED_INTENT + "，实际为 " + describe(intent));
        }
        Object version = config.get(KEY_VERSION);
        // OPACK integers decode to Long. Reject fractional values as well as
        // non-numbers; the reference requires an integer field.
        boolean integralTwo = (version instanceof Long || version instanceof Integer)
                && ((Number) version).longValue() == 2L;
        if (!integralTwo) {
            reasons.add(KEY_VERSION + " 必须为整数 2，实际为 " + describe(version));
        }
        Object messaging = config.get(KEY_MESSAGING);
        if (!Boolean.TRUE.equals(messaging)) {
            reasons.add(KEY_MESSAGING + " 必须为 true，实际为 " + describe(messaging));
        }
        Object oob = config.get(KEY_OOB);
        if (!Boolean.TRUE.equals(oob)) {
            reasons.add(KEY_OOB + " 必须为 true，实际为 " + describe(oob));
        }
        Object eacs = config.get(KEY_EACS);
        if (!Boolean.FALSE.equals(eacs)) {
            reasons.add(KEY_EACS + " 必须为 false，实际为 " + describe(eacs));
        }
        return reasons;
    }

    /** Formats every string-keyed entry, including fields the gate ignores. */
    public static String format(Map<String, Object> config) {
        if (config == null) return "（无配置）";
        StringBuilder out = new StringBuilder();
        for (String key : PREFERRED_ORDER) {
            if (config.containsKey(key)) {
                appendLine(out, key, config.get(key));
            }
        }
        ArrayList<String> remaining = new ArrayList<>();
        for (String key : config.keySet()) {
            if (key == null) continue;
            boolean preferred = false;
            for (String candidate : PREFERRED_ORDER) {
                if (candidate.equals(key)) {
                    preferred = true;
                    break;
                }
            }
            if (!preferred) remaining.add(key);
        }
        Collections.sort(remaining);
        for (String key : remaining) appendLine(out, key, config.get(key));
        return out.toString().trim();
    }

    private static void appendLine(StringBuilder out, String key, Object value) {
        if (out.length() > 0) out.append('\n');
        out.append(key).append(" = ").append(describe(value));
    }

    public static String describe(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean) return ((Boolean) value) ? "true" : "false";
        if (value instanceof Number) return String.valueOf(value);
        if (value instanceof String) return "\"" + value + "\"";
        if (value instanceof byte[]) return "<data " + ((byte[]) value).length + " bytes>";
        if (value instanceof List) return "<array " + ((List<?>) value).size() + " items>";
        if (value instanceof Map) return "<dict " + ((Map<?, ?>) value).size() + " entries>";
        return "<" + value.getClass().getSimpleName() + ">";
    }

    /** String-keyed copy of a decoded OPACK dictionary. */
    public static LinkedHashMap<String, Object> stringKeyed(Map<?, ?> raw) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        if (raw == null) return out;
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() instanceof String) {
                out.put((String) entry.getKey(), entry.getValue());
            }
        }
        return out;
    }
}
