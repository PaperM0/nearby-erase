package com.papermo.nearbyerase.mocktarget;

/**
 * Switchable behaviour of the mock target.
 *
 * <p>Both scenarios are snapshotted when an L2CAP client connects. Changing a
 * scenario while a session is open does not affect that session; reconnect to
 * apply the new choice. The activity shows the current selection on the two
 * scenario buttons.
 */
public final class MockScenarios {
    private MockScenarios() {
    }

    /** BasicConfig profile returned for {@code _bsCf} requests. */
    public enum Config {
        NORMAL("正常", "RecoveryMenu / v2 / Messaging=true / OOB=true / EACS=false / "
                + "NeRDSupportsErase=true / NeRDEraseEnabled=false / NeRDModel=MockTarget（客户端门禁应通过）"),
        VERSION_3("版本3", "NeRDVersionKey=3（客户端门禁应拒绝，且不应发送 EACS）"),
        EACS_TRUE("EACS=true", "NeRDSupportsEACS=true（客户端门禁应拒绝，且不应发送 EACS）"),
        MISSING_OOB("缺OOB", "不返回 NeRDSupportsOOBMessaging（客户端门禁应拒绝，且不应发送 EACS）");

        public final String label;
        public final String description;

        Config(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public Config next() {
            Config[] all = values();
            return all[(ordinal() + 1) % all.length];
        }
    }

    /** Behaviour after an {@code osrEventID} / {@code NeRDCommandEACS} event. */
    public enum EacsAction {
        SUCCESS("Success", "加密回报 NeRDStateEACSSuccess"),
        FAILED("Failed", "加密回报 NeRDStateEACSFailed"),
        UNEXPECTED("Unexpected", "加密回报 NeRDStateUnexpected"),
        DROP("Drop", "收到 EACS 后直接断开，不回报状态"),
        ERROR("Error", "加密回报错误 {_ec:1, _em:\"mock rejected\"}");

        public final String label;
        public final String description;

        EacsAction(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public EacsAction next() {
            EacsAction[] all = values();
            return all[(ordinal() + 1) % all.length];
        }
    }
}
