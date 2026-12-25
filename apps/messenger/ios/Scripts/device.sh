#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# Verify compilation against device frameworks without signing or installing.
set -euo pipefail
cd "$(dirname "$0")/.."
python3 -B Scripts/test_personal.py
xcodebuild -project build/Vellivex.xcodeproj -scheme Vellivex -configuration Release \
    -derivedDataPath build/Device -destination 'generic/platform=iOS' -skipPackageUpdates \
    -jobs 3 CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO build >build/device.log 2>&1 || {
    grep -Ei 'error:|failed|undefined symbol|Exception|unable to' build/device.log | cut -c1-410 | awk '!seen[$0]++' | head -50 || true
    tail -8 build/device.log | cut -c1-330
    exit 1
}
python3 Scripts/verify_product.py build/Device/Build/Products/Release-iphoneos/Vellivex.app iPhoneOS
