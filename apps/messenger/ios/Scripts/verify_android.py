#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Bind the test peer to the released Android Alpha 59 client.
The Android UI is outside the test target. Some Android source files also
contain views. In those, pin the exact helper code compiled into the peer.
Source revision: eb7afa62b77c8f154f93496a1613c93d12f6edb0
"""
from pathlib import Path
import hashlib
from automatic_peer import helpers, sha

ROOT = Path(__file__).resolve().parents[2] / "android/app/src/main"
HELPERS = "7333bb162dfce5bf0baae21364ae428b19c0288fa8a9fc6dccffa867d44023b7"
PINS = {
    "assets/messenger-call/camera-mask.js": "eefd0ea20e2f1e1f8b0c702afb74a2e7b9da4b8bcb4fc207860128480bce4516",
    "assets/messenger-call/client.js": "887db1060f1646fb5813d2dfefc64d09aa40ff28b8ca3b0ab86f2636f923bda6",
    "assets/messenger-call/conference-data.js": "2d5ea1a51bb3ea14bb9a8b840596c5a9557ef4c61a122dcfd8a8ab19860c77a7",
    "assets/messenger-call/conference-protection.js": "95db24ea982b0ecb45c1adb534b2ac7539f9326f0050016e6b5148245379d5fd",
    "assets/messenger-call/controls.js": "93469d39ca6c46e5ac8860e5322ede7d50f3ce8fd0b5ed94dd7727ce7d6e85b2",
    "assets/messenger-call/index.html": "271331de3e4c2f540f70f331cfe4e063d2dadbdd0187504234bb0794de5719ae",
    "assets/messenger-call/media.js": "c172af46e22d18c03070424c327354e82a039baab676864586cfb09276669b32",
    "assets/messenger-call/voice-chain.js": "bc279ccbdfe01fd7cf7b76a2d6d37d067aaf2225296f0150eae473aca64acbbc",
    "assets/messenger-call/voice-worklet-source.js": "59959778967f6fff00b5e011adb548f00803527eada3676fc9bcfa071f280d3f",
    "assets/messenger-hardened-issuer.spki.b64": "c86f7391155d662592f79f9d75b484afe810182aa44a8c0be603ad774746d16f",
    "assets/reaction-gifs/bravo.gif": "a7aa6f947476ec321f04ecd2304f6895f8de96594df2371b7d30f9c6942115be",
    "assets/reaction-gifs/cheers.gif": "796c81549a8907f2ac6f6b0bc0f07ecadcae5f4e02e11d8433ddc3d3f25726f4",
    "assets/reaction-gifs/goodnight.gif": "627c6db0434d7598f0364945bb4627334997ae0c8807187dd438d524f3abbb10",
    "assets/reaction-gifs/hello.gif": "fc6f6fedc991e5fd5f793e348d99e2ea987e0283caade7229e81f03ad4ddb460",
    "assets/reaction-gifs/laugh.gif": "1aa5acbb0d09a51e13a2402598d7832998897a6db68cb2f47b2b23248208211c",
    "assets/reaction-gifs/love.gif": "27c5f4ba85edc2037cfc11733523c4d6cf206c35ed9b09dbddf9af5306aaa760",
    "assets/reaction-gifs/no.gif": "3638f879f7a40a0a43cac691c4d122643ef6caace7acd082a75ceaf3ece71270",
    "assets/reaction-gifs/thanks.gif": "a0d9495a45eb013e967b95bbfc1e0fb55fed0f5e828b9fa60334e8dbd6635717",
    "assets/reaction-gifs/wow.gif": "57f4e710a5bceeb55e3e20ac38369446c5ec6c66f08d5752b3a1df96436f37dd",
    "assets/reaction-gifs/yes.gif": "55bdc2aa155414065bbc7ff53da708fcebbbb6986a290d855f363501c175b6e2",
    "assets/vguard-indicators-v1.txt": "dfb7202d5bc45fa79aa88f544fcd9b467b9dd2dbc1b580c20e723a09e65451e3",
    "java/com/vellivex/messenger/MatrixUserId.kt": "cbaa395298ef2a86bc9f996855de140e239d1d9e660553519fe2aba16545ccbd",
    "java/com/vellivex/messenger/MessengerAutomatic.kt": "4d844e0ba421924f548ca79ccd8d3da2b6e25074324f863158007d259230ecfa",
    "java/com/vellivex/messenger/MessengerCallLinks.kt": "e09b811847157c277c30c3e7b84e254353327ef20bc15d48707ae2716c4d5697",
    "java/com/vellivex/messenger/MessengerCallProtocol.kt": "a5539072587c630386a0df80f9e57e7010559c6c0887ae4833673901c6ab4ac6",
    "java/com/vellivex/messenger/MessengerPacketPrivacy.kt": "3ee8242e26aa312e8292831ae386c93b0d35facc73239181421ebc6875a211db",
    "java/com/vellivex/messenger/MessengerPrivateRoster.kt": "736f4b0a94c6fd18add5862c233a4f19dc15c3fc87ada49a904bd0229cfae207",
    "java/com/vellivex/messenger/MessengerProtected.kt": "46c2276173a1a0df9402c3d7fbb509ecff9844b3fe5b91ff466d6750c295516b",
    "java/com/vellivex/messenger/MessengerProtectedMedia.kt": "b4720085f15ffd93bb5e5f1ae90dd4cdc62d7137641d329564cde44c09445ee8",
    "java/com/vellivex/messenger/MessengerRosterKeys.kt": "a849d56736b3f3ff1aa74d357104be066ef2e5d14c153bd54bb562a80372668b",
    "java/com/vellivex/messenger/MessengerSealedMailbox.kt": "dee0b43a5278eef9dced548874e62348987344dac61a5819783d1f17c648fd35"
}


def verify():
    for relative, digest in PINS.items():
        if sha(ROOT / relative) != digest:
            raise ValueError("Review Android peer input " + relative)
    if hashlib.sha256(helpers().encode("utf8")).hexdigest() != HELPERS:
        raise ValueError("Review extracted Android protocol helpers")
    print("PASS Alpha 59 Android messaging, media, call, VGuard and entitlement inputs")


if __name__ == "__main__":
    verify()
