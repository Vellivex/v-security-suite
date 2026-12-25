// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif
@testable import Vellivex

final class TrustTests: XCTestCase {
    private func hash(_ value: Data) -> Data { Data(SHA256.hash(data:value)) }
    func testContactCodeChecksEverySignedKey() throws {
        let a = "@vx_"+String(repeating:"a",count:32)+":messenger.vellivex.com"
        let b = "@vx_"+String(repeating:"b",count:32)+":messenger.vellivex.com"
        var masters = VXJSON(), signers = VXJSON(), devices = VXJSON(), pins = [String:String]()
        for (user,deviceID) in [(a,"A"),(b,"B")] {
            let root = Curve25519.Signing.PrivateKey(), selfSign = Curve25519.Signing.PrivateKey(), dev = Curve25519.Signing.PrivateKey()
            func pub(_ key: Curve25519.Signing.PrivateKey) -> String {
                key.publicKey.rawRepresentation.base64EncodedString().replacingOccurrences(of:"=",with:"")
            }
            let master = pub(root), signer = pub(selfSign)
            pins[user] = master
            masters[user] = ["user_id":user,"usage":["master"],"keys":["ed25519:"+master:master]] as VXJSON
            var endorsed: VXJSON = ["user_id":user,"usage":["self_signing"],"keys":["ed25519:"+signer:signer]]
            endorsed["signatures"] = [user:["ed25519:"+master:try root.signature(for:VxDirectory.signedBytes(endorsed)).base64EncodedString()]]
            signers[user] = endorsed
            var details: VXJSON = ["user_id":user,"device_id":deviceID,
                "algorithms":["m.olm.v1.curve25519-aes-sha2","m.megolm.v1.aes-sha2"],
                "keys":["ed25519:"+deviceID:pub(dev),"curve25519:"+deviceID:pub(Curve25519.Signing.PrivateKey())]]
            let signed = try VxDirectory.signedBytes(details)
            details["signatures"] = [user:["ed25519:"+deviceID:try dev.signature(for:signed).base64EncodedString(),
                                          "ed25519:"+signer:try selfSign.signature(for:signed).base64EncodedString()]]
            details["unsigned"] = ["age":123]
            devices[user] = [deviceID:details]
        }
        func binding(_ first: Bool) throws -> VxPair {
            let one = first ? a:b, two = first ? b:a
            let bytes = try vxData(["master_keys":masters,"self_signing_keys":signers,"device_keys":devices])
            return try VxDirectory.bind(owner:one,device:first ? "A":"B",ownerKey:XCTUnwrap(pins[one]),peer:two,
                                        peerKey:XCTUnwrap(pins[two]),room:"!demo:fixture.test",reply:bytes)
        }
        let x = try binding(true), y = try binding(false)
        XCTAssertEqual(x.tag,y.tag)
        XCTAssertEqual(x.continuity,y.continuity)
        XCTAssertEqual(x.mine,y.other)
        let pinned = pins[a]
        pins[a] = pins[b]
        XCTAssertThrowsError(try binding(true))
        pins[a] = pinned
        var byUser = try XCTUnwrap(devices[b] as? [String:VXJSON])
        byUser["B"]?["device_id"] = "replacement"
        devices[b] = byUser
        XCTAssertThrowsError(try binding(true))
    }
    func testSignedLogTamperRollbackAndRevocation() throws {
        let signer = Curve25519.Signing.PrivateKey()
        let key = Data([1])+signer.publicKey.rawRepresentation
        let prefix = Data("messenger.vellivex.com/keys/v1\n".utf8)
        let label = hash(prefix+key).prefix(4)
        let user = "@vx_"+String(repeating:"a",count:32)+":messenger.vellivex.com"
        let master = Data(repeating:55,count:32)
        let id = hash(Data("Vellivex/Account/v1\0".utf8)+Data(user.utf8))
        let proof = hash(Data("Vellivex/Master/v1\0".utf8)+id+master)
        let entry = Data([1])+id+proof, removal = Data([2])+id+Data(repeating:0,count:32)
        let first = hash(Data([0])+entry), second = hash(Data([0])+removal)
        func snapshot(_ leaves: Data, _ digest: Data) throws -> Data {
            let body = prefix+Data("\(leaves.count/65)\n\(digest.base64EncodedString())\n".utf8)
            let signature = try Data(label)+signer.signature(for:body)
            let note = String(decoding:body,as:UTF8.self)+"\n— messenger.vellivex.com/keys/v1 "+signature.base64EncodedString()+"\n"
            return try vxData(["checkpoint":note,"leaves":leaves.base64EncodedString()])
        }
        let a = try snapshot(entry,first)
        let before = try VxLog(response:a,previous:nil,signingKey:key)
        XCTAssertEqual(try before.status(user,master:master.base64EncodedString()),.match)
        XCTAssertThrowsError(try before.requireCurrent(user,master:Data(repeating:1,count:32).base64EncodedString()))
        let b = try snapshot(entry+removal,hash(Data([1])+first+second))
        let after = try VxLog(response:b,previous:before.checkpoint,signingKey:key)
        XCTAssertEqual(try after.status(user,master:master.base64EncodedString()),.revoked)
        XCTAssertThrowsError(try VxLog(response:a,previous:after.checkpoint,signingKey:key))
        XCTAssertThrowsError(try VxLog(response:snapshot(removal,first),previous:nil,signingKey:key))
        let alternate = Data([1])+id+Data(repeating:7,count:32)
        let fork = try snapshot(alternate,hash(Data([0])+alternate))
        XCTAssertThrowsError(try VxLog(response:fork,previous:before.checkpoint,signingKey:key))
        XCTAssertThrowsError(try VxLog(response:a,previous:nil))
    }
    func testPinnedWitnessFreshnessIdentityAndCoverage() throws {
        let service = "messenger.vellivex.com/keys/v1"
        let name = "independent.example.test/log-reader"
        let signer = Curve25519.Signing.PrivateKey()
        let witness = Curve25519.Signing.PrivateKey()
        let attacker = Curve25519.Signing.PrivateKey()
        let now: Int64 = 1_900_000_000
        let operatorKey = Data([1]) + signer.publicKey.rawRepresentation
        func label(_ value: String, _ key: Data) -> Data {
            Data(hash(Data((value+"\n").utf8)+key).prefix(4))
        }
        func pin(_ identity: String, _ publicKey: Data) -> String {
            let key = Data([4])+publicKey
            let digest = label(identity,key).map { String(format:"%02x",$0) }.joined()
            return identity+"+"+digest+"+"+key.base64EncodedString()
        }
        let expected = pin(name,witness.publicKey.rawRepresentation)
        let owner = "@vx_"+String(repeating:"b",count:32)+":messenger.vellivex.com"
        let master = Data(repeating:55,count:32)
        let id = hash(Data("Vellivex/Account/v1\0".utf8)+Data(owner.utf8))
        let leaf = Data([1])+id+hash(Data("Vellivex/Master/v1\0".utf8)+id+master)
        let root = hash(Data([0])+leaf).base64EncodedString()
        let body = service+"\n1\n"+root+"\n"
        let operatorSignature = try signer.signature(for:Data(body.utf8))
        let operatorNote = body+"\n— "+service+" "+(label(service,operatorKey)+operatorSignature).base64EncodedString()+"\n"
        func receipt(_ seconds: Int64, key: Curve25519.Signing.PrivateKey? = nil) throws -> String {
            let signed = Data(("cosignature/v1\ntime "+String(seconds)+"\n"+body).utf8)
            var bytes = label(name,Data([4])+witness.publicKey.rawRepresentation)
            bytes += withUnsafeBytes(of:seconds.bigEndian) { Data($0) }
            let signature = try (key ?? witness).signature(for:signed)
            bytes.append(signature)
            return "— "+name+" "+bytes.base64EncodedString()+"\n"
        }
        func read(_ extra: String, trust: String?) throws -> VxLog {
            let response = try vxData(["checkpoint":operatorNote+extra,"leaves":leaf.base64EncodedString()])
            return try VxLog(response:response,previous:operatorNote,signingKey:operatorKey,witnessPin:trust,now:now)
        }
        let approved = try receipt(now)
        let live = try read(approved,trust:expected)
        XCTAssertTrue(live.witnessed)
        XCTAssertTrue(live.current(at:now+86_400))
        XCTAssertFalse(live.current(at:now+86_401))
        XCTAssertNoThrow(try live.requireCurrent(owner,master:master.base64EncodedString()))
        let missing = "@vx_"+String(repeating:"d",count:32)+":messenger.vellivex.com"
        XCTAssertThrowsError(try live.requireCurrent(missing,master:master.base64EncodedString()))
        let alpha = try read(approved,trust:nil)
        XCTAssertFalse(alpha.witnessed)
        XCTAssertNoThrow(try alpha.requireCurrent(missing,master:master.base64EncodedString()))
        XCTAssertNoThrow(try read(receipt(now-86_400),trust:expected))
        XCTAssertNoThrow(try read(receipt(now+300),trust:expected))
        XCTAssertThrowsError(try read(receipt(now-86_401),trust:expected))
        XCTAssertThrowsError(try read(receipt(now+301),trust:expected))
        XCTAssertThrowsError(try read(receipt(0),trust:expected))
        XCTAssertThrowsError(try read("",trust:expected))
        XCTAssertThrowsError(try read(approved+approved,trust:expected))
        XCTAssertThrowsError(try read(receipt(now,key:attacker),trust:expected))
        XCTAssertThrowsError(try read(approved,trust:pin(name,attacker.publicKey.rawRepresentation)))
        XCTAssertThrowsError(try read(approved,trust:pin(name,signer.publicKey.rawRepresentation)))
        XCTAssertThrowsError(try read(approved,trust:pin(service,witness.publicKey.rawRepresentation)))
        XCTAssertThrowsError(try read(approved,trust:""))
    }
    func testHardenedPassCannotMoveAccountsOrOutliveExpiry() throws {
        let issuer = P256.Signing.PrivateKey(), user = "@user:fixture.test"
        let claims = Data("vellivex-messenger-hardened\n\(user)\n100\n200".utf8)
        func url(_ data: Data) -> String {
            data.base64EncodedString().replacingOccurrences(of:"=",with:"").replacingOccurrences(of:"+",with:"-")
                .replacingOccurrences(of:"/",with:"_")
        }
        let body = "VXH1."+url(claims)
        let ticket = try body+"."+url(issuer.signature(for:Data(body.utf8)).derRepresentation)
        let key = issuer.publicKey.derRepresentation
        XCTAssertEqual(try VxPass.expiry(ticket,user:user,issuer:key,now:100),200)
        XCTAssertThrowsError(try VxPass.expiry(ticket,user:user,issuer:key,now:200))
        XCTAssertThrowsError(try VxPass.expiry(ticket,user:user,issuer:key,now:99))
        XCTAssertThrowsError(try VxPass.expiry(ticket,user:"@other:fixture.test",issuer:key,now:125))
        XCTAssertThrowsError(try VxPass.expiry(ticket+"x",user:user,issuer:key,now:125))
    }
}
