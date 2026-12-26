#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Bind the test peer to the Android Alpha 61 client.
The Android UI is outside the test target. Some Android source files also
contain views. In those, pin the exact helper code compiled into the peer.
Shared source baseline: 02205257b901e528184a0ade8059d481da4428e2
The Android installer and update checks are outside the peer.
"""
from pathlib import Path
import hashlib
from automatic_peer import helpers, sha

ROOT = Path(__file__).resolve().parents[2] / "android/app/src/main"
HELPERS = "7333bb162dfce5bf0baae21364ae428b19c0288fa8a9fc6dccffa867d44023b7"
PINS = {
    "AndroidManifest.xml": "67174dbc1c70794ba5d39c89f6dab6d9b2f4bcc63b9b3c7f9deb01d1b535057c",
    "assets/libsignal-AGPL-3.0.txt": "0d96a4ff68ad6d4b6f1f30f713b18d5184912ba8dd389f86aa7710db079abcb0",
    "assets/messenger-call/camera-mask.js": "eefd0ea20e2f1e1f8b0c702afb74a2e7b9da4b8bcb4fc207860128480bce4516",
    "assets/messenger-call/client.js": "887db1060f1646fb5813d2dfefc64d09aa40ff28b8ca3b0ab86f2636f923bda6",
    "assets/messenger-call/conference-data.js": "2d5ea1a51bb3ea14bb9a8b840596c5a9557ef4c61a122dcfd8a8ab19860c77a7",
    "assets/messenger-call/conference-protection.js": "95db24ea982b0ecb45c1adb534b2ac7539f9326f0050016e6b5148245379d5fd",
    "assets/messenger-call/controls.js": "93469d39ca6c46e5ac8860e5322ede7d50f3ce8fd0b5ed94dd7727ce7d6e85b2",
    "assets/messenger-call/index.html": "271331de3e4c2f540f70f331cfe4e063d2dadbdd0187504234bb0794de5719ae",
    "assets/messenger-call/media.js": "c172af46e22d18c03070424c327354e82a039baab676864586cfb09276669b32",
    "assets/messenger-call/voice-chain.js": "bc279ccbdfe01fd7cf7b76a2d6d37d067aaf2225296f0150eae473aca64acbbc",
    "assets/messenger-call/voice-worklet-source.js": "59959778967f6fff00b5e011adb548f00803527eada3676fc9bcfa071f280d3f",
    "assets/messenger-check/index.html": "107cc24ce40e392f6557d5e8f8c09da971ce92df63981e2e62bb6e8fae4e6491",
    "assets/messenger-check/probe.js": "c684f37e5899ee6f042e49a8b8392cc8d9b802bdffbdaceb6c09e8e135ed2020",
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
    "java/com/vellivex/messenger/MessengerAutomaticGroup.kt": "b2f86a01ff4be00e2641d2e6594cae3d0f6630cb6827aa1b0b083463f4aff73d",
    "java/com/vellivex/messenger/MessengerAutomaticNotes.kt": "57c7386282dfbd213ef8ac33b25ae2f2c100c7b0c9e00fd09314cd90551ce9fe",
    "java/com/vellivex/messenger/MessengerAutomaticTransport.kt": "b35161434c9ecdf1088cbfb595be94f97f7fb79e080b473088a575f5568c04cd",
    "java/com/vellivex/messenger/MessengerCallFrames.kt": "b2c426930f81b951829eabe9d39c132bf91087f8a6721adf858396d1f7d8b6c7",
    "java/com/vellivex/messenger/MessengerCallLinks.kt": "e09b811847157c277c30c3e7b84e254353327ef20bc15d48707ae2716c4d5697",
    "java/com/vellivex/messenger/MessengerCallProtocol.kt": "a5539072587c630386a0df80f9e57e7010559c6c0887ae4833673901c6ab4ac6",
    "java/com/vellivex/messenger/MessengerChatFeatures.kt": "be517114647301520d0f3ed2edbe8e142af0431729f40b52e69a91e4663c2558",
    "java/com/vellivex/messenger/MessengerContactCode.kt": "c251e5eccee4ab065fe6692a2858d4b427f314636269a0ac43d18b464b11b388",
    "java/com/vellivex/messenger/MessengerDeviceDelivery.kt": "59166cb2a41d94a3213fbbe1b16e6551b4f49837a6792a25ea96c8af20bf79ff",
    "java/com/vellivex/messenger/MessengerGroupCallProtocol.kt": "f052ab9fe68e87d834212451955b395245ce354ae0c3ccb52d5ae8e9291d6ed4",
    "java/com/vellivex/messenger/MessengerGroupProfile.kt": "72619c7055a00d22c818950765817d3e1cdb82c290ab9e6f4319232ec298c06e",
    "java/com/vellivex/messenger/MessengerInbox.kt": "50754da5cf282f995ff14c6212dff68a29e3fa895003e0d7afcc5e507075b62b",
    "java/com/vellivex/messenger/MessengerLocation.kt": "15067e835a5ab34270f52890c287f04d53b9cef16369952f66d36cccb612ae35",
    "java/com/vellivex/messenger/MessengerMatrixMedia.kt": "115a5b51503c46c945c9c512c630486acd3d2406d8aa3a9920d18d09e02b58b3",
    "java/com/vellivex/messenger/MessengerMediaDocuments.kt": "33410a0f2f51269d23f8caa0898450828c15104af13e686273662a88e97c741c",
    "java/com/vellivex/messenger/MessengerMessageOptions.kt": "18676f04b2197d7c50f514142b6952b44991392d066c7252ebe6ed983d7a9fe4",
    "java/com/vellivex/messenger/MessengerModels.kt": "511290d76bfae5870ba78848e19cae1e3dfec9ffca10184835862a629d8b7946",
    "java/com/vellivex/messenger/MessengerPacketPrivacy.kt": "3ee8242e26aa312e8292831ae386c93b0d35facc73239181421ebc6875a211db",
    "java/com/vellivex/messenger/MessengerPoll.kt": "5cf7fedc4829adeee3cf797ab3914ee008b5d9d02a6a17c571200dfc2c3b0458",
    "java/com/vellivex/messenger/MessengerPrivateConference.kt": "ab1c2b055d826072342e545a8768ce29c5bc00a92fbc808947268fe204ce0f4d",
    "java/com/vellivex/messenger/MessengerPrivateGroups.kt": "29cdf40fb4fba319f0735c7d2caf8c920bd9be12bf42afcd4b406692b9f7e678",
    "java/com/vellivex/messenger/MessengerPrivateRoster.kt": "736f4b0a94c6fd18add5862c233a4f19dc15c3fc87ada49a904bd0229cfae207",
    "java/com/vellivex/messenger/MessengerProtected.kt": "46c2276173a1a0df9402c3d7fbb509ecff9844b3fe5b91ff466d6750c295516b",
    "java/com/vellivex/messenger/MessengerProtectedMedia.kt": "b4720085f15ffd93bb5e5f1ae90dd4cdc62d7137641d329564cde44c09445ee8",
    "java/com/vellivex/messenger/MessengerRosterInteractions.kt": "8b51ea49d9104fc46a06becf31d25cb3b64f86fb02e0864b2365de17528ae3b9",
    "java/com/vellivex/messenger/MessengerRosterKeys.kt": "a849d56736b3f3ff1aa74d357104be066ef2e5d14c153bd54bb562a80372668b",
    "java/com/vellivex/messenger/MessengerRosterUi.kt": "02ecca817d2b3df0896cf9800a04242307149e71bff0dfb781553be1f9768843",
    "java/com/vellivex/messenger/MessengerSealedMailbox.kt": "dee0b43a5278eef9dced548874e62348987344dac61a5819783d1f17c648fd35",
    "java/com/vellivex/messenger/MessengerSealedPayload.kt": "7062f68e9bb4bdeeb6ae0f4970333671fa0eca80412138e7f6b947f2fc820969",
    "java/com/vellivex/messenger/MessengerSharedTimer.kt": "f616d8a4ffff00ded87ff2b514e1781885a06036cc47db7d5467c76733427264",
    "java/com/vellivex/messenger/MessengerTimedMedia.kt": "26a32366bb2fe58eeaa1f7cd8c72f1953f27158463f3b763af0b1f814e629e38",
    "java/com/vellivex/messenger/MessengerViewOnce.kt": "fd3f82504f9dcbf5f25d329875bb5884ff400d3a6d86f6583aa0941df0380b13",
    "res/mipmap-anydpi-v26/ic_vellivex_launcher.xml": "9990b61092fbea5b859d0f7a4963e5ea25ee0614df889fa8a2363fc9306c5c15",
    "res/mipmap-anydpi/ic_vellivex_launcher.xml": "cb34a5ecbc6b84c87ffbd693d397bab4ced26e9ad6c5b27f49c559a80a80605e"
}


def verify():
    for relative, digest in PINS.items():
        if sha(ROOT / relative) != digest:
            raise ValueError("Review Android peer input " + relative)
    if hashlib.sha256(helpers().encode("utf8")).hexdigest() != HELPERS:
        raise ValueError("Review extracted Android protocol helpers")
    print("PASS Alpha 61 Android messaging, media, call, VGuard and entitlement inputs")


if __name__ == "__main__":
    verify()
