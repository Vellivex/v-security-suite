#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
phase=${1:-all}
case "$phase" in
    all)
        bash Scripts/ci.sh prepare
        bash Scripts/ci.sh build
        bash Scripts/ci.sh vguard
        bash Scripts/ci.sh peers
        result=0
        bash Scripts/ci.sh test || result=1
        bash Scripts/device.sh || result=1
        exit "$result" ;;
    prepare)
        xcodebuild -version
        swift --version
        python3 -B Scripts/test_personal.py
        python3 -B Scripts/verify_android.py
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
# Disposable test credentials never enter project, build or release assets.
unset MESSENGER_LOCAL_TURN_FIXTURE
relay_dir=
pids=()
cleanup() {
    if [[ "${#pids[@]}" -gt 0 ]]; then
        for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
        for pid in "${pids[@]}"; do wait "$pid" 2>/dev/null || true; done
    fi
    if [[ -n "$relay_dir" ]]; then
        rm -f "$relay_dir/peer.json"
        rmdir "$relay_dir" || true
    fi
}
trap cleanup EXIT
local_relay() {
    relay_dir=$(mktemp -d "${TMPDIR:-/tmp}/vellivex-rtc.XXXXXXXX")
    export MESSENGER_LOCAL_TURN_FIXTURE="$relay_dir/peer.json"
    ./build/turn-peer >build/turn.log 2>&1 &
    local pid=$!
    pids+=("$pid")
    for retry in {1..20}; do
        if grep -q '^READY' build/turn.log && [[ -s "$MESSENGER_LOCAL_TURN_FIXTURE" ]]; then return 0; fi
        if ! kill -0 "$pid" 2>/dev/null; then break; fi
        sleep 1
    done
    echo "The local-only media relay did not start." >&2
    head -2 build/turn.log | cut -c1-170 >&2
    return 1
}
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
    (
        # The Intel runner no longer bundles Go. Keep the verified test compiler
        # local to the generated project and outside the Xcode target.
        if [[ -n "${CI:-}" ]]; then
            python3 -B - <<'PYTHON'
import platform, sys
sys.path.insert(0, "Scripts")
from prepare import fetch, tree, run
arch, checksum = {
    "x86_64": ("amd64","2fe7122cfcb50fd1e41e804402900c9ff142bd00aa9e4ffaa0de4f0340b0b5e6"),
    "arm64": ("arm64","8b4ad658d0e26c675a8ea1577dd19720e0abaa71d1b74745fb780e271889674d")
}[platform.machine()]
name = "go1.26.12.darwin-"+arch+".tar.gz"
archive = fetch(name,"https://go.dev/dl/"+name,checksum)
run("tar","-xzf",archive,"-C",tree("fixture-toolchain"))
PYTHON
            export GOROOT="$PWD/build/fixture-toolchain/go"
            export PATH="$GOROOT/bin:$PATH"
        fi
        export GOTOOLCHAIN=local
        export CGO_ENABLED=0
        cd Scripts/TurnFixture
        go version
        go mod download
        go mod verify
        go build -mod=readonly -buildvcs=false -trimpath -p 2 -o ../../build/turn-peer .
    ) >build/relay-build.log 2>&1 &
    relay_build=$!
    pids+=("$relay_build")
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
    wait "$relay_build" || { tail -12 build/relay-build.log | cut -c1-250; result=1; }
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
        local_relay
        node Scripts/call_media_peer.mjs --self-test || result=1
    fi
    exit "$result"
fi
# Launch the disposable server in isolation. Concurrent simulator boot, Synapse
# imports and a browser launch can starve one another on small Intel runners.
# Only retry a failed startup, before the XCTest process or its users exist.
matrix_ready=0
start_matrix() {
    local pid
    build/fixture-venv/bin/python -IB Scripts/matrix_fixture.py >build/fixture.log 2>&1 &
    pid=$!
    pids=("$pid")
    for i in {1..200}; do
        if grep -q '^READY' build/fixture.log && kill -0 "$pid" 2>/dev/null; then
            matrix_ready=1
            echo 'Disposable messaging server ready'
            return 0
        fi
        if ! kill -0 "$pid" 2>/dev/null; then break; fi
        sleep 1
    done
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
    pids=()
    grep -E '^Disposable Synapse ' build/fixture.log | cut -c1-120 || true
    return 1
}
if [[ "$phase" == test ]]; then
    start_matrix || echo 'Retrying disposable server startup after simulator boot'
fi
xcrun simctl list devices available
# Select a small phone, with a second installed runtime for a stalled cold boot.
# Never shut down a simulator the owner was using and never retry an assertion.
id=$(python3 - "$phase" <<'PYTHON'
import json, os, subprocess, sys
command = ["xcrun", "simctl"]
devices = json.loads(subprocess.check_output(command + ["list","devices","available","-j"],timeout=45))["devices"]
choices = []
for runtime, group in devices.items():
    if ".iOS-" not in runtime:
        continue
    version = tuple(map(int,runtime.split("iOS-")[-1].split("-")))
    if version < (17,0):
        continue
    for phone in group:
        if not phone["isAvailable"] or not phone["name"].startswith("iPhone"):
            continue
        name = phone["name"]
        size = {"iPhone 16e":0, "iPhone SE (3rd generation)":1, "iPhone 16":2, "iPhone 17":3}.get(name,4)
        choices.append((version,size,name,phone["udid"],phone["state"]))
choices.sort(key=lambda row:(row[0] != (26,2),row[0][0] != 26,row[1],row[0],row[2]))
if not choices:
    sys.exit("No compatible iPhone Simulator")
if sys.argv[1] == "build":
    print(choices[0][3])
    sys.exit(0)
first = choices[0]
alternate = next((row for row in choices[1:] if row[0] != first[0]),None)
candidates = [first] + ([alternate] if alternate else choices[1:2])
for version, _, name, uid, state in candidates:
    print("Starting",name,"iOS",".".join(map(str,version)),file=sys.stderr,flush=True)
    try:
        subprocess.run(command+["bootstatus",uid,"-b"],stdout=subprocess.DEVNULL,check=True,timeout=400)
        print(uid)
        sys.exit(0)
    except (subprocess.CalledProcessError,subprocess.TimeoutExpired):
        print("iOS failed to finish booting on this simulator",file=sys.stderr,flush=True)
        if os.environ.get("GITHUB_ACTIONS") == "true" and state == "Shutdown":
            try:
                subprocess.run(command+["shutdown",uid],timeout=30,stdout=subprocess.DEVNULL)
            except subprocess.TimeoutExpired:
                pass
sys.exit("Neither simulator finished booting")
PYTHON
)
options=(-project build/Vellivex.xcodeproj -scheme Vellivex -derivedDataPath build/Derived
    -destination "platform=iOS Simulator,id=$id" -parallel-testing-enabled NO -skipPackageUpdates -jobs 3)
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
        -only-testing:VellivexTests/VGuardToolSessionTests \
        -only-testing:VellivexTests/VGuardToolRulesTests \
        -only-testing:VellivexTests/VGuardChangeTests \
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
if [[ "$matrix_ready" != 1 ]]; then
    start_matrix || { echo 'Disposable server startup failed twice' >&2; exit 1; }
fi
local_relay
python3 Scripts/interop.py serve >build/loopback.log 2>&1 &
pids+=("$!")
node Scripts/call_media_peer.mjs >build/media-peer.log 2>&1 &
pids+=("$!")
# Keep browser media and the JVM off the host during simulator startup.
logs=(build/fixture.log build/turn.log build/loopback.log build/media-peer.log)
for index in 0 1 2 3; do
    log=${logs[$index]}
    for i in {1..160}; do
        if grep -q '^READY' "$log"; then break; fi
        if ! kill -0 "${pids[$index]}" 2>/dev/null; then break; fi
        sleep 1
    done
    grep -q '^READY' "$log" || { tail -10 "$log" | cut -c1-360; result=1; }
done
for pid in "${pids[@]}"; do
    kill -0 "$pid" 2>/dev/null || { echo 'A test peer stopped before the exchange'; result=1; }
done
xcodebuild "${options[@]}" -resultBundlePath "$bundle" -only-testing:VellivexTests -test-timeouts-enabled YES -default-test-execution-time-allowance 180 \
    -maximum-test-execution-time-allowance 240 test-without-building 2>&1 | tee build/test.log | awk '
        /^Test Suite .* started|^Test Case .* (started|failed)|: error: |^[[:space:]]*Executed [0-9]+ tests/ {
            print substr($0,1,($0 ~ /CallMediaPeerTests.swift:.*: error: / ? 550 : 360)); fflush()
        }' || result=1
grep -Ei 'error:|failed|exception|skipped|test [Cc]ase .*passed|Executed .* tests|TEST SUCCEEDED' build/test.log | cut -c1-410 | tail -180 || true
if ((result)); then tail -20 build/test.log | cut -c1-410; fi
required=(
    testAndroidSignalsRequireAuthenticatedOrderedDirection
    testExpiredOrForwardedInviteIgnored
    testTurnGrantRequiresShortLivedApprovedURIs
    testAnswerAndMediaSetupHaveIndependentBoundedClocks
    testAnswerDeadlineSurvivesWallClockChanges
    testExplicitPermissionBeforePreviewOrCall
    testOnlyRelayCallsCanClaimNoDirectRouteWasAttempted
    testPrecallConsentMatrix
    testPinnedPageIncludesWebKitTransformsAndNoRemoteScripts
    testCallUsesAuthenticatedSignalingAndEncryptedRoom
    testCancellationDuringCreateNeverPostsAnInvitation
    testLostReceiptRetriesTheIdenticalSealedPacket
    testPollRetryKeepsPositionAndImmediateAccountChecks
    testTurnRefreshRechecksContactAndNeverRetriesARefusal
    testNoFallbackOrMediaInvitationAfterRelayRefusal
    testConnectedTimeExcludesRingingAndSurvivesReconnect
    testAudioControlsOnlyActOnTheCurrentBuiltInRoute
    testCleanupRetiresOnlyTheExistingInvitationOnce
    testAcknowledgedWorkerStartupAndBoundedFailureBeforeCapture
    testGeneratedVoiceFromIPhoneToAndroid
    testProtectedVideoFromAndroidToIPhoneWithLocalEffects
    testGeneratedVoiceFromAndroidToIPhone
    testProtectedVideoFromIPhoneToAndroidWithLocalEffects
    testAnswerVideoWithoutCamera
    testCallOptionsKeepBooleanAndNullTypes
    testOldPreferencesRetainEffectsAndCorruptionCannotRemoveRelayPolicy
    testCallAlertRequiresLiveInvitationAndProtectionState
    testShortLocalAlertDecodesWithoutStartingPlayback
    testMaximumOnlyAcceptsRelayForVoiceVideoAndCameraOffAnswers
    testRequiredRelayNeverAttemptsDirectOrSendsWithoutGrant
    testValidGrantAllowsOneInvitationAndPolicyChangeStopsReuse
    testBundledProbeIsPinnedAndCannotLoadExternalScripts
    testRelayTestNeedsLiveConsentAndNoStaleSettingsCanStartIt
    testProbeRequiresTwoRelaySelectionsAndAudioBothWaysThenStopsBothPeers
    testOnlyMostRecentCheckCanEnableARelayCall
    testSettingsCheckCannotIssueAnInvitationOrReplaceTheCallGrant
    testProbeSplitsOnlyAnAdvertisedPairAtOneEndpoint
    testRelayTransportHintExpiresAndNeverCrossesNetworkChanges
    testRouteHintsAreFixedAndCannotMislabelDirectCalls
    testProbeProgressAndBackupRouteAreStrictlyBounded
    testServiceRetryStartsAndClearsWithoutMediaOrSignallingChanges
    testCallShortcutsAreOptInBoundedAndForgetOnChange
    testCallLinksNeverAdmitNewUnverifiedBlockedOrExpiredRooms
    testDataSavingAffectsOnlyVideoAndPreservesRelayChoice
    testAndroidDirectCallLinksResolveBothDirections
    testSelectedDayOwnsTheMorningAfterAndEndIsExclusive
    testLocalDaytimeAndRepeatedOrSkippedHour
    testOptThroughCannotOverrideSilentGroupExclusionOrMaximum
    testOlderChoicesMigrateAndScheduleStaysAccountBound
    testAccountDefaultsAndIndependentCallChoices
    testMalformedOrUnsupportedChoiceNeverDecodesAsOriginal
    testReceiptLapsePreservesSelectionsButPermitsExplicitRemoval
    testMediaReviewRequiresMatchingBaselineAndActiveAccess
    testCameraOffOnlyExemptsTheUnusedCameraTreatment
    testStudioPresetsAndSingleItemOriginalConsent
    testGlobalRecordingPreferencesRequireAccountReview
    testSavedChoicesFollowKeychainSessionAndAreErasedOnSignOut
    testConferenceRequiresExistingComparisonAndBothPinnedDevices
    testNoGroupOrConferenceBeforeSessionAndOutsideForeground
    testMaximumHoldsGroupsAndConferenceEvenWithComparedContacts
    testAndroidInvitationAndPrivateTicket
    testMalformedOrRelabelledInvitesRejected
    testMembershipPermissionsAndConfirmationAreLive
    testPinnedServiceAndTokenOnly
    testTwentyDistinctSeatsOnlyFromReviewedRoster
    testSeatAndDeviceBindingAndFrameShape
    testNoRoomWritesOrUnverifiedParticipants
    testBundledConferenceBootsWithoutACall
    testConfirmedSeatsExchangeOnlyProtectedDeviceKeys
    testDeviceSessionsCannotBeConstructedForDirectRooms
    testStopWakesBlockedReaderAndDropsLateReply
    testAllTwentyFourGameHeadersRoundTripAndRejectTamperedDescriptions
    testDailyUTCRotationCourseAndParticipantLimits
    testSportsRejectTimeoutsOffTableInputsAndPrematureReactions
    testPhysicsAllowWinningShotsOnBothRailsAndVaryBySeed
    testCardsQuizAndFleetReproduceOnTheSameCourse
    testHockeyStepsAreBoundedAndFinalResultFreezesThePuck
    testInitialChessTreeAndCheckmate
    testCastleEnPassantPromotionAndDraw
    testChessRequiresStrictlyExtendedTwoSidedHistory
    testDrawingsRejectEmptyDuplicateAndSelfVotes
    testHostCanRevealExactlyOnceAfterPredictions
    testRoomPuzzlesAndPartyOptions
    testEnglishPlansRequireOneFutureDateAndOneTime
    testClockChangesNeedManualReview
    testPrivateImportsAreBoundedCleanAndUnchecked
    testPlannerRejectsCorruptAndConflictingSaves
    testPrivateHabitsNeverShareAndOneCheckPerDate
    testAndroidPlanRowsAndIndependentChanges
    testDatedShareMaintainsInstantAndDoesNotCopyLocalFlags
    testOriginalCourseMatchesAndroidSeedAndRejectsLateShots
    testAndroidGameHeadersBoundsAndMessageOwnership
    testBoardRequiresLegalAlternatingExtensions
    testTournamentTiesPlayerOrderAndBounds
    testTrophiesCountOnlyCompletedDistinctPlayers
    testOneTimeRemindersRespectCyclesAndAreRevokedOnEditOrDelete
    testInvoiceProjectionExcludesNotesIdentifiersAndSettlementFlags
    testDraftWarningsAreCategoricalAndCleaningPreservesAmbiguousLinks
    testNotificationIsGenericPassiveAndNeverRepeats
    testA4PDFPaginatesLongTermsWithoutPersonalMetadata
    testPriorArchiveDecodesAndCustomisationKeepsPrivateEntries
    testIntegerPenceOnlyAndNoSplitRoundingLoss
    testBillCreatesOneExpenseAndAdvancesFromOriginalAnchor
    testRejectedEditsAndOneTimePaymentsAreAtomic
    testQuoteConversionOmitsPrivateNotesAndNumbersNeverRepeat
    testWorkAndDocumentsRejectInvalidValues
    testCalendarUsesAnchoredLocalDatesWithoutChangingWirePlans
    testOnlySmallRenderedPhotoPreviewsEnterPrivateMemories
    testNoRequestWithoutConsentAndAuthorisationAndNoRedirects
    testArticlesAreFixedOriginWithoutTrackingOrPathEscapes
    testNewestMatchingAtomUpdateWinsAndStaleOrFutureResultsAreExcluded
    testTopicLabelsAndRSSDoNotTurnUnrelatedStoriesIntoWarnings
    testEmptyMalformedOversizedOrExternalDocumentsFailClosed
    testPrivateRosterTimerLimitsAndUnits
    testMemberMentionsCheckCurrentMembershipAndUTF8Limit
    testAndroidPrivateRosterInteroperability
    testAndroidPrivateRosterSealedDelivery
    testAndroidRosterLifetimeExpiresWithoutExtendingEarlierMessages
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
    testAuthenticatedAndroidHistoryWithUnicodeAndClosedMedia
    testHistoryNeverAcceptsPartialOrDifferentAccount
    testHistoryMultipleSegmentsAndUniqueRows
    testHistorySelectionStaysBoundToEveryReviewedChat
    testHistoryRequiresComparedPermanentText
    testExactNamesAndAndroidLinks
    testProfileRevisionAndLinkReplacement
    testContactCheckAndReconfirmationAreSeparate
    testDirectEncryptedExchange
    testIdentityContinuity
    testOnlyFirstContactGetsIdentityException
    testRejectsRawTextAndWrongAudience
    testTimerReferencesRequireCurrentCreatorState
    testRecoveryRequiresTheOriginalStoreAndBoundCutoff
    testServiceClientNeverAcceptsAnAlternateHomeserver
    testSwiftInitiatesAndroidReplies
    testAndroidInitiatesSwiftReplies
    testBoundHandshakeAndOutOfOrder
    testCrossRoomAndNoDowngrade
    testDeviceEncodingAndCanonicalJSON
    testWallpaperRejectsStaleAccountChangedPairAndUnreviewedImage
    testAndroidAndIPhoneAcceptEachOthersContactCards
    testContactCardChecksOppositeSideAndLiveSelectionOnly
    testConcealedMessageSearchNeverInspectsBodyOrRevealsMatches
    testOnlyOriginalAuthorCanEditAndRepliesDoNotQuoteSource
    testEmojiChangesArePerAuthorAndRequireRealBooleans
    testSharedPinsFollowAndroidLimitRemovalAndDuration
    testDisappearingMessagesAndProtectedPackagesNeverBecomePermanentControls
    testForwardRechecksVisibleRevisionAndCannotCopySourceMetadata
    testSearchFiltersUseCurrentRevisionAndNeverMatchTemporaryOrClosedRows
    testDraftRevisionCannotClearALaterIdenticalEditAndExpiresAfterThirtyMinutes
    testDraftLimitTimerPackagesBlockingAndUntrustedRooms
    testOnlyDistinctVerifiedRecipientsAndNoExtraCopyOfCurrentContact
    testQueuedCopiesAreAtomicAndCannotLengthenSourceOrRecipientTimer
    testPinUnreadAndArchiveSurviveAccountReopenAndNeverRevealBlockedContacts
    testSweepRotatesFourVerifiedRoomsAcrossFailuresAndResetsBySession
    testSweepExcludesAmbiguousBlockedUntrustedAndMaximumRooms
    testNewDirectDeliverySetsUnreadOnceAndPreservesArchiveAndManualMarks
    testSweepArrivalExcludesReplayExpiredOwnAndClosedRows
    testSealedLocalHistoryDeletionAndNoStaleWrites
    testStorageRejectsUnexpectedKeychainProtectionWithoutReplacingSession
    testInterruptedCleanupResumesWithoutSessionAndCannotRemoveDifferentAccount
    testOnlyReceiptRoutesCanUseTheAnonymousCredential
    testSignedInAndAnonymousRoutesAreSeparate
    testFixRespectsAndroidPrecisionUncertaintyAndPermissionChanges
    testLocationCardsUseSealedExpiryAndNeverBecomeTextOrForwardTargets
    testRejectsExtraFieldsLinksOutOfRangeAndInvalidDurations
    testScheduledTextStagedOnceWithoutManualRetry
    testForegroundOnlyScheduleRequiresExplicitChoiceTrustedRoomAndCurrentSession
    testSeparateTextReservationCannotUseLongerRecipientTimer
    testScheduleUsesOnlyEncryptedAccountStorage
    testForegroundDraftRotationKeepsRoomOrder
    testScheduleReservationPersistsBeforeOneAttempt
    testScheduleEditCancellationAndStaleSnapshots
    testScheduleRejectsChangedContactSessionOrTimer
    testScheduleDeadlineClockReversalAndAmbiguousMinutes
    testScheduleRejectsUnsupportedPayloadsAndDuplicateStorageIDs
    testEachRecipientGetsIndependentEncryptedFileAndShorterApplicableTimer
    testContactCodeChecksEverySignedKey
    testSignedLogTamperRollbackAndRevocation
    testPinnedWitnessFreshnessIdentityAndCoverage
    testHardenedPassCannotMoveAccountsOrOutliveExpiry
    testCaptureRequiresExplicitReturnAndNormalPIN
    testEmergencyOnlyAtLockWithHardenedAndPersistsFailure
    testLockoutSurvivesRestartAndUnreadableKeychainStaysClosed
    testReplacementNeedsNamedAuthorizationAndConfirmation
    testPINAndShuffleBounds
    testBiometryRequiresPINForChangesAndInvalidatesOnNewPIN
    testBiometryBlocksStaleMatchesCaptureAndBackground
    testBiometrySheetIsShieldedAndErasureRevokesGrant
    testBiometryRespectsPINRetryHoldAndCanBeRevoked
    testMaximumOnlyNormalPINAndNoCapture
    testMaximumBlocksLockRemovalAndAccountReplacement
    testMaximumRejectsUnstartedMessengerWithSyntheticGrant
    testMaximumPreferencePersistsWithoutGrantingAccess
    testInventoryValidatesEveryIDAndSanitizesDisplayMetadata
    testRemovalRefetchesBeforeBothPostsAndChecksAfterwards
    testCurrentDeviceAndInvalidInputsCannotSubmit
    testAccountAndSessionChangesOrExpiryDiscardChallenge
    testMissingTargetChangedOwnerOrCancelledRequestCannotAdvance
    testNoFalseSuccessOrReplayAfterLostOrConflictingResponse
    testUnsupportedServerOrMalformedChallengeLeavesNoRemovalAuthority
    testNotesKeepOnlyEncryptedAccountDataAndRejectStaleChanges
    testNotesBoundTextCountExpiryAndClockChanges
    testNotesNeverOpenBeforeSignIn
    testEmergencyCommitsBeforePurgeAndResumesWithoutAuth
    testRevocationAfterExpiryDoesNotTriggerErase
    testEnrollmentAmbiguityOnlyChecksStatus
    testCloseRequiresConsentAndNeverReplaysACode
    testIncompletePurgeRetainsReceiptAndSkipsExecuteUntilFinished
    testSameEmailRequiresExplicitCapabilityAndNoEmergencyTicket
    testReplacementUsesDistinctConsentAndSurvivesLostResponse
    testReplacementRefusesUnmarkedStatusAndPermitsCorrectionAfterExplicitRefusal
    testReplacementRechecksEntitlementBeforeIssuingOrConfirmingACode
    testHoldToReadIsLocalIndependentAndStaysOnAfterExpiry
    testMaximumForcesHoldToReadWithoutChangingStandardChoice
    testHoldToReadConcealsTextOnReleaseFocusLossBackgroundOrCapture
    testHoldToReadCannotChangeDuringCaptureOrInBackground
    testMaximumAllowsArmedEmergencyButHoldsPendingAccountChanges
    testMaximumDeniesRemoteStartFreshBeforeAnyRequest
    testDecoyNeverOpensAccountOrRunsEmergencyAndRelocksOnCapture
    testDecoyPreservesTheNormalPINRetryLimitAcrossRelaunch
    testDecoyNeedsStableEntitledOwnerToSetButStillWorksAfterExpiry
    testDecoyMustDifferFromBothPinsAndDisablingAppLockRemovesIt
    testLegacyLockAndInvalidDecoyRecords
    testReviewRoundTripsKeepChatsLockedUntilExplicitUnlock
    testReviewClearsOnCaptureLockRevocationAndAccountChanges
    testReviewExpiresAfterTenMinutesAndLimitsSystemShortcuts
    testReviewCannotBypassDecoyOrNormalPINPolicy
    testKeyboardPreservesOptInAfterExpiryButRequiresSameLiveOwnerToEnable
    testScreenshotLocksOpenSessionAndNeverActsOnLockedOrDecoyScreens
    testShuffledEmailCodeStillNeedsASeparateNormalPINAndConsent
    testPrivateChatNeedsTheSameAccountForBothPINAndConfirmation
    testPrivateGroupSurvivesExpiryAndCannotOverrideGlobalSettings
    testClipboardExpiryOnlyClearsOnceAtDeadline
    testStaleTimerAndAnotherAppsNewCopyArePreserved
    testCaptureClearRetriesIfSystemDefersIt
    testDeferredRemovalNeverTouchesAnotherCopyAndInvalidClockFailsClosed
    testCopyRequiresEveryGuard
    testSelectionValidatesExactUTF16BoundariesAndDraft
    testEveryUTF16CutOfJoinedEmojiFlagsAccentsAndLineBreaks
    testReadDragReachesLastLineAndReverses
    testReadCancellationRequiresANewPress
    testReadWindowCaptureAndExactContentChanges
    testPrivateResponderCopyAndCutRequireSuccessfulTransfer
    testEditedDraftIsNotCutAndPredictionAndDragAreDisabled
    testMaximumAcceptsOnlyOneCurrentSignedInDevice
    testMaximumRechecksAtFourMinutesAndClosesAtFive
    testMaximumDropsDeviceProofOnRouteChangeOrStaleReading
    testKeychainRoundTripUsesAnIsolatedService
    testNoticeContainsNoConversationOrInlineActions
    testEveryLanguageAndPageFitsExtensionAndKeepsEveryKey
    testPrintablesAndMultiScalarEmojiAreSingleKeys
    testShuffleCadenceAndPageSwitching
    testFixedLayoutDoesNotMoveOrChangeDuringConcealment
    testOldAppLockRecordRoundTripsWithoutAChatPreference
    testGlobalOptionDominatesEveryRoomAndPreservesExistingOptIns
    testMalformedKeysFailClosedAndLimitDoesNotRemoveAnotherPreference
    testTypingMaterialSeparatesRoomTypeDeviceUserAndFieldBoundaries
    testCredentialsStayOnTheirOwnRoute
    testRollbackAndMalformedIntroductionCannotReactivateAnOldDestination
    testTimedPayloadBoundsAndControlSeparation
    testRecoveredDepositCheckpointRejectionAndLostAck
    testContactComparisonRequiredForSealedDeliveryAndRetry
    testPendingAccessSurvivesRestartAndClearsOnDiscardOrDelivery
    testViewOnceRowsDropKeysOnSubmissionAndOpening
    testExpiredPendingTextReleasesTheComposerAndRemovesTheDeposit
    testPersonalTimerPersistsAndOnlyTheShorterLimitApplies
    testCustomSharedTimerCannotRollbackOrDisappear
    testExpiredTimedMessageIsAcknowledgedWithoutDisplay
    testSealedGroupQueueSurvivesReopenAndNeverLeaksIntoDirectChat
    testBundledResourcesAndNativeQRPixels
    testOriginalOfflineEngineTwoIdentitiesRestoreMessageAndReplay
    testBackwardClockAndPausedPlaybackCannotExtendLifetime
    testForwardClockShortensDeadlinePermanentlyIncludingDuringDownload
    testExpiredDataCannotReopenAndOrdinaryMediaHasNoDeadline
    testMediaRangesClampAtEOFAndRejectInvalidOffsets
    testDownloadFinishingAtDeadlineCannotReachDecoderOrMakeAnotherRequest
    testTimedVoiceUsesRevocableMemoryWithoutAFileURL
    testPrivateDocumentBoundariesAndContentChecks
    testRasterisedPDFPreviewAndLimits
    testOnlyCiphertextUploadedAndDownloadRejectsCorruptedOrTruncatedBytes
    testBlockedControlsAndForeignReferencesFailBeforeTransport
    testAndroidViewOnceInteroperability
    testAndroidPDFTimerInteroperability
    testAndroidAttachmentInteroperability
    testCodecOnlyAcceptsUntimedPhotosAndVideos
    testMixedOrMalformedControlsCannotBecomeOrdinaryMedia
    testEpochAndAuthenticatedRouteAreStrict
    testMarkersSurviveReopenAndAreExclusiveAndRoomScoped
    testReceiptDirectoryCannotBeReplacedByASymlink
    testAndroidRecipientClaimAndNoSecondOpen
    testNoClaimForOwnExpiredCancelledChangedOrDamagedMedia
    testDeniedMalformedOrStaleGrantNeverReleasesPlaintext
    testNoUneditedPhotoVideoOrNote
    testTopLeftSelectionsMapToUprightPixelsAndRejectInvalidRegions
    testDetectionMissesAndInvalidDetectionsCoverTheWholeFrame
    testMediaContainerHeaderRejectsPlaylistsEmptyAndTruncatedImports
    testManualVideoAreaInterpolatesBothCornersAndHoldsOutsideTheMove
    testMovingAreasRejectMissingCrossClipOrInvalidTimesEvenWithFixedRegions
    testMovingAreaRespectsTheEightAreaLimitAndNormalizedBounds
    testAndroidCatalogueAndKeywordSearch
    testCustomStickerAndFavouriteIsolation
    testEveryBundledAsset
    testGIFStructureAndFrameBudgets
    testArtworkAndSealedTimerRoundTrip
    testProtectedPhotoHasOnlyChosenAreaCoveredAndNoOriginalPath
    testWholePhotoBlurChangesEdges
    testOfflinePitchAltersFrequencyAndCreatesPlayableVoice
    testVideoRejectsRemoteInputAndDisguisedPlaylistBeforePlayback
    testStandardPhotoAndVoiceAreFreshCopiesWithoutDowngradingHardened
    testStandardVideoPreservesVisibleContentWithoutImplicitAudioOrFallback
    testVideoMasksEverySampleAndNeverFallsBackToMissingAudio
    testManualVideoMaskProtectsEachDecodedFrameAndStripsPrivateMetadata
    testMovingBlurRequiresAFrameAndUsesItsInterpolatedArea
    testChangingManualMaskOrLeavingClearsReview
    testSharedIndexRechecksExpiryAndOmitsClosedAndInvalidFiles
    testDocumentTimerVersionMustMatchAndroidFileClass
    testAndroidV2OnlyExposesMediaDuringAuthenticatedInterval
    testAndroidForwardedFlagMustBeAnExplicitTrueBoolean
    testInvalidTimerOrFileCannotBecomePermanentMedia
    testDeadlineMustNotOverflowOrCollideWithUntimedSentinel
    testExpiredInactiveAndAudioNeverAskForAnOpening
    testCancellationBeforeAndDuringClaimIsTerminal
    testReentrantOpeningAndLateReplyCannotRestoreDismissedMedia
    testCaptureAndDeadlineDuringClaimStopBeforeDisplay
    testRejectedClaimInvalidBytesAndMismatchedTypesAreTerminal
    testFinalClockCorrectionAndEndNotificationBothCompleteOnlyPlayedVideo
    testEarlyJumpsRewindsAndPlaybackErrorsRemainTerminal
    testOnlyVerifiedPhotoCanReachProtectedLayer
    testNoDeadlineNeedsExplicitSingleUseAndOnlyAcceptsVideo
    testVideoPlaysOnceAndRevokesMemoryOnCompletion
    testScannerRefusesLatePermissionAfterDismissalOrBackground
    testPlaybackStopsAtLastFrameAndManualNavigationCancelsIt
    testPartialTransferIsDiscardedWithoutReceivingAnotherFrame
    testStrictPublicCardAndEncryptedOnly
    testReverseOrderDuplicateAndMaximumSize
    testRejectsClockReversalMixesCorruptionAndInvalidSequence
    testPublicFixtureAndStructureOnlyRelay
    testWebCryptoFixturePreservesBOMNewlinesNULAndOriginalPassphraseBytes
    testRoundTripUsesFreshSaltAndNonceAndChecksUTF8Limit
    testStrictEnvelopeRejectsAmbiguitiesAndNonCanonicalBase64
    testSeparatesVCipherVaultIdentityAndOrdinaryMessages
    testImportRejectsUnreadableOversizedAndLinkedFiles
    testRelayNeverAcceptsPassphrasesAndClearsPreviousResultOnEdit
    testStaleCompletionsAndWrongAccountCannotRestoreContents
    testTimeoutAndClockReversalInvalidatePendingReadsAndDecryptedOutput
    testExporterOnlySuppliesReviewedCiphertextUntilRevokedOrExpired
    testAndroidCompatibleJCAEnvelopeAndEscapedSlashes
    testReviewedOnlineDestinationsSeparateServicesAndKeepVaultOffline
    testNoCrossAccessBetweenPublicSMSAndDisposableMail
    testPublicToolsCanLoadOnlyTheirReviewedModules
    testAllToolsCanCompleteEmailSignInAndReturnToTheirOwnOrigin
    testOnlySuccessfulBrokerDocumentsAreEligibleForNativeApproval
    testUnavailableNativeApprovalFallsBackToEmailWithoutAcceptingInvalidReplies
    testOnlineToolSessionClosesOnLockExpiryCaptureOrMaximum
    testEveryToolContentRuleSetCompilesWithoutLoadingAPage
    testToolSignInIsBoundToBrokerFlowAndUsesNoMessengerCredentials
    testVGuardSignedBundleAndExactDomains
    testVGuardRejectsURLsAddressesWildcardsAndOversizedHostnames
    testVGuardTamperingTruncationAndExpiredDownloads
    testVGuardAntiRollbackAndSerialConflicts
    testVGuardStrictSyntaxDatesOrderAndUniqueRows
    testVGuardUpdateRequiresConsentAndMatchingGrant
    testVGuardUpdateRejectsRedirectsWrongTargetsAndOversize
    testVGuardLocationPermissionAndAccuracyReviewWithoutPositionData
    testVGuardFiveSecondScanKeepsLocationReversalsAfterBannerDismissal
    testVGuardTwelveEventHistoryPrioritisesWarningsThenGapsAndCountsOmissions
    testVGuardUnknownLocationAndReplacedScanNeverGenerateFalseGrantAlerts
    testVGuardLossOfPhoneAndMessengerLocksSupersedesEarlierChecks
    testMaximumRequiresGrantPINNoConflictIdleAndNoAccountChange
    testMaximumRequiresComparedTrustedDirectChatForTextAndCalls
    testMaximumRejectsStaleSessionDeviceRenewalAndLateCallbacks
    testMaximumBlocksUnknownDNSProxyAndOffline
    testMaximumStaleOrInvalidMonotonicSamplesHoldText
    testMaximumInvalidSampleRevokesPreviousPermissionUntilFreshReading
    testMaximumDetectsInterfaceProxyAndSamplingBreaks
    testMaximumOnlyShowsBoundedPlainText
    testUnstartedMessengerCannotOpenVGuardOrReadDeviceState
    testVGuardRequiresCurrentHardenedAndVisibleUnlockedAccountBeforeReading
    testVGuardIgnoresStaleDeviceAccountRenewalExpiryAndReplacedScan
    testVGuardNoBlanketSafetyResultAndMissingDataIsNeverAPass
    testVGuardReviewOnlyForSpecificSignals
    testVGuardNoStaleNetworkResultAfterLosingConnectivity
    testVGuardProxyChangeAndNotificationVisibility
    testVGuardNetworkAndPermissionMatrixKeepsLimitsAndStableRowIDs
    testVGuardToolRulesMigrateAndRejectInvalidForeignOrDamagedSettings
    testVGuardEveryToolAndDestinationSelectionIncludingSharedHosts
    testVGuardWebResourcesLoginRedirectAndNativeApprovalUseReviewedHosts
    testVGuardIndicatorAndUnavailableResultsCloseEveryAffectedTool
    testVGuardSignedBundleAllowsDefaultRoutesAndHonoursBlockBeforeLaunch
    testVGuardRunningToolPassDoesNotSurviveRevisionAccountOrRequiredListExpiry
    testVGuardToolSettingsMigrateWithDeviceSessionWithoutChangingMaximum
    testVGuardUnstartedSessionCannotReadWriteOrOpenOnlineTool
    testVGuardHardwareResultNeverCertifiesSystemIntegrity
    testVGuardPermissionChangesRefreshRowsWithoutStaleOrRepeatedAlerts
    testVGuardProxyReplacementsAndLostRoutesClearHostnameResult
    testVGuardPreviewAndNetworkChangesBoundedToForegroundReport
    testVGuardProxySnapshotHidesEndpointsAndDoesNotFetchScripts
)
python3 -IB Scripts/verify_vguard.py "$bundle" full "${required[@]}" || result=1
tail -10 build/media-peer.log | cut -c1-300
test "$(grep -c 'PASS paired call test' build/media-peer.log)" -ge 5 || result=1
# The UI runner must start its accessibility service on a quiet host.
# Stop and reap every test peer before launching it. Never retry a test
# assertion or continue a partial UI session on the same phone.
cleanup
pids=()
relay_dir=
unset MESSENGER_LOCAL_TURN_FIXTURE
xcrun simctl install "$id" "$product"
xcrun simctl launch "$id" com.vellivex.messenger.iphone
sleep 3
xcrun simctl io "$id" screenshot build/first-run.png
test -s build/first-run.png
xcrun simctl terminate "$id" com.vellivex.messenger.iphone
echo "First launch passed"
run_interface() {
    xcodebuild "${options[@]}" -only-testing:VellivexUITests -test-timeouts-enabled YES \
        -default-test-execution-time-allowance 180 -maximum-test-execution-time-allowance 240 \
        test-without-building >"$1" 2>&1
}
if ! run_interface build/interface.log; then
    if grep -Fq 'Timed out waiting for AX loaded notification' build/interface.log &&
            ! grep -Eq "^Test Case .* started" build/interface.log; then
        echo "Accessibility service failed before the UI test started. Restarting the test runner once."
        mv build/interface.log build/interface-startup.log
        run_interface build/interface.log || result=1
    else
        result=1
    fi
fi
grep -E 'error: |failed|Executed .* tests|TEST SUCCEEDED' build/interface.log | cut -c1-380 | tail -15 || true
grep -E "testEmptySignupAndLocalVault.*passed" build/interface.log || { echo "Missing first-use UI coverage"; result=1; }
exit "$result"
