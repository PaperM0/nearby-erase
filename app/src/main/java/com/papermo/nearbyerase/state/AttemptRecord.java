package com.papermo.nearbyerase.state;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Summary of the most recent EACS attempt, persisted app-privately so the
 * "one attempt per scan cycle" rule and its result survive process death.
 *
 * <p>This closes the cross-process gap F-1 from the independent review: when
 * the app is reopened after an attempt that may have reached the device
 * (IN_PROGRESS / SUCCESS / FAILURE / UNKNOWN), new scans are locked until the
 * person explicitly confirms they have checked the device. NOT_SENT is the
 * only phase that does not block, because no erase command was written.
 *
 * <p>Pure Java (no Android imports) so it can be exercised by
 * {@code tools/ProtocolSelfTest.java}. It never stores the six-digit code,
 * session keys or any protocol payload: only time, BLE address, phase and a
 * short sanitized detail line.
 */
public final class AttemptRecord {
    public static final String PHASE_IN_PROGRESS = "IN_PROGRESS";
    public static final String PHASE_SUCCESS = "SUCCESS";
    public static final String PHASE_FAILURE = "FAILURE";
    public static final String PHASE_UNKNOWN = "UNKNOWN";
    public static final String PHASE_NOT_SENT = "NOT_SENT";

    public static final int MAX_DETAIL_LENGTH = 160;
    public static final String UNKNOWN_ADDRESS = "(未知地址)";

    private static final String FORMAT_VERSION = "v1";

    public final long startedAt;
    /** 0 until the attempt reaches a terminal phase. */
    public final long finishedAt;
    public final String address;
    public final String phase;
    public final String detail;

    private AttemptRecord(long startedAt, long finishedAt, String address, String phase, String detail) {
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
        this.address = address;
        this.phase = phase;
        this.detail = detail;
    }

    /** Creates the record written right before the erase worker starts (phase IN_PROGRESS). */
    public static AttemptRecord start(String address, long now) {
        return new AttemptRecord(now, 0L, cleanAddress(address), PHASE_IN_PROGRESS, "");
    }

    /** Returns a finished copy; the receiver is left untouched. */
    public AttemptRecord finish(String newPhase, String newDetail, long now) {
        if (!isValidPhase(newPhase) || PHASE_IN_PROGRESS.equals(newPhase)) {
            throw new IllegalArgumentException("not a terminal phase: " + newPhase);
        }
        return new AttemptRecord(startedAt, Math.max(now, 0L), address, newPhase, sanitizeDetail(newDetail));
    }

    public boolean isFinished() {
        return !PHASE_IN_PROGRESS.equals(phase);
    }

    /**
     * True when a new scan must stay locked until the person explicitly
     * confirms the device state. Only NOT_SENT (nothing was written) is safe.
     */
    public boolean isBlocking() {
        return !PHASE_NOT_SENT.equals(phase);
    }

    public String phaseLabel() {
        switch (phase) {
            case PHASE_IN_PROGRESS: return "进行中（无结果记录）";
            case PHASE_SUCCESS: return "设备回报成功";
            case PHASE_FAILURE: return "设备回报失败";
            case PHASE_UNKNOWN: return "结果未知";
            case PHASE_NOT_SENT: return "未发送";
            default: return phase;
        }
    }

    /** One-sentence safety guidance shown in the banner dialog. */
    public String guidance() {
        switch (phase) {
            case PHASE_IN_PROGRESS:
                return "上次抹除流程没有记录到结果（进程被结束、崩溃或仍在进行）。命令可能已经送达设备；"
                        + "在确认设备状态之前，不要重新扫描或再次尝试。";
            case PHASE_SUCCESS:
                return "设备上次回报 EACS 标记成功。不要重复发送；请以设备重启后的屏幕与系统版本为准。";
            case PHASE_FAILURE:
                return "设备上次报告 EACS 失败（或返回错误）。不要连续重试；先冷却并确认设备状态。";
            case PHASE_UNKNOWN:
                return "上次命令可能已经送达设备，但没有收到明确状态。请等待设备反应；不要重试。";
            case PHASE_NOT_SENT:
                return "上次在发送前就结束了，没有发出抹除命令。排查原因后可以重新开始。";
            default:
                return "";
        }
    }

    /** e.g. {@code 12-22 14:03 · AA:BB:CC:DD:EE:FF · 结果未知}. */
    public String summaryLine(TimeZone zone) {
        return formatTime(startedAt, zone) + " · " + address + " · " + phaseLabel();
    }

    public static String formatTime(long epochMillis, TimeZone zone) {
        SimpleDateFormat format = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
        if (zone != null) format.setTimeZone(zone);
        return format.format(new Date(epochMillis));
    }

    /** Single line, trimmed, bounded; used for both display and storage. */
    public static String sanitizeDetail(String raw) {
        if (raw == null) return "";
        String oneLine = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        while (oneLine.contains("  ")) oneLine = oneLine.replace("  ", " ");
        if (oneLine.length() > MAX_DETAIL_LENGTH) {
            oneLine = oneLine.substring(0, MAX_DETAIL_LENGTH - 1).trim() + "…";
        }
        return oneLine;
    }

    /** Plain-text encoding stored in SharedPreferences (never JSON, never protocol data). */
    public String encode() {
        return FORMAT_VERSION + "\n" + startedAt + "\n" + finishedAt + "\n"
                + oneLine(address) + "\n" + phase + "\n" + oneLine(detail);
    }

    /** Returns null for null/corrupt/unknown input instead of throwing. */
    public static AttemptRecord decode(String encoded) {
        if (encoded == null || encoded.isEmpty()) return null;
        String[] parts = encoded.split("\n", -1);
        if (parts.length != 6 || !FORMAT_VERSION.equals(parts[0])) return null;
        long startedAt;
        long finishedAt;
        try {
            startedAt = Long.parseLong(parts[1]);
            finishedAt = Long.parseLong(parts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        String phase = parts[4];
        if (startedAt <= 0 || finishedAt < 0 || !isValidPhase(phase)) return null;
        if (PHASE_IN_PROGRESS.equals(phase) && finishedAt != 0) return null;
        return new AttemptRecord(startedAt, finishedAt, cleanAddress(parts[3]), phase,
                sanitizeDetail(parts[5]));
    }

    private static boolean isValidPhase(String value) {
        return PHASE_IN_PROGRESS.equals(value) || PHASE_SUCCESS.equals(value)
                || PHASE_FAILURE.equals(value) || PHASE_UNKNOWN.equals(value)
                || PHASE_NOT_SENT.equals(value);
    }

    private static String cleanAddress(String raw) {
        String value = oneLine(raw);
        return value.isEmpty() ? UNKNOWN_ADDRESS : value;
    }

    private static String oneLine(String raw) {
        if (raw == null) return "";
        return raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
    }
}