#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Make each expected native VGuard XCTest result visible and mandatory."""
from pathlib import Path
import re
import sys

EXPECTED = {
    "VGuardMaximumEmergencyTests": {
        "testMaximumAllowsArmedEmergencyButHoldsPendingAccountChanges",
        "testMaximumDeniesRemoteStartFreshBeforeAnyRequest",
    },
    "VGuardMaximumDeviceTests": {
        "testMaximumOnlyNormalPINAndNoCapture",
        "testMaximumBlocksLockRemovalAndAccountReplacement",
        "testMaximumRejectsUnstartedMessengerWithSyntheticGrant",
        "testMaximumPreferencePersistsWithoutGrantingAccess",
    },
    "VGuardMaximumTests": {
        "testMaximumRequiresGrantPINNoConflictIdleAndNoAccountChange",
        "testMaximumDeniesAllExceptComparedTrustedText",
        "testMaximumRejectsStaleSessionDeviceRenewalAndLateCallbacks",
        "testMaximumBlocksUnknownDNSProxyAndOffline",
        "testMaximumStaleOrInvalidMonotonicSamplesHoldText",
        "testMaximumInvalidSampleRevokesPreviousPermissionUntilFreshReading",
        "testMaximumDetectsInterfaceProxyAndSamplingBreaks",
        "testMaximumOnlyShowsBoundedPlainText",
    },
    "VGuardCatalogueTests": {
        "testVGuardSignedBundleAndExactDomains",
        "testVGuardRejectsURLsAddressesWildcardsAndOversizedHostnames",
        "testVGuardTamperingTruncationAndExpiredDownloads",
        "testVGuardAntiRollbackAndSerialConflicts",
        "testVGuardStrictSyntaxDatesOrderAndUniqueRows",
        "testVGuardUpdateRequiresConsentAndMatchingGrant",
        "testVGuardUpdateRejectsRedirectsWrongTargetsAndOversize",
    },
    "VGuardWatchTests": {
        "testVGuardHardwareResultNeverCertifiesSystemIntegrity",
        "testVGuardPermissionChangesRefreshRowsWithoutStaleOrRepeatedAlerts",
        "testVGuardProxyReplacementsAndLostRoutesClearHostnameResult",
        "testVGuardPreviewAndNetworkChangesBoundedToForegroundReport",
        "testVGuardProxySnapshotHidesEndpointsAndDoesNotFetchScripts",
    },
    "VGuardPhoneTests": {
        "testUnstartedMessengerCannotOpenVGuardOrReadDeviceState",
    },
    "VGuardReportTests": {
        "testVGuardRequiresCurrentHardenedAndVisibleUnlockedAccountBeforeReading",
        "testVGuardIgnoresStaleDeviceAccountRenewalExpiryAndReplacedScan",
        "testVGuardNoBlanketSafetyResultAndMissingDataIsNeverAPass",
        "testVGuardReviewOnlyForSpecificSignals",
        "testVGuardNoStaleNetworkResultAfterLosingConnectivity",
        "testVGuardProxyChangeAndNotificationVisibility",
        "testVGuardNetworkAndPermissionMatrixKeepsLimitsAndStableRowIDs",
    },
}

# Xcode prints XCTest using Objective-C selectors or Swift method notation.
CASE = re.compile(
    r"^Test [Cc]ase ['\"](?:-\[)?(?:VellivexTests\.)?"
    r"(VGuard\w+Tests)[ .](test\w+)(?:\(\))?\]?['\"] (passed|failed|skipped)\b"
)


def verify(log, phase):
    seen = {}
    for line in log.splitlines():
        match = CASE.match(line.strip())
        if match:
            suite, test, outcome = match.groups()
            seen.setdefault((suite, test), set()).add(outcome)
    required = {(suite, test) for suite, tests in EXPECTED.items() for test in tests}
    passed = 0
    for key in sorted(required):
        results = seen.get(key, set())
        ok = results == {"passed"}
        passed += int(ok)
        summary = "PASS" if ok else "FAIL " + ("/".join(sorted(results)) or "missing")
        print(phase, summary, ".".join(key))
    print(f"VGuard {phase} · {passed} of {len(required)} required native tests passed")
    return passed == len(required) and all(outcomes == {"passed"} for outcomes in seen.values())


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[2] not in {"isolated", "full"}:
        raise SystemExit("Expected test log and isolated or full")
    if not verify(Path(sys.argv[1]).read_text(errors="replace"), sys.argv[2]):
        raise SystemExit("VGuard coverage incomplete")
