#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Offline app-source compatibility. Runs the actual Android and Apple codecs in separate processes.

Run from the repository root on macOS with Swift, JDK 17+ and Kotlin 2.x installed.
python3 apps/messenger/ios/Scripts/call_interop.py --json-jar /path/to/json-20250517.jar
For a bare Kotlin compiler, pass --kotlinc /path/to/wrapper --stdlib-jar /path/to/kotlin-stdlib.jar.
The wrapper must invoke org.jetbrains.kotlin.cli.jvm.K2JVMCompiler with its compiler dependencies.
No credentials, server or call service needed. Any stderr contains test-only verdicts.
"""
import argparse, hashlib, os, shutil, subprocess, tempfile
from pathlib import Path

KOTLIN = r"""
package com.vellivex.messenger
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
"""

DRIVER = r"""
private const val room = "!test:example.test"
private const val android = "@android:example.test"
private const val ios = "@iphone:example.test"
private const val answer = "{\"type\":\"answer\",\"sdp\":\"v=0\\r\\n\",\"allowRestart\":true}"
private const val accept = "{\"type\":\"accept\"}"
private const val offer = "{\"type\":\"offer\",\"sdp\":\"v=0\\r\\n\"}"
private fun packet() = requireNotNull(readLine())
private fun reply(value: String) { println(value); System.out.flush() }

// Called only by the generated-media harness on loopback. Process one call
// per process, through the real Android invitation and signalling codecs.
private fun mediaPeer() {
    val start = JSONObject(packet())
    val caller = start.getBoolean("caller")
    val video = start.getBoolean("video")
    val invite = if (caller) newMessengerCallInvite(room,android,ios,video)
        else requireNotNull(parseMessengerCallInvite(JSONObject(start.getString("invite"))))
    check(invite.video == video && invite.isCurrent(room, if(caller) android else ios, if(caller) ios else android))
    val cipher = MessengerCallCipher(invite,android)
    try {
        reply(JSONObject().put("keys",invite.mediaKeys(caller)).put("invite",invite.toCallContent()).toString())
        while (true) {
            val request = JSONObject(readLine() ?: return)
            val result = if (request.has("open")) cipher.open(request.getString("open"))
                else cipher.seal(request.getString("seal"))
            reply(JSONObject().put("result",result).toString())
        }
    } finally { cipher.close() }
}

fun main(args: Array<String>) {
    if (args.singleOrNull() == "media") return mediaPeer()
    if (args.singleOrNull() == "vector") {
        fun field(start: Int, size: Int) = callEncoder.encodeToString(ByteArray(size) { (start + it).toByte() })
        val guest = MessengerCallInvite(field(0,16),room,android,ios,true,2_000_000_090_000L,field(16,32),field(48,32),field(80,32))
        val sender = MessengerCallCipher(guest,android)
        reply(guest.toCallContent())
        reply(sender.seal(offer))
        reply(sender.seal(offer))
        return
    }
    for (video in listOf(false,true)) for (calling in listOf(true,false)) {
        val invite = if (calling) newMessengerCallInvite(room,android,ios,video)
            else requireNotNull(parseMessengerCallInvite(JSONObject(packet())))
        check(invite.video == video && invite.isCurrent(room, if(calling) android else ios, if(calling) ios else android))
        val cipher = MessengerCallCipher(invite,android)
        try {
            if (calling) {
                reply(invite.toCallContent())
                check(cipher.open(packet())==accept)
                reply(cipher.seal(offer))
                val response=packet()
                check(cipher.open(response)==answer)
                check(runCatching { cipher.open(response) }.isFailure)
            } else {
                reply(cipher.seal(accept))
                val signal=packet()
                check(cipher.open(signal)==offer)
                check(runCatching { cipher.open(signal) }.isFailure)
                reply(cipher.seal(answer))
            }
        } finally { cipher.close() }
    }
    System.err.println("PASS Android Alpha 55 caller and recipient, voice and video")
}
"""

SWIFT = r"""
import Foundation
@main struct Peer {
    static func packet() throws -> String {
        guard let s = readLine() else { throw CallFailure.signal }
        return s
    }
    static func reply(_ s: String) { FileHandle.standardOutput.write(Data((s + "\n").utf8)) }
    static func check(_ value: Bool) throws { if !value { throw CallFailure.signal } }
    static func main() throws {
        let room = "!test:example.test", android = "@android:example.test", ios = "@iphone:example.test"
        if CommandLine.arguments.last == "media" {
            struct Start: Decodable { let caller, video: Bool; let invite: String? }
            struct Message: Decodable { let open, seal: String? }
            let start = try JSONDecoder().decode(Start.self, from: Data(try packet().utf8))
            let invite: CallInvitation
            if start.caller {
                invite = try CallInvitation.make(roomID: room, caller: ios, callee: android, video: start.video)
            } else {
                invite = try CallInvitation.parse(content: Data((start.invite ?? "").utf8), roomID: room, sender: android, userID: ios)
            }
            try check(invite.video == start.video)
            let cipher = try CallSignalCipher(invite, userID: ios)
            defer { cipher.close() }
            let ready: [String: Any] = ["keys": try invite.mediaKeys(for: ios), "invite": String(decoding: try invite.content(), as: UTF8.self)]
            reply(String(decoding: try JSONSerialization.data(withJSONObject:ready), as: UTF8.self))
            var sequence = 0
            while let command = readLine() {
                let request = try JSONDecoder().decode(Message.self, from: Data(command.utf8))
                let result: String
                if let encrypted = request.open {
                    sequence += 1
                    result = try cipher.open(encrypted,sequence:sequence)
                } else if let clear = request.seal {
                    result = try cipher.seal(clear)
                } else { throw CallFailure.signal }
                reply(String(decoding: try JSONEncoder().encode(["result":result]), as: UTF8.self))
            }
            return
        }
        let answer = #"{"type":"answer","sdp":"v=0\r\n","allowRestart":true}"#
        let offer = #"{"type":"offer","sdp":"v=0\r\n"}"#
        let accept = #"{"type":"accept"}"#
        for video in [false,true] {
            for calling in [false,true] {
                let invite: CallInvitation
                if calling {
                    invite = try CallInvitation.make(roomID: room, caller: ios, callee: android, video: video)
                } else {
                    invite = try CallInvitation.parse(content: Data(packet().utf8), roomID: room, sender: android, userID: ios)
                }
                try check(invite.video == video)
                let cipher = try CallSignalCipher(invite, userID: ios)
                defer { cipher.close() }
                if calling {
                    reply(String(decoding: try invite.content(), as: UTF8.self))
                    try check(cipher.open(packet(),sequence:1) == accept)
                    reply(try cipher.seal(offer))
                    let signal = try packet()
                    try check(cipher.open(signal,sequence:2) == answer)
                    try check((try? cipher.open(signal,sequence:3)) == nil)
                } else {
                    reply(try cipher.seal(accept))
                    let signal = try packet()
                    try check(cipher.open(signal,sequence:1) == offer)
                    try check((try? cipher.open(signal,sequence:2)) == nil)
                    reply(try cipher.seal(answer))
                }
            }
        }
        FileHandle.standardError.write(Data("PASS Swift caller and recipient, voice and video\n".utf8))
    }
}
"""

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root',type=Path,default=Path.cwd())
    parser.add_argument('--json-jar',type=Path,required=True)
    parser.add_argument('--kotlinc',default='kotlinc')
    parser.add_argument('--stdlib-jar',type=Path,help='Kotlin stdlib for a bare compiler wrapper')
    parser.add_argument('--swiftc',default='swiftc')
    parser.add_argument('--vectors',action='store_true')
    opts=parser.parse_args()
    if hashlib.sha256(opts.json_jar.read_bytes()).hexdigest()!='3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796':raise RuntimeError('Supply the Android org.json 20250517 test dependency')
    android=opts.root/'apps/messenger/android/app/src/main/java/com/vellivex/messenger/MessengerCallProtocol.kt'
    ios=opts.root/'apps/messenger/ios/Sources/Calls/CallWire.swift'
    raw=android.read_text()
    src=KOTLIN + raw[raw.index('private val callRandom'):raw.index('/** An unanswered')] + raw[raw.index('data class MessengerCallInvite('):raw.index('// Expire the protected cache entry')] + raw[raw.index('/** Authenticate direction'):raw.index('internal class MessengerCallRelay(')] + DRIVER
    with tempfile.TemporaryDirectory(prefix='call-interop-') as dst:
        root=Path(dst)
        kt=root/'Peer.kt'
        kt.write_text(src)
        jar=root/'peer.jar'
        deps=str(opts.json_jar)
        compiler=['-include-runtime']
        if opts.stdlib_jar:
            deps+=os.pathsep+str(opts.stdlib_jar)
            compiler=['-no-stdlib','-no-reflect']
        subprocess.run([opts.kotlinc,str(kt),'-classpath',deps,*compiler,'-d',str(jar)],check=True)
        run=['java','-classpath',str(jar)+os.pathsep+deps,'com.vellivex.messenger.PeerKt']
        if opts.vectors:
            subprocess.run([*run,'vector'],check=True)
            return
        sw=root/'Peer.swift'
        sw.write_text(SWIFT)
        binary=root/'peer'
        subprocess.run([opts.swiftc,'-swift-version','5','-parse-as-library',str(ios),str(sw),'-o',str(binary)],check=True)
        with subprocess.Popen(run,stdin=subprocess.PIPE,stdout=subprocess.PIPE) as kotlin:
            try:
                with subprocess.Popen([str(binary)],stdin=kotlin.stdout,stdout=kotlin.stdin) as swift:
                    try:
                        kotlin.stdout.close()
                        kotlin.stdin.close()
                        if swift.wait(timeout=30) or kotlin.wait(timeout=10):raise RuntimeError('Call interoperability failed')
                    finally:
                        if swift.poll() is None:swift.kill()
            finally:
                if kotlin.poll() is None:kotlin.kill()
        # Run the same binaries on the generated media's real SDP. No test
        # credentials, generated packets or shared keys are written to disk.
        media=ios.parents[2]/'build'/'interop'
        media.mkdir(exist_ok=True,parents=True)
        shutil.copy2(binary,media/'call-swift')
        shutil.copy2(jar,media/'call-android.jar')
        shutil.copy2(opts.json_jar,media/'call-json.jar')
        if opts.stdlib_jar: shutil.copy2(opts.stdlib_jar,media/'call-stdlib.jar')
    print('PASS encrypted Android/Swift direct-call invitation, accept, offer, answer and replay rejection')
if __name__=='__main__':main()
