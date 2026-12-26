#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
phase=${1:-all}
case "$phase" in
    all)
        bash Scripts/ci.sh prepare
        bash Scripts/ci.sh build
        result=0
        bash Scripts/ci.sh vguard || result=1
        bash Scripts/ci.sh peers || result=1
        bash Scripts/ci.sh test || result=1
        bash Scripts/device.sh || result=1
        exit "$result" ;;
    prepare)
        xcodebuild -version
        swift --version
        python3 Scripts/prepare.py
        exit 0 ;;
    build|vguard|peers|test) ;;
    *) echo "Unknown validation phase" >&2; exit 2 ;;
esac
export CHROME_EXECUTABLE="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
if [[ "$phase" == peers || "$phase" == test ]]; then
    # The pinned Android client includes Java class version 65.
    JAVA_HOME=${JAVA_HOME_21_X64:-${JAVA_HOME_21_arm64:-${JAVA_HOME_21_ARM64:-}}}
    if [[ -z "$JAVA_HOME" ]]; then JAVA_HOME=$(/usr/libexec/java_home -v 21); fi
    export JAVA_HOME
    export PATH="$JAVA_HOME/bin:$PATH"
    java -version
fi
pids=()
cleanup() {
    if [[ "${#pids[@]}" -eq 0 ]]; then return; fi
    for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
    for pid in "${pids[@]}"; do wait "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT
prepare_matrix() {
    local py
    py=$(command -v python3.12 || true)
    if [[ -z "$py" ]]; then
        for candidate in "${RUNNER_TOOL_CACHE:-/Users/runner/hostedtoolcache}/Python"/3.12.*/{x64,arm64}/bin/python3.12; do
            if [[ -x "$candidate" ]]; then py=$candidate; break; fi
        done
    fi
    if [[ -z "$py" ]]; then py=$(command -v python3.13); fi
    "$py" -m venv build/fixture-venv
    build/fixture-venv/bin/python -m pip install --disable-pip-version-check 'matrix-synapse==1.165.0'
    build/fixture-venv/bin/python -IB Scripts/matrix_fixture.py --smoke
}
require_peer_products() {
    # A missing compiler or binary is a setup failure, not a failed message,
    # application launch, or video exchange. Never start a partial peer set.
    local artifact
    for artifact in android-peer.jar peer.sha256 call-android.jar call-json.jar call-stdlib.jar call-swift; do
        if [[ ! -s "build/interop/$artifact" ]]; then
            echo "Missing required simulator peer product: $artifact" >&2
            return 1
        fi
    done
    [[ -x build/interop/call-swift ]] || { echo "Simulator Swift peer is not executable" >&2; return 1; }
}
if [[ "$phase" == peers ]]; then
    result=0
    prepare_matrix >build/synapse-install.log 2>&1 &
    installer=$!
    pids+=("$installer")
    python3 Scripts/interop.py prepare >build/interop.log 2>&1 &
    interop=$!
    pids+=("$interop")
    (
        cd ../../..
        npm install --no-save --no-package-lock --ignore-scripts --no-audit --no-fund playwright@1.65.0
    ) >build/playwright.log 2>&1 &
    npm_pid=$!
    pids+=("$npm_pid")
    wait "$interop" || result=1
    grep -E 'UnsupportedClassVersion|Exception in thread|Java [0-9]+ required|UnsatisfiedLinkError|^PASS |^Verifying ' build/interop.log | cut -c1-280 || true
    tail -22 build/interop.log | cut -c1-350
    wait "$npm_pid" || result=1
    tail -5 build/playwright.log
    wait "$installer" || { tail -30 build/synapse-install.log | cut -c1-400; result=1; }
    grep -F 'PASS two disposable registrations' build/synapse-install.log || result=1
    pids=()
    if [[ -n "${CI:-}" ]]; then
        require_peer_products || exit 1
        test -d ../../../node_modules/playwright || exit 1
        node Scripts/call_media_peer.mjs --self-test || result=1
    fi
    exit "$result"
fi
xcrun simctl list devices available
id=$(xcrun simctl list devices available -j | python3 -c '
import json, sys
runtimes=json.load(sys.stdin)["devices"]
def version(r): return tuple(map(int, r.split("iOS-")[-1].split("-")))
for r in sorted([v for v in runtimes if ".iOS-" in v], key=version, reverse=True):
    for d in runtimes[r]:
        if d["isAvailable"] and d["name"].startswith("iPhone"):
            print(d["udid"])
            sys.exit(0)
sys.exit("No available iPhone Simulator")
')
options=(-project build/Vellivex.xcodeproj -scheme Vellivex -derivedDataPath build/Derived
    -destination-timeout 120 -destination "platform=iOS Simulator,id=$id" -parallel-testing-enabled NO -skipPackageUpdates -jobs 3)
result=0
product=build/Derived/Build/Products/Debug-iphonesimulator/Vellivex.app
if [[ "$phase" == build ]]; then
    echo "Building iPhone app, keyboard and tests"
    xcodebuild "${options[@]}" build-for-testing 2>&1 | tee build/compile.log | awk '
        /^(SwiftDriver |EmitSwiftModule |Ld |CompileAssetCatalog )|: error:|^error:/ {
            line=substr($0,1,360); if (!seen[line]++) { print line; fflush() }
        }' || {
        grep -Ei 'error:|failed|undefined symbol|Exception|unable to' build/compile.log | cut -c1-510 | awk '!seen[$0]++' | head -100 || true
        tail -16 build/compile.log | cut -c1-520
        exit 1
    }
    grep -Eq 'BUILD SUCCEEDED|TEST BUILD SUCCEEDED' build/compile.log
    python3 Scripts/verify_product.py "$product" iPhoneSimulator
    exit 0
fi
# Each run owns a fresh destination. A previous result can never satisfy this phase.
python3 -IB Scripts/test_vguard_results.py
result_dir=$(mktemp -d "$PWD/build/xcresults-$phase.XXXXXX")
bundle="$result_dir/$phase.xcresult"
if [[ "$phase" == vguard ]]; then
    # This phase runs directly after the test build. No peer, sign-in,
    # live account, external service or production test switch is needed.
    xcrun simctl bootstatus "$id" -b >build/vguard-boot.log 2>&1 || {
        tail -10 build/vguard-boot.log
        exit 1
    }
    xcodebuild "${options[@]}" -resultBundlePath "$bundle" -test-timeouts-enabled YES \
        -default-test-execution-time-allowance 90 -maximum-test-execution-time-allowance 120 \
        -only-testing:VellivexTests/VGuardMaximumEmergencyTests \
        -only-testing:VellivexTests/VGuardMaximumTests -only-testing:VellivexTests/VGuardMaximumDeviceTests \
        -only-testing:VellivexTests/VGuardCatalogueTests -only-testing:VellivexTests/VGuardWatchTests \
        -only-testing:VellivexTests/VGuardPhoneTests -only-testing:VellivexTests/VGuardReportTests \
        test-without-building 2>&1 | tee build/vguard.log | awk '
            /^Test Suite .* started|^Test Case .* (started|failed)|: error: |^[[:space:]]*Executed [0-9]+ tests/ {
                print substr($0,1,360); fflush()
            }' || result=1
    # Leave the hosted runner free for the separate disposable peer setup.
    if [[ -n "${GITHUB_ACTIONS:-}" ]]; then xcrun simctl shutdown "$id" || result=1; fi
    python3 -IB Scripts/verify_vguard.py "$bundle" isolated || result=1
    if ((result)); then tail -12 build/vguard.log | cut -c1-380; fi
    exit "$result"
fi
require_peer_products || exit 1
python3 Scripts/interop.py serve >build/loopback.log 2>&1 &
pids+=("$!")
node Scripts/call_media_peer.mjs >build/media-peer.log 2>&1 &
pids+=("$!")
build/fixture-venv/bin/python -IB Scripts/matrix_fixture.py >build/fixture.log 2>&1 &
pids+=("$!")
# Bring the isolated services up before a cold simulator takes the host's resources.
logs=(build/loopback.log build/media-peer.log build/fixture.log)
for index in 0 1 2; do
    log=${logs[$index]}
    for i in {1..160}; do
        if grep -q '^READY' "$log"; then break; fi
        if ! kill -0 "${pids[$index]}" 2>/dev/null; then break; fi
        sleep 1
    done
    grep -q '^READY' "$log" || { tail -10 "$log" | cut -c1-360; result=1; }
done
xcrun simctl bootstatus "$id" -b
for pid in "${pids[@]}"; do
    kill -0 "$pid" 2>/dev/null || { echo 'A test peer stopped during boot'; result=1; }
done
xcodebuild "${options[@]}" -resultBundlePath "$bundle" -test-timeouts-enabled YES -default-test-execution-time-allowance 180 \
    -maximum-test-execution-time-allowance 240 test-without-building 2>&1 | tee build/test.log | awk '
        /^Test Suite .* started|^Test Case .* (started|failed)|: error: |^[[:space:]]*Executed [0-9]+ tests/ {
            print substr($0,1,360); fflush()
        }' || result=1
grep -Ei 'error:|failed|exception|skipped|test [Cc]ase .*passed|Executed .* tests|TEST SUCCEEDED' build/test.log | cut -c1-410 | tail -180 || true
if ((result)); then tail -20 build/test.log | cut -c1-410; fi
required=(
    testPersonalTimerPersistsAndOnlyTheShorterLimitApplies
    testTimedVoiceUsesRevocableMemoryWithoutAFileURL
    testAndroidV2OnlyExposesMediaDuringAuthenticatedInterval
    testEmptySignupAndLocalVault
    testPendingAccessSurvivesRestartAndClearsOnDiscardOrDelivery
    testStandardPhotoAndVoiceAreFreshCopiesWithoutDowngradingHardened
    testStandardVideoPreservesVisibleContentWithoutImplicitAudioOrFallback
    testContactCheckAndReconfirmationAreSeparate
    testContactComparisonRequiredForSealedDeliveryAndRetry
    testHoldToReadIsLocalIndependentAndStaysOnAfterExpiry
    testHoldToReadCannotChangeDuringCaptureOrInBackground
    testMaximumForcesHoldToReadWithoutChangingStandardChoice
    testHoldToReadConcealsTextOnReleaseFocusLossBackgroundOrCapture
    testPinnedWitnessFreshnessIdentityAndCoverage
    testStorageRejectsUnexpectedKeychainProtectionWithoutReplacingSession
    testSwiftInitiatesAndroidReplies
    testAndroidInitiatesSwiftReplies
    testAndroidAttachmentInteroperability
    testAndroidViewOnceInteroperability
    testConferenceRequiresExistingComparisonAndBothPinnedDevices
    testNoGroupOrConferenceBeforeSessionAndOutsideForeground
    testMaximumHoldsGroupsAndConferenceEvenWithComparedContacts
    testAndroidInvitationAndPrivateTicket
    testMalformedOrRelabelledInvitesRejected
    testMembershipPermissionsAndConfirmationAreLive
    testPinnedServiceAndTokenOnly
    testSeatAndDeviceBindingAndFrameShape
    testNoRoomWritesOrUnverifiedParticipants
    testBundledConferenceBootsWithoutACall
    testConfirmedSeatsExchangeOnlyProtectedDeviceKeys
    testDeviceSessionsCannotBeConstructedForDirectRooms
    testStopWakesBlockedReaderAndDropsLateReply
    testAndroidPrivateRosterInteroperability
    testAndroidPrivateRosterSealedDelivery
    testGroupCallVerifiesPairAndRequiresLargerRosterClaim
    testRosterBoundedNamesAndReservations
    testRosterProtectionSurvivesInterruptionsAndStaysLocal
    testRosterAuthenticatesEveryCopyAndDeadline
    testRosterFuturePostWaitsForExactSnapshotAndRetry
    testRosterRevocationAndRejoinNeedFreshConsent
    testRosterDelegatedPermissionsBindReviewedRevision
    testRosterBlockConsumesReplayAndCancelsOutbox
    testRosterMismatchHoldsAcrossExpiryAndRestart
    testRosterReactionOrderingWithdrawalAndExpiredQuotes
    testRosterCallRequiresExactAudienceAndOneSubmission
    testRosterMediaRequiresStrictDescriptorAndFiniteExpiry
    testRosterStoragePressurePreservesQueueAndRevocations
    testRosterHundredSeatsAndIndependentFanout
    testRosterReplayWindowSurvivesReorderingAndRestart
    testRosterMasterKeysAreCanonicalUniqueAndNeverShared
    testSealedGroupQueueSurvivesReopenAndNeverLeaksIntoDirectChat
    testViewOnceRowsDropKeysOnSubmissionAndOpening
    testMarkersSurviveReopenAndAreExclusiveAndRoomScoped
    testReceiptDirectoryCannotBeReplacedByASymlink
    testVideoPlaysOnceAndRevokesMemoryOnCompletion
    testOnlyVerifiedPhotoCanReachProtectedLayer
    testDirectEncryptedExchange
    testGeneratedVoiceFromIPhoneToAndroid
    testProtectedVideoFromAndroidToIPhoneWithLocalEffects
    testGeneratedVoiceFromAndroidToIPhone
    testProtectedVideoFromIPhoneToAndroidWithLocalEffects
    testAnswerVideoWithoutCamera
    testCallOptionsKeepBooleanAndNullTypes

)
python3 -IB Scripts/verify_vguard.py "$bundle" full "${required[@]}" || result=1
tail -10 build/media-peer.log | cut -c1-300
test "$(grep -c 'PASS paired call test' build/media-peer.log)" -ge 5 || result=1
xcrun simctl install "$id" "$product"
xcrun simctl launch "$id" com.vellivex.messenger.iphone
sleep 3
xcrun simctl io "$id" screenshot build/first-run.png
test -s build/first-run.png
xcrun simctl terminate "$id" com.vellivex.messenger.iphone
echo "First launch passed"
exit "$result"
