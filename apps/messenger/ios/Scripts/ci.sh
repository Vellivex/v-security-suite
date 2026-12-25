#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/../../../.."
ios=apps/messenger/ios
cd "$ios"
python3 Scripts/prepare.py
xcodebuild -version
swift --version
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
echo "Testing on iOS Simulator"
xcodebuild -project build/Vellivex.xcodeproj -scheme Vellivex -derivedDataPath build/Derived \
    -destination "platform=iOS Simulator,id=$id" -parallel-testing-enabled NO \
    -skipPackageUpdates -jobs 3 test >build/test.log 2>&1 || {
        grep -E -m 65 'error:|failed|[Uu]ndefined symbol|Exception|Test [Cc]ase' build/test.log | cut -c1-480 || true
        tail -24 build/test.log | cut -c1-480
        exit 1
    }
grep -E 'Test [Cc]ase .*passed|Executed .* tests|TEST SUCCEEDED' build/test.log | tail -95
xcrun simctl launch "$id" com.vellivex.messenger.iphone
sleep 3
xcrun simctl io "$id" screenshot build/first-run.png
test -s build/first-run.png
xcrun simctl terminate "$id" com.vellivex.messenger.iphone
echo "First launch passed"
