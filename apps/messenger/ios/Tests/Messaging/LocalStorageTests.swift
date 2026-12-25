// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
import CryptoKit
import Security
@testable import Vellivex

final class LocalStorageTests: XCTestCase {
    private func fixture() throws -> VxSession {
        try VxSession(vxData(["user_id":"@vx_"+String(repeating:"a",count:32)+":messenger.vellivex.com",
                                "device_id":"FIXTURE","access_token":"local-unit-test-only"]))
    }

    func testSealedLocalHistoryDeletionAndNoStaleWrites() throws {
        let store = VxStore(service:"com.vellivex.iphone.xctest."+UUID().uuidString)
        let account = try fixture()
        defer { try? store.erase(account) }
        XCTAssertNil(try store.read())
        try store.save(account,fresh:true)
        XCTAssertEqual(try store.read()?.id,account.id)
        XCTAssertThrowsError(try store.save(fixture(),fresh:true))
        let directory = try store.directory(account)
        XCTAssertEqual(try directory.resourceValues(forKeys:[.isExcludedFromBackupKey]).isExcludedFromBackup,true)
        let sample = "This is a local synthetic chat 🔒"
        try store.write(sample,key:"one",session:account)
        try store.write("Another",key:"two",session:account)
        XCTAssertEqual(try store.load(String.self,key:"one",session:account),sample)
        let files = try FileManager.default.contentsOfDirectory(at:directory,includingPropertiesForKeys:nil).filter { $0.pathExtension == "vx" }
        XCTAssertEqual(files.count,2)
        let values = try files.map { try Data(contentsOf:$0) }
        for bytes in values { XCTAssertNil(bytes.range(of:Data(sample.utf8))) }
        try values[0].write(to:files[1],options:.atomic)
        try values[1].write(to:files[0],options:.atomic)
        XCTAssertThrowsError(try store.load(String.self,key:"one",session:account))
        XCTAssertThrowsError(try store.load(String.self,key:"two",session:account))
        try store.erase(account)
        try store.finishRemoval()
        XCTAssertFalse(FileManager.default.fileExists(atPath:directory.path))
        XCTAssertNil(try store.read())
        XCTAssertThrowsError(try store.write(sample,key:"one",session:account))
        XCTAssertThrowsError(try store.load(String.self,key:"one",session:account))
        XCTAssertFalse(FileManager.default.fileExists(atPath:directory.path))
    }

    func testStorageRejectsUnexpectedKeychainProtectionWithoutReplacingSession() throws {
        let service = "com.vellivex.iphone.xctest."+UUID().uuidString
        let store = VxStore(service:service)
        let account = try fixture()
        let query: [String:Any] = [
            kSecClass as String:kSecClassGenericPassword, kSecAttrService as String:service,
            kSecAttrAccount as String:"session", kSecAttrSynchronizable as String:false]
        defer { _ = SecItemDelete(query as CFDictionary) }
        try store.save(account,fresh:true)
        let fields: [String:Any] = [kSecAttrAccessible as String:kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        XCTAssertEqual(SecItemUpdate(query as CFDictionary,fields as CFDictionary),errSecSuccess)
        XCTAssertThrowsError(try store.read())
        XCTAssertThrowsError(try store.save(account))
        XCTAssertThrowsError(try store.load(String.self,key:"one",session:account))
        XCTAssertThrowsError(try store.save(fixture(),fresh:true))
    }

    func testInterruptedCleanupResumesWithoutSessionAndCannotRemoveDifferentAccount() throws {
        let service = "com.vellivex.iphone.xctest."+UUID().uuidString
        let store = VxStore(service:service)
        let old = try fixture(), newer = try fixture()
        let folder = try store.directory(old)
        let suffix = SHA256.hash(data:Data(service.utf8)).prefix(12).map { String(format:"%02x",$0) }.joined()
        let marker = folder.deletingLastPathComponent().appendingPathComponent(".vx-retire-"+suffix)
        defer {
            try? FileManager.default.removeItem(at:marker)
            try? FileManager.default.removeItem(at:folder)
            try? store.erase(newer)
        }
        try Data(old.id.uuidString.utf8).write(to:marker)
        try store.finishRemoval()
        XCTAssertFalse(FileManager.default.fileExists(atPath:folder.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath:marker.path))
        try store.save(newer,fresh:true)
        try Data(old.id.uuidString.utf8).write(to:marker)
        XCTAssertThrowsError(try store.finishRemoval())
        XCTAssertEqual(try store.read()?.id,newer.id)
        XCTAssertThrowsError(try store.erase(old))
        XCTAssertEqual(try store.read()?.id,newer.id)
    }

    func testOnlyReceiptRoutesCanUseTheAnonymousCredential() throws {
        let secret = Data(repeating:3,count:32).sealedBase64URL
        let body = try vxData(["credential":secret])
        for suffix in ["execute","replace-v1/status"] {
            let path = VxHTTP.service+"erasure/"+suffix
            XCTAssertTrue(VxHTTP.receiptOnly(path))
            let request = try VxHTTP.make("POST",path,body:body,token:nil)
            XCTAssertNil(request.value(forHTTPHeaderField:"Authorization"))
            XCTAssertThrowsError(try VxHTTP.make("POST",path,body:body,token:"dummy"))
            XCTAssertThrowsError(try VxHTTP.make("GET",path,body:body,token:nil))
            XCTAssertThrowsError(try VxHTTP.make("POST",path,body:vxData(["credential":secret,"action":"close"]),token:nil))
            XCTAssertThrowsError(try VxHTTP.make("POST",path,body:vxData(["credential":"short"]),token:nil))
        }
        for suffix in ["status","replace-v1/request","replace-v1/confirm","execute?"] {
            XCTAssertFalse(VxHTTP.receiptOnly(VxHTTP.service+"erasure/"+suffix))
        }
    }

    func testSignedInAndAnonymousRoutesAreSeparate() throws {
        let content = try vxData(["id":"x","mailbox":"m","access":"a","data":"d"])
        XCTAssertThrowsError(try VxHTTP.make("POST",VxHTTP.sealed+"send",body:content,token:"dummy"))
        XCTAssertThrowsError(try VxHTTP.make("POST",VxHTTP.sealed+"poll",body:content,token:nil))
        XCTAssertThrowsError(try VxHTTP.make("POST",VxHTTP.log+"log",body:Data("{}".utf8),token:"dummy"))
        XCTAssertThrowsError(try VxHTTP.make("POST","//fixture.invalid",body:nil,token:"dummy"))
        XCTAssertThrowsError(try VxHTTP.make("GET","/_matrix/../../other",body:nil,token:"dummy"))
        let log = try VxHTTP.make("POST",VxHTTP.log+"log",body:Data("{}".utf8),token:nil)
        XCTAssertNil(log.value(forHTTPHeaderField:"Authorization"))
        XCTAssertFalse(log.httpShouldHandleCookies)
        XCTAssertEqual(log.value(forHTTPHeaderField:"Cache-Control"),"no-store")
    }
}
