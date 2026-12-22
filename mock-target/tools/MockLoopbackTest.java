import com.papermo.nearbyerase.mocktarget.MockPeerSession;
import com.papermo.nearbyerase.mocktarget.MockScenarios;
import com.papermo.nearbyerase.protocol.NearbySession;
import com.papermo.nearbyerase.protocol.ProtocolException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Offline JVM loopback test for the Android mock target's protocol code.
 *
 * <p>It runs {@link MockPeerSession} (the same class the Android app uses)
 * against the real test-client half, {@link NearbySession}, over a local TCP
 * socket. No Android/BLE stack is involved; this verifies SRP, HKDF, AEAD,
 * BasicConfig, the gate and every EACS behaviour. It does NOT verify Android's
 * BLE advertising or L2CAP transport.
 *
 * <p>Compile and run from the repository root (Windows PowerShell):
 * <pre>
 * $env:JAVA_HOME="$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0"
 * New-Item -ItemType Directory -Force mock-target\build\loopback-classes | Out-Null
 * $javac = "$env:JAVA_HOME\bin\javac.exe"
 * &amp; $javac -encoding UTF-8 -d mock-target\build\loopback-classes `
 *   app/src/main/java/com/papermo/nearbyerase/protocol/*.java `
 *   mock-target/src/main/java/com/papermo/nearbyerase/mocktarget/MockPeerSession.java `
 *   mock-target/src/main/java/com/papermo/nearbyerase/mocktarget/MockScenarios.java `
 *   mock-target/tools/MockLoopbackTest.java
 * &amp; "$env:JAVA_HOME\bin\java.exe" -Dfile.encoding=UTF-8 -cp mock-target\build\loopback-classes MockLoopbackTest
 * </pre>
 */
public final class MockLoopbackTest {
    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        checkEacs("正常配置 + Success", MockScenarios.Config.NORMAL, MockScenarios.EacsAction.SUCCESS,
                "123456", NearbySession.EraseOutcome.REPORTED_SUCCESS, "NeRDStateEACSSuccess", true);
        checkEacs("正常配置 + Failed", MockScenarios.Config.NORMAL, MockScenarios.EacsAction.FAILED,
                "123456", NearbySession.EraseOutcome.REPORTED_FAILURE, "NeRDStateEACSFailed", true);
        checkEacs("正常配置 + Unexpected", MockScenarios.Config.NORMAL, MockScenarios.EacsAction.UNEXPECTED,
                "123456", NearbySession.EraseOutcome.UNKNOWN, "NeRDStateUnexpected", true);
        checkEacs("正常配置 + Drop", MockScenarios.Config.NORMAL, MockScenarios.EacsAction.DROP,
                "123456", NearbySession.EraseOutcome.UNKNOWN, null, true);
        checkEacs("正常配置 + Error", MockScenarios.Config.NORMAL, MockScenarios.EacsAction.ERROR,
                "123456", NearbySession.EraseOutcome.REPORTED_FAILURE, null, true);
        checkGateRejected("版本3", MockScenarios.Config.VERSION_3, "NeRDVersionKey");
        checkGateRejected("EACS=true", MockScenarios.Config.EACS_TRUE, "NeRDSupportsEACS");
        checkGateRejected("缺OOB", MockScenarios.Config.MISSING_OOB, "NeRDSupportsOOBMessaging");
        checkWrongPin();

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed != 0) System.exit(1);
    }

    private static void checkEacs(String name, MockScenarios.Config config,
                                  MockScenarios.EacsAction action, String pin,
                                  NearbySession.EraseOutcome expectedOutcome,
                                  String expectedState, boolean expectEacs) throws Exception {
        System.out.println(name);
        Outcome out = run(config, action, pin);
        check(out.pairError == null, "pairing did not throw: " + out.pairError);
        check(out.config != null && out.config.audited, "config passes the client gate");
        check(out.erase != null, "eraseOnce returned a result");
        if (out.erase != null) {
            check(out.erase.outcome == expectedOutcome,
                    "outcome is " + expectedOutcome + " (actual " + out.erase.outcome + ")");
            if (expectedState == null) {
                check(out.erase.state == null, "state is null (actual " + out.erase.state + ")");
            } else {
                check(expectedState.equals(out.erase.state),
                        "state is " + expectedState + " (actual " + out.erase.state + ")");
            }
        }
        check(logCount(out, "收到 EACS 命令") == (expectEacs ? 1 : 0),
                "one EACS command reached the mock target");
        check(logCount(out, "收到 BasicConfig 请求") == 2,
                "BasicConfig was read twice (pair + pre-erase)");
        check(out.peerError == null, "mock peer finished cleanly: " + out.peerError);
        check(!out.hasUnexpectedSessionError, "no protocol/crypto/session error in mock logs");
        check(logCount(out, "M3 验证码校验失败") == 0, "no failed PIN check");
    }

    private static void checkGateRejected(String name, MockScenarios.Config config,
                                          String expectedReasonToken) throws Exception {
        System.out.println("门禁拒绝：" + name);
        Outcome out = run(config, MockScenarios.EacsAction.SUCCESS, "123456");
        check(out.pairError == null, "pairing and BasicConfig read did not throw");
        check(out.config != null && !out.config.audited, "config fails the client gate");
        check(out.config != null && out.config.auditReasons.toString().contains(expectedReasonToken),
                "audit reason mentions " + expectedReasonToken + " (actual " + out.config.auditReasons + ")");
        check(out.erase != null && out.erase.outcome == NearbySession.EraseOutcome.NOT_SENT,
                "eraseOnce returns NOT_SENT");
        check(logCount(out, "收到 EACS 命令") == 0, "no EACS command reached the mock target");
        check(out.peerError == null, "mock peer finished cleanly: " + out.peerError);
        check(!out.hasUnexpectedSessionError, "no protocol/crypto/session error in mock logs");
    }

    private static void checkWrongPin() throws Exception {
        System.out.println("错误验证码");
        Outcome out = run(MockScenarios.Config.NORMAL, MockScenarios.EacsAction.SUCCESS, "000000");
        check(out.pairError != null, "pairing throws for a wrong PIN");
        check(out.pairError != null && out.pairError.contains("验证码"), "error is user-facing: " + out.pairError);
        check(out.erase == null, "no EACS phase after a failed pairing");
        check(logCount(out, "M3 验证码校验失败") == 1, "mock served pairing error 0x02");
        check(out.peerError == null, "mock peer finished cleanly: " + out.peerError);
        check(!out.hasUnexpectedSessionError, "no protocol/crypto/session error in mock logs");
    }

    // ------------------------------------------------------------------ harness

    private static final class Outcome {
        NearbySession.ConfigResult config;
        NearbySession.EraseResult erase;
        String pairError;
        Throwable peerError;
        List<String> logs = Collections.emptyList();
        boolean hasUnexpectedSessionError;
    }

    private static Outcome run(MockScenarios.Config config, MockScenarios.EacsAction action, String pin)
            throws Exception {
        final Outcome out = new Outcome();
        final List<String> logs = Collections.synchronizedList(new ArrayList<>());
        out.logs = logs;

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread peer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    MockPeerSession session = new MockPeerSession(
                            socket.getInputStream(), socket.getOutputStream(), config, action,
                            new MockPeerSession.Listener() {
                                @Override
                                public void log(String message) {
                                    logs.add(message);
                                }

                                @Override
                                public void onEacsReceived(int sessionCount) {
                                    logs.add("EACS_COUNTER=" + sessionCount);
                                }
                            });
                    session.run();
                } catch (IOException e) {
                    out.peerError = e;
                } catch (RuntimeException e) {
                    out.peerError = e;
                }
            }, "mock-peer");
            peer.setDaemon(true);
            peer.start();

            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                client.setSoTimeout(20000);
                NearbySession.Listener listener = new NearbySession.Listener() {
                    @Override
                    public void log(String message) {
                        // Client-side log is intentionally not printed here.
                    }

                    @Override
                    public String requestPin() {
                        return pin;
                    }

                    @Override
                    public void onConfig(NearbySession.ConfigResult result) {
                        out.config = result;
                    }
                };
                NearbySession session = new NearbySession(client.getInputStream(), client.getOutputStream(), listener);
                try {
                    out.config = session.pairAndReadConfig();
                    out.erase = session.eraseOnce();
                } catch (ProtocolException e) {
                    out.pairError = e.getMessage();
                } finally {
                    session.wipeSecrets();
                }
            }
            peer.join(15000);
            if (peer.isAlive()) {
                out.peerError = new AssertionError("mock peer thread did not exit");
                peer.interrupt();
            }
        }

        synchronized (logs) {
            for (String line : logs) {
                if (line.contains("会话异常") || line.contains("协议/加密错误")) {
                    out.hasUnexpectedSessionError = true;
                }
            }
        }
        return out;
    }

    private static int logCount(Outcome out, String token) {
        int count = 0;
        synchronized (out.logs) {
            for (String line : out.logs) {
                if (line.contains(token)) count++;
            }
        }
        return count;
    }

    private static void check(boolean condition, String what) {
        if (condition) {
            passed++;
            System.out.println("  ok   " + what);
        } else {
            failed++;
            System.out.println("  FAIL " + what);
        }
    }
}
