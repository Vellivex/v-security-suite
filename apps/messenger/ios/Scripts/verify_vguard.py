#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Make each expected native VGuard XCTest result visible and mandatory."""
from pathlib import Path
import json
import re
import subprocess
import sys

EXPECTED = {
    "VGuardToolSessionTests": {
        "testVGuardToolSettingsMigrateWithDeviceSessionWithoutChangingMaximum",
        "testVGuardUnstartedSessionCannotReadWriteOrOpenOnlineTool",
    },
    "VGuardToolRulesTests": {
        "testVGuardToolRulesMigrateAndRejectInvalidForeignOrDamagedSettings",
        "testVGuardEveryToolAndDestinationSelectionIncludingSharedHosts",
        "testVGuardWebResourcesLoginRedirectAndNativeApprovalUseReviewedHosts",
        "testVGuardIndicatorAndUnavailableResultsCloseEveryAffectedTool",
        "testVGuardSignedBundleAllowsDefaultRoutesAndHonoursBlockBeforeLaunch",
        "testVGuardRunningToolPassDoesNotSurviveRevisionAccountOrRequiredListExpiry",
    },
    "VGuardChangeTests": {
        "testVGuardLocationPermissionAndAccuracyReviewWithoutPositionData",
        "testVGuardFiveSecondScanKeepsLocationReversalsAfterBannerDismissal",
        "testVGuardTwelveEventHistoryPrioritisesWarningsThenGapsAndCountsOmissions",
        "testVGuardUnknownLocationAndReplacedScanNeverGenerateFalseGrantAlerts",
        "testVGuardLossOfPhoneAndMessengerLocksSupersedesEarlierChecks",
    },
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
        "testMaximumRequiresComparedTrustedDirectChatForTextAndCalls",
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

# Use the result tree from this invocation, never a total or interleaved
# console output. XCTest names can include an optional module and trailing ().
IDENTIFIER = re.compile(
    r"(?:(Vellivex(?:UI)?Tests)[./])?([A-Za-z_]\w*)/(test\w+)(?:\(\))?"
)


def cases(nodes, bundle=None):
    if not isinstance(nodes, list):
        raise ValueError("Invalid XCTest result tree")
    for node in nodes:
        if not isinstance(node, dict):
            raise ValueError("Invalid XCTest result node")
        kind = node.get("nodeType")
        if not isinstance(kind, str):
            raise ValueError("Missing XCTest result node type")
        if "result" in node and node["result"] != "Passed":
            raise ValueError("Non-passing XCTest result in the current bundle")
        target = bundle
        if kind.casefold().endswith("test bundle"):
            target = node.get("name", "").removesuffix(".xctest")
        if kind == "Test Case":
            if node.get("result") != "Passed":
                raise ValueError("Missing XCTest outcome")
            match = IDENTIFIER.fullmatch(node.get("nodeIdentifier", ""))
            if not match:
                raise ValueError("Unexpected XCTest case identifier")
            module, suite, method = match.groups()
            if module and target and module != target:
                raise ValueError("Conflicting XCTest target")
            actual = target or module
            if actual not in {"VellivexTests", "VellivexUITests"}:
                raise ValueError("Unexpected or missing XCTest target")
            yield actual, suite, method
        yield from cases(node.get("children", []), target)


def verify(tree, phase, extra=()):
    if phase not in {"isolated", "full"} or not isinstance(tree, dict):
        raise ValueError("Invalid validation phase or bundle")
    passed = set(cases(tree.get("testNodes")))
    required = {("VellivexTests", suite, name)
                for suite, methods in EXPECTED.items() for name in methods}
    missing = required - passed
    for key in sorted(required):
        print(phase, "FAIL missing" if key in missing else "PASS", ".".join(key[1:]))
    print(f"VGuard {phase} · {len(required)-len(missing)} of {len(required)} required native tests passed")
    if phase == "isolated" and passed != required:
        raise ValueError("The isolated run must contain exactly the expected VGuard cases")
    if missing:
        raise ValueError("VGuard coverage incomplete")
    for name in extra:
        target = "VellivexUITests" if name == "testEmptySignupAndLocalVault" else "VellivexTests"
        if sum(module == target and case == name for module, _, case in passed) != 1:
            raise ValueError("Missing or ambiguous native coverage " + name)
        print(phase, "PASS", name)


def read_bundle(path):
    if path.suffix != ".xcresult" or not path.is_dir() or path.is_symlink():
        raise ValueError("Missing or invalid current result bundle")
    raw = subprocess.check_output(["xcrun", "xcresulttool", "get", "test-results", "tests",
                                   "--path", str(path)], timeout=90)
    return json.loads(raw)


if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit("Expected current .xcresult bundle and phase")
    verify(read_bundle(Path(sys.argv[1])), sys.argv[2], sys.argv[3:])
