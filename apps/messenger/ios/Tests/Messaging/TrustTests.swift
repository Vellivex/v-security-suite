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
