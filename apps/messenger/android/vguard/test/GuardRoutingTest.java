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
        tun.enqueue(new byte[42]);
        long deadline = System.currentTimeMillis() + 3000L;
        while (GuardService.snapshot().droppedPackets == 0 && System.currentTimeMillis() < deadline) Thread.sleep(5L);
        require(GuardService.snapshot().droppedBytes == 42, "Packets counted as discarded");
        FakeAndroid.drainMain();

        MessengerGuardGate.expires = 0L;
        Handler.runDelayed();
        require(tun.closed && GuardService.snapshot().phase.equals("OFF"), "Receipt expiration closes the VPN");
        GuardService.forgetAccount();
        require(GuardService.snapshot().droppedBytes == 0 && GuardService.snapshot().error.isEmpty(), "Account cleanup clears counters and status");
        service.onDestroy();
        System.out.println("PASS: embedded Guard consent, receipt expiry, selective routing, packet discard and account cleanup");
    }
}
