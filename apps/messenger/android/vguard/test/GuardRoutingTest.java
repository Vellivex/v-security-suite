package app.vguard.firewall;

import android.content.Intent;
import android.os.Handler;
import com.vellivex.messenger.MessengerGuardGate;
import java.util.Collections;
import testsupport.FakeAndroid;

/** Embedded routing behavior using the standalone VGuard suite's Android framework doubles. */
public final class GuardRoutingTest {
    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    public static void main(String[] args) throws Exception {
        FakeAndroid.reset();
        FakeAndroid.packages.install("sample.selected", 12001);
        FakeAndroid.packages.install("sample.other", 12002);
        GuardService service = new GuardService();
        service.onCreate();
        RuleStore.setBlocked(service, "normal", Collections.singleton("sample.selected"));
        Intent start = new Intent().setAction(GuardService.ACTION_START);

        MessengerGuardGate.expires = 0L;
        service.onStartCommand(start, 0, 1);
        require(FakeAndroid.establishCalls == 0, "Starting needs an active Hardened session");
        MessengerGuardGate.expires = System.currentTimeMillis() / 1000 + 600;
        FakeAndroid.consent = false;
        service.onStartCommand(start, 0, 2);
        require(FakeAndroid.establishCalls == 0, "Android consent is required");

        FakeAndroid.consent = true;
        service.onStartCommand(start, 0, 3);
        FakeAndroid.Tun tun = FakeAndroid.latest();
        require(tun.allowed.equals(Collections.singleton("sample.selected")), "Only selected app routed");
        require(!tun.routesPackage("sample.other"), "Unselected app keeps normal networking");
        require(tun.routes.contains("0.0.0.0/0") && tun.routes.contains("::/0"), "Both IP families routed");
        byte[] ipv4 = new byte[42], ipv6 = new byte[64];
        ipv4[0] = 0x45;
        ipv6[0] = 0x60;
        tun.enqueue(ipv4);
        tun.enqueue(ipv6);
        tun.enqueue(new byte[] {0});
        long deadline = System.currentTimeMillis() + 3000L;
        while (GuardService.snapshot().droppedPackets < 3 && System.currentTimeMillis() < deadline) Thread.sleep(5L);
        require(GuardService.snapshot().droppedBytes == 107, "Packets counted as discarded");
        require(GuardService.snapshot().droppedIPv4 == 1 && GuardService.snapshot().droppedIPv6 == 1,
                "Unknown version nibble does not inflate IPv4 or IPv6 counters");
        FakeAndroid.packages.install("sample.recent", 12003);
        FakeAndroid.broadcast(Intent.ACTION_PACKAGE_ADDED, "sample.recent", 12003, false);
        FakeAndroid.broadcast(Intent.ACTION_PACKAGE_ADDED, "sample.recent", 12003, true);
        require(MessengerGuardGate.installs == 1, "Prompt for a new app; do not duplicate for updates");
        require(!tun.routesPackage("sample.recent"), "A new app needs deliberate selection");
        FakeAndroid.drainMain();

        MessengerGuardGate.expires = 0L;
        Handler.runDelayed();
        require(tun.closed && GuardService.snapshot().phase.equals("OFF"), "Receipt expiration closes the VPN");
        service.onDestroy();
        require(MessengerGuardGate.ended == 1, "Interruption reported to host");
        service = new GuardService();
        service.onCreate();
        MessengerGuardGate.expires = System.currentTimeMillis() / 1000 + 600;
        service.onStartCommand(start, 0, 4);
        require(GuardService.snapshot().droppedIPv6 == 0 && GuardService.snapshot().droppedIPv4 == 0,
                "New session starts with no family history");
        service.onStartCommand(new Intent().setAction(GuardService.ACTION_STOP), 0, 5);
        require(GuardService.snapshot().phase.equals("OFF"), "Notification stop closes the VPN");
        service.onDestroy();
        require(MessengerGuardGate.ended == 2, "An external stop must be reported to the host");
        GuardService.forgetAccount();
        require(GuardService.snapshot().droppedBytes == 0 && GuardService.snapshot().error.isEmpty(), "Account cleanup clears counters and status");
        System.out.println("PASS: embedded Guard consent, receipt expiry, selective routing, packet discard and account cleanup");
    }
}
