#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
xcodebuild -version
swift --version
python3 Scripts/prepare.py
export CHROME_EXECUTABLE="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
if [[ -n "${JAVA_HOME_17_arm64:-}" ]]; then export JAVA_HOME="$JAVA_HOME_17_arm64"; export PATH="$JAVA_HOME/bin:$PATH"; fi
pids=()
cleanup() {
    for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
    for pid in "${pids[@]}"; do wait "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT
prepare_matrix() {
    local py
    py=$(command -v python3.12 || find "${RUNNER_TOOL_CACHE:-/Users/runner/hostedtoolcache}/Python" -path '*/3.12.*/arm64/bin/python3.12' | head -1)
    if [[ -z "$py" ]]; then py=$(command -v python3.13); fi
    "$py" -m venv build/fixture-venv
    build/fixture-venv/bin/python -m pip install --disable-pip-version-check --no-binary=matrix-synapse 'matrix-synapse==1.165.0'
    build/fixture-venv/bin/python -IB Scripts/matrix_fixture.py --smoke
}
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
xcrun simctl boot "$id" || xcrun simctl bootstatus "$id" -b
xcrun simctl bootstatus "$id" -b
options=(-project build/Vellivex.xcodeproj -scheme Vellivex -derivedDataPath build/Derived
    -destination "platform=iOS Simulator,id=$id" -parallel-testing-enabled NO -skipPackageUpdates -jobs 3)
echo "Building iPhone app, keyboard and tests"
result=0
product=build/Derived/Build/Products/Debug-iphonesimulator/Vellivex.app
xcodebuild "${options[@]}" build-for-testing >build/compile.log 2>&1 || result=1
if ((result)); then
    grep -Ei 'error:|failed|undefined symbol|Exception|unable to' build/compile.log | cut -c1-510 | awk '!seen[$0]++' | head -100 || true
    tail -16 build/compile.log | cut -c1-520
else
    echo "Build for testing passed"
    python3 Scripts/verify_product.py "$product" iPhoneSimulator || result=1
fi
wait "$interop" || result=1
tail -16 build/interop.log
wait "$npm_pid" || result=1
tail -5 build/playwright.log
wait "$installer" || { tail -30 build/synapse-install.log | cut -c1-400; result=1; }
pids=()
if [[ -n "${CI:-}" && -d ../../../node_modules/playwright ]]; then
    node Scripts/call_media_peer.mjs --self-test || result=1
fi
if ! grep -Eq 'BUILD SUCCEEDED|TEST BUILD SUCCEEDED' build/compile.log || ! test -d "$product"; then exit 1; fi
python3 Scripts/interop.py serve >build/loopback.log 2>&1 &
pids+=("$!")
node Scripts/call_media_peer.mjs >build/media-peer.log 2>&1 &
pids+=("$!")
build/fixture-venv/bin/python -IB Scripts/matrix_fixture.py >build/fixture.log 2>&1 &
pids+=("$!")
for log in build/loopback.log build/media-peer.log build/fixture.log; do
    for i in {1..60}; do if grep -q '^READY' "$log"; then break; fi; sleep 1; done
    grep -q '^READY' "$log" || { tail -10 "$log" | cut -c1-360; result=1; }
done
xcodebuild "${options[@]}" test-without-building >build/test.log 2>&1 || result=1
grep -Ei 'error:|failed|exception|skipped|test [Cc]ase .*passed|Executed .* tests|TEST SUCCEEDED' build/test.log | cut -c1-410 | tail -180 || true
if ((result)); then tail -20 build/test.log | cut -c1-410; fi
for name in testEmptySignupAndLocalVault testContactCheckAndReconfirmationAreSeparate testSwiftInitiatesAndroidReplies testAndroidInitiatesSwiftReplies testAndroidAttachmentInteroperability testDirectEncryptedExchange testGeneratedVoiceFromIPhoneToAndroid testProtectedVideoFromAndroidToIPhoneWithLocalEffects testGeneratedVoiceFromAndroidToIPhone testProtectedVideoFromIPhoneToAndroidWithLocalEffects testAnswerVideoWithoutCamera; do
    grep -E "$name.*passed" build/test.log || { echo "Missing coverage $name"; result=1; }
done
tail -10 build/media-peer.log | cut -c1-300
test "$(grep -c 'PASS paired call test' build/media-peer.log)" -ge 5 || result=1
xcrun simctl install "$id" "$product"
xcrun simctl launch "$id" com.vellivex.messenger.iphone
sleep 3
xcrun simctl io "$id" screenshot build/first-run.png
test -s build/first-run.png
xcrun simctl terminate "$id" com.vellivex.messenger.iphone
echo "First launch passed"
bash Scripts/device.sh || result=1
exit "$result"
