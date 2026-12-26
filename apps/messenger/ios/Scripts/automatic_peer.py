#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Android/JVM counterpart for the iPhone simulator. No service, account or network.
Use build once, then run (JSON-lines stdio, one fresh JVM per conversation)
or self-test (two independent Android peers, both conversation roles).
Supply --stdlib-jar, --signal-jar and --json-jar for each action, --kotlinc
for build. Prefer a Kotlin 2.2.x compiler matching the Android toolchain.
"""
import argparse
import base64
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ANDROID = HERE.parents[1] / "android/app/src/main/java/com/vellivex/messenger"
FULL = ["MessengerAutomatic", "MessengerProtected", "MessengerSealedMailbox",
        "MatrixUserId", "MessengerPacketPrivacy", "MessengerProtectedMedia",
        "MessengerPrivateRoster", "MessengerRosterKeys", "MessengerCallLinks"]
DRIVERS = [HERE / "Interop/AutomaticPeer.kt", HERE / "Interop/RosterPeer.kt"]
MAIN = "com.vellivex.messenger.AutomaticPeerKt"
PINS = {
    "stdlib": {"f31cc53f105a7e48c093683bbd5437561d1233920513774b470805641bedbc09",
               "6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd"},
    "signal": {"00dfa25701212d82dae1e9f42341a856190d9316e36433124dcacedfe28854e8"},
    "json": {"3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796"},
}

# MessengerSealedPayload combines its wire helpers and the Android UI channel.
# Keep wire functions verbatim. Roster tests use the actual account book in
# memory and no Android keystore. Unsupported feature paths must fail closed.
SUPPORT = """
package com.vellivex.messenger
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.max
import kotlin.math.ceil
import java.util.Locale
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

// Only direct rooms with synthetic membership are used for links.
internal enum class MessengerMembership { Joined }
internal class FixtureMember(val userId:String, val membershipEvent:String?, val membership:MessengerMembership, val verified:Boolean)
internal class MessengerRoom(val peerId: String?,val id:String="") {
    val membership = MessengerMembership.Joined
    val encrypted = true
    val peerVerified = true
    val contactKeyChanged = false
    val selfNotes = false
    val isGroup = false
    val canReadHistory = false
    val members = emptyList<FixtureMember>()
}
internal class MessengerProtectedStore {
    fun readRoster(owner: String): ByteArray? = error("Memory fixture only")
    fun saveRoster(owner: String, data: ByteArray) { error("Memory fixture only") }
}
internal fun messengerTransferName(text: String): String? {
    require(text in setOf("photo.jpg", "video.mp4", "voice.m4a", "document.txt", "document.pdf", "View-once media"))
    return null
}
internal fun privateCopyTextAllowed(text: String): Boolean = error("No group posts")
"""


def helpers():
    def part(file, start, end):
        text = (ANDROID / ("Messenger" + file + ".kt")).read_text(encoding="utf8")
        if text.count(start) != 1 or text.count(end) != 1:
            raise SystemExit("Review Android helper boundaries in " + file)
        return text[text.index(start):text.index(end, text.index(start))]

    timed = (ANDROID / "MessengerTimedMedia.kt").read_text(encoding="utf8")
    if timed.count("internal class TimedMedia(") != 1:
        raise SystemExit("Review Android timed media parser")
    cards = (ANDROID / "MessengerSharedTimer.kt").read_text(encoding="utf8")
    if cards.count("private const val TIMED_LOCATION_VERSION =") != 1:
        raise SystemExit("Review Android card parser")
    result = [SUPPORT,
              part("Location", "internal const val LOCATION_MAX_AGE_MS =", "internal fun MessengerRoom.sameLocationAudience"),
              part("Poll", "internal const val POLL_START_BODY =", "internal fun readPollVote("),
              cards[cards.index("private const val TIMED_LOCATION_VERSION ="):],
              part("Models", "internal fun normalizedGroupName", "data class MessengerGroupMember("),
              part("GroupProfile", "internal fun validPrivateGroupName", "internal data class GroupProfileText"),
              part("PrivateConference", "internal const val PRIVATE_CALL_FIELD", "// The direct room is an SDK rendering context"),
              part("ContactCode", "class ContactKeyRevision", "enum class ContactComparison"),
              part("RosterInteractions", "internal const val PRIVATE_INTERACTION", "internal fun rosterMentions"),
              part("RosterUi", "internal fun privatePayloadAllowed", "internal fun privateMedia("),
              part("ViewOnce", "internal fun MessengerAttachment.allowsViewOnce()", "/** A recovered account"),
              part("ViewOnce", "internal fun viewOnceContent(", "// Empty, hashed markers"),
              part("MediaDocuments", "private val PRIVATE_TEXT_TYPES =", "internal fun ByteArray.hasPdfHeader()"),
              part("MediaDocuments", "internal fun MessengerAttachment.isPrivateTextDocument()", "/** Store page offsets"),
              part("TimedMedia", "private const val TIMED_MEDIA_VERSION =", "// Each selection starts"),
              part("TimedMedia", "internal fun MessengerAttachment.supportsMediaTimer()", "// Use a new object"),
              timed[timed.index("internal class TimedMedia("):],
              part("Models", "internal const val MAX_ATTACHMENT_BYTES =", "internal val MESSENGER_REACTIONS ="),
              part("MatrixMedia", "private const val MAX_CAPTION_BYTES =", "internal fun incomingMedia("),
              part("DeviceDelivery", "internal fun parseOrdinaryMedia(", "internal fun verifiedDeliveryPeer("),
              part("ChatFeatures", "internal data class ChatExpiry(", "// A choice holding"),
              part("ChatFeatures", "internal const val EXPIRY_FIELD =", "internal fun MessengerState.withoutExpiredTexts"),
              part("PrivateGroups", "internal const val PRIVATE_THREAD_FIELD =", "internal class PrivateThreadRow("),
              part("AutomaticTransport", "internal fun JSONObject.automaticEnvelope()", "internal fun MessengerRoom.automaticPeers"),
              part("AutomaticTransport", "internal fun automaticExpiry(", "internal class AutomaticChannels("),
              part("SealedPayload", "internal fun sealedPayloadAllowed(", "// A short-lived view used only")]
    reactions = (ANDROID / "MessengerMessageOptions.kt").read_text(encoding="utf8")
    if reactions.count("internal fun validChatReaction(") != 1:
        raise SystemExit("Review Android reaction policy")
    result.append(reactions[reactions.index("internal fun validChatReaction("):])
    for file, field in [
        ("AutomaticGroup", "AUTOMATIC_GROUP_FIELD"), ("AutomaticNotes", "AUTOMATIC_NOTE_FIELD"),
        ("AutomaticTransport", "CONTROL_FIELD"), ("CallProtocol", "CALL_INVITE_KEY"),
        ("ViewOnce", "VIEW_ONCE_FIELD"), ("Models", "GROUP_MAX_NAME_LENGTH"),
        ("Inbox", "SELF_ROOM_TITLE"), ("GroupProfile", "PRIVATE_GROUP_NAME"),
        ("ViewOnce", "VIEW_ONCE_FALLBACK"), ("Inbox", "PROFILE_SHARE_FIELD"),
        ("DeviceDelivery", "DEVICE_DELIVERY_FIELD"), ("GroupCallProtocol", "GROUP_CALL_FIELD"),
        ("GroupProfile", "GROUP_PROFILE_FIELD"), ("GroupProfile", "GROUP_LABEL_FIELD"),
        ("SharedTimer", "SHARED_TIMER_FIELD"), ("Models", "GROUP_MAX_MEMBERS"),
    ]:
        text = (ANDROID / ("Messenger" + file + ".kt")).read_text(encoding="utf8")
        line, = [line for line in text.splitlines() if "const val " + field + " =" in line]
        result.append(line)
    return "\n".join(result) + "\n"


def sha(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def check(condition, reason):
    if not condition:
        raise SystemExit(reason)


def self_test(command):
    def step(p, op, **params):
        p.stdin.write(json.dumps(dict(op=op, **params)) + "\n")
        p.stdin.flush()
        value = json.loads(p.stdout.readline())
        check(value["ok"], "Android peer failed at " + op)
        return value

    def peer():
        return subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                text=True, encoding="utf-8")

    with peer() as a, peer() as b:
        first = dict(owner="@left:fixture.test", peer="@right:fixture.test",
                     ownerKey=base64.b64encode(bytes([1])*32).decode("ascii"),
                     peerKey=base64.b64encode(bytes([2])*32).decode("ascii"))
        second = dict(owner=first["peer"], peer=first["owner"],
                      ownerKey=first["peerKey"], peerKey=first["ownerKey"])
        card = step(a, "contactQR", **first, scan="")
        response = step(b, "contactQR", **second, scan=card["qr"])
        check(card["comparison"] == "Invalid" and response["comparison"] == "Match" and
              step(a, "contactQR", **first, scan=response["qr"])["comparison"] == "Match" and
              step(a, "contactQR", **first, scan=card["qr"])["comparison"] == "Own", "Contact QR mismatch")
        left, right = step(a, "start", side="a"), step(b, "start", side="b")
        check("packet" not in step(b, "receive", packet=left["packet"]), "Unexpected start")
        start = step(a, "receive", packet=right["packet"])
        ack = step(b, "receive", packet=start["packet"])
        check(ack["ready"] and step(a, "receive", packet=ack["packet"])["ready"], "Missing session")
        for sealed in (False, True):
            if sealed:
                for one, other in [(a, b), (b, a)]:
                    intro = step(one, "setup")
                    step(other, "receive", packet=intro["packet"])
            for one, other, label in [(a, b, "first"), (b, a, "second")]:
                check(step(one, "reload")["sealed"] == sealed, "Sender state")
                check(step(other, "reload")["sealed"] == sealed, "Recipient state")
                sample = "Synthetic • " + label + " / test 📬"
                message = step(one, "sealedSend" if sealed else "send", text=sample)["packet"]
                check(sample not in message, "Plaintext packet")
                reply = step(other, "sealedReceive" if sealed else "receive", packet=message)
                check(reply["text"] == sample, "Wrong message")
        for one, other, duration in [(a, b, "37000"), (b, a, "2419200000")]:
            sample = "Temporary • " + duration + " 📬"
            packet = step(one, "sealedSend", text=sample, duration=duration)["packet"]
            check(sample not in packet, "Plaintext timed packet")
            reply = step(other, "sealedReceive", packet=packet)
            check(reply["text"] == sample and reply["duration"] == duration, "Timed message mismatch")
        group = step(a, "roster", action="create")["id"]

        def transfer(sender, recipient):
            wire = step(sender, "sealedRoster")["packet"]
            check(group not in wire and "com.vellivex.roster" not in wire, "Exposed private group")
            reply = step(recipient, "sealedReceive", packet=wire)
            check(reply["accepted"], "Group delivery refused")

        transfer(a, b)
        step(b, "roster", action="accept", id=group)
        transfer(b, a)
        transfer(a, b)
        transfer(b, a)
        for one, other in [(a, b), (b, a)]:
            step(one, "roster", action="post", id=group, text="Private fixture")
            transfer(one, other)
            check(step(other, "roster", action="view", id=group)["messages"][-1]["body"] == "Private fixture",
                  "Group text mismatch")
        for kind in ("photo", "video", "voice", "document", "pdf"):
            fixture = b"Plain text fixture" if kind == "document" else bytes(range(251))
            sample = base64.b64encode(fixture).decode("ascii")
            sealed = step(a, "mediaSeal", kind=kind, bytes=sample)
            check(sealed["bytes"] != sample, "Clear upload")
            opened = step(b, "mediaOpen", packet=sealed["packet"], bytes=sealed["bytes"])
            check(opened["bytes"] == sample, "Media mismatch")
            if kind in ("photo", "video"):
                once = step(a, "mediaSeal", kind=kind, bytes=sample, once="yes")
                check(once["bytes"] != sample, "Clear view-once upload")
                view = step(b, "mediaOpen", packet=once["packet"], bytes=once["bytes"], once="yes")
                check(view["bytes"] == sample and view["claim"] == once["claim"], "View-once grant mismatch")
            for lifetime in ("37000", "2419200000"):
                timed = step(b, "mediaSeal", kind=kind, bytes=sample, duration=lifetime)
                check(timed["bytes"] != sample, "Clear timed upload")
                reply = step(a, "mediaOpen", packet=timed["packet"], bytes=timed["bytes"], duration=lifetime)
                check(reply["bytes"] == sample and reply["duration"] == lifetime, "Timed media mismatch")
        a.stdin.close()
        b.stdin.close()
        check(a.wait(timeout=15) == b.wait(timeout=15) == 0, "JVM failed")
    print("PASS Android contact QR, ratchet, sealed direct and timed text, reloaded state, encrypted attachments, view-once claims, expiring media and private groups")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["build", "run", "self-test"])
    parser.add_argument("--kotlinc", default="kotlinc")
    parser.add_argument("--out", type=Path, default=HERE.parent / "build/interop")
    for key in PINS:
        parser.add_argument("--" + key + "-jar", type=Path, required=True)
    args = parser.parse_args()
    java = shutil.which("java")
    check(java, "Java 21 required by Android peer")
    runtime = subprocess.run([java, "-version"], capture_output=True, text=True, timeout=45, check=True)
    version = re.search(r'version "([0-9]+)', runtime.stderr + runtime.stdout)
    check(version and int(version[1]) >= 21, "Java 21 required by Android peer (class version 65)")
    directory = args.out.resolve()
    jar = directory / "android-peer.jar"
    fingerprint = directory / "peer.sha256"
    deps = []
    for field, hashes in PINS.items():
        path = getattr(args, field + "_jar").resolve(strict=True)
        check(os.pathsep not in str(path) and sha(path) in hashes, "Unrecognised " + field + " dependency")
        deps.append(str(path))
    check(os.pathsep not in str(jar), "Invalid build path")
    full = [ANDROID / (name + ".kt") for name in FULL] + DRIVERS
    support = helpers()
    source = hashlib.sha256((support + "".join(map(sha, full))).encode()).hexdigest()
    if args.action == "build":
        compiler = shutil.which(args.kotlinc)
        check(compiler, "Install kotlinc or specify --kotlinc")
        directory.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=directory) as temp:
            helper = Path(temp) / "DirectHelpers.kt"
            helper.write_text(support, encoding="utf8")
            product = Path(temp) / jar.name
            subprocess.run([compiler, "-no-stdlib", "-no-reflect", "-jvm-target", "21",
                            "-classpath", os.pathsep.join(deps), "-d", product, *full, helper], check=True)
            os.replace(product, jar)
            fingerprint.write_text(source + "\n" + sha(jar) + "\n", encoding="ascii")
        return
    check(fingerprint.read_text(encoding="ascii").splitlines() == [source, sha(jar)], "Rebuild Android peer")
    command = [java, "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([str(jar), *deps]), MAIN]
    if args.action == "run":
        os.execv(java, command)
    self_test(command)


if __name__ == "__main__":
    main()
