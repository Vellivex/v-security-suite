// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
import WebKit
@testable import Vellivex

final class OnlineToolTests: XCTestCase {
    func testReviewedOnlineDestinationsSeparateServicesAndKeepVaultOffline() throws {
        let broker = "https://call.vellivex.com"
        XCTAssertEqual(OnlineTool.allCases.count,7)
        for chosen in OnlineTool.allCases {
            XCTAssertTrue(chosen.isPage(URL(string:chosen.entry)))
            XCTAssertTrue(chosen.permits(URL(string:chosen.entry),main:true))
            XCTAssertTrue(chosen.permits(URL(string:broker+"/access?flow=test"),main:true))
            XCTAssertFalse(chosen.isPage(URL(string:broker+"/access?flow=test")))
            XCTAssertFalse(chosen.permits(URL(string:chosen.entry),main:false))
            XCTAssertEqual(chosen.permits(URL(string:"https://challenges.cloudflare.com/widget"),main:false),chosen == .mail)
            for other in OnlineTool.allCases where other != chosen {
                XCTAssertFalse(chosen.isPage(URL(string:other.entry)))
            }
            for raw in ["http://"+chosen.host+chosen.path, "https://user@"+chosen.host+chosen.path,
                        "https://"+chosen.host+":8443"+chosen.path, "https://"+chosen.host+".invalid"+chosen.path,
                        "https://www.vellivex.com/offline/cipher/vault","https://www.vellivex.com/apps/cipher/relay",
                        "file:///tmp/untrusted.html","data:text/plain,example","javascript:void(0)",
                        "https://"+chosen.host+"/%2e%2e"+chosen.path,"https://call.vellivex.com/access/other"] {
                XCTAssertFalse(chosen.permits(URL(string:raw),main:true))
            }
            let rules = try XCTUnwrap(try JSONSerialization.jsonObject(with:Data(chosen.contentRules().utf8)) as? [VXJSON])
            XCTAssertEqual((rules.first?["action"] as? VXJSON)?["type"] as? String,"block")
            for address in [chosen.entry,broker+"/access?flow=example",broker+"/api/app-access/test"] {
                XCTAssertTrue(chosen.allowedResources.contains { address.range(of:$0,options:.regularExpression) != nil })
            }
        }
        XCTAssertEqual(Set(OnlineTool.allCases.filter(\.allowsMic)),[.call,.decoy])
    }

    func testNoCrossAccessBetweenPublicSMSAndDisposableMail() {
        let site = "https://www.vellivex.com"
        for tool in [OnlineTool.mail,.number] {
            func allowed(_ path: String) -> Bool {
                tool.allowedResources.contains { (site+path).range(of:$0,options:.regularExpression) != nil }
            }
            XCTAssertEqual(allowed("/api/mail/inbox"),tool == .mail)
            XCTAssertEqual(allowed("/api/public-sms?country=xx"),tool == .number)
            XCTAssertEqual(allowed("/api/public-sms-extra"),tool == .number)
            XCTAssertFalse(allowed("/api/public-sms-other"))
            XCTAssertFalse(allowed("/offline/cipher/vault"))
            XCTAssertFalse(allowed(".invalid"+tool.path))
        }
    }

    func testPublicToolsCanLoadOnlyTheirReviewedModules() {
        for tool in [OnlineTool.mail,.number] {
            func allowed(_ path: String) -> Bool {
                let url = "https://www.vellivex.com/" + path
                return tool.allowedResources.contains { url.range(of:$0,options:.regularExpression) != nil }
            }
            for suffix in ["","?v=7","#_"] {
                for asset in ["site.js","style.css","icon.svg"] { XCTAssertTrue(allowed(asset+suffix)) }
                XCTAssertEqual(allowed("mail-ui.js"+suffix),tool == .mail)
                XCTAssertEqual(allowed("sms-ui.js"+suffix),tool == .number)
            }
            for other in ["app.js","session.js","cipher-ui.js","site.js/other","site.js.else",
                          "site_jes","style.css.map","__access/unknown","__access/start/extra"] {
                XCTAssertFalse(allowed(other),other)
            }
        }
    }

    func testAllToolsCanCompleteEmailSignInAndReturnToTheirOwnOrigin() {
        let broker = "https://call.vellivex.com"
        let token = Data(repeating:3,count:32).sealedBase64URL
        for tool in OnlineTool.allCases {
            let host = "https://" + tool.host
            let next = tool.path.replacingOccurrences(of:"/",with:"%2F")
            let state = "?state=" + token + "&next=" + next + "#_"
            let pages = [host + "/__access/start" + state,broker + "/access?flow=" + token + "#_",
                         host + "/__access/finish?code=" + token + "&state=" + token + "#_",
                         host + "/__access/return" + state,tool.entry + "#_"]
            for page in pages { XCTAssertTrue(tool.permits(URL(string:page),main:true),page) }
            let resources = ["/access.css","/access-ui.js","/api/app-access/bootstrap?flow=" + token,
                             "/api/app-access/request-code","/api/app-access/verify-code",
                             "/api/app-access/continue","/api/app-access/logout"]
            for url in pages + resources.map({ broker + $0 }) {
                XCTAssertTrue(tool.allowedResources.contains { url.range(of:$0,options:.regularExpression) != nil },url)
            }
            XCTAssertFalse(tool.permits(URL(string:"https://other.example/__access/start"+state),main:true))
        }
    }

    func testOnlySuccessfulBrokerDocumentsAreEligibleForNativeApproval() throws {
        let token = Data(repeating:3,count:32).sealedBase64URL
        let base = "https://call.vellivex.com/access?flow=" + token
        func document(_ text: String, status: Int = 200, mime: String = "text/html") throws -> HTTPURLResponse {
            let url = try XCTUnwrap(URL(string:text))
            return try XCTUnwrap(HTTPURLResponse(url:url,statusCode:status,httpVersion:nil,
                                                 headerFields:["Content-Type":mime]))
        }
        XCTAssertEqual(ToolAccess.pageIdentifier(try document(base)),token)
        XCTAssertEqual(ToolAccess.pageIdentifier(try document(base+"#_")),token)
        XCTAssertNil(ToolAccess.pageIdentifier(try document(base,status:403)))
        XCTAssertNil(ToolAccess.pageIdentifier(try document(base,mime:"application/json")))
        for suffix in ["#","#anything","#_#_","#_other","&flow="+token,"%23_","&next=other","#_?x"] {
            XCTAssertNil(ToolAccess.identifier(URL(string:base+suffix)),suffix)
        }
        for host in ["other.example","call.vellivex.com:8443","user@call.vellivex.com","call.vellivex.com.invalid"] {
            XCTAssertNil(ToolAccess.identifier(URL(string:"https://"+host+"/access?flow="+token+"#_")))
        }
    }

    func testUnavailableNativeApprovalFallsBackToEmailWithoutAcceptingInvalidReplies() throws {
        let endpoint = try XCTUnwrap(URL(string:"https://call.vellivex.com/api/app-access/messenger-authorize"))
        func reply(_ code: Int, mime: String = "application/json") throws -> HTTPURLResponse {
            try XCTUnwrap(HTTPURLResponse(url:endpoint,statusCode:code,httpVersion:nil,headerFields:["Content-Type":mime]))
        }
        for status in [400,404,405,501,503] {
            XCTAssertThrowsError(try ToolAccess.checkReply(reply(status),expected:endpoint)) { error in
                XCTAssertEqual(error as? CallFailure,.http(status))
                XCTAssertTrue(ToolAccess.fallback(error).contains("service update"))
                XCTAssertTrue(ToolAccess.fallback(error).contains("eight-digit code"))
            }
        }
        XCTAssertTrue(ToolAccess.fallback(CallFailure.http(403)).contains("email form"))
        XCTAssertThrowsError(try ToolAccess.checkReply(reply(302),expected:endpoint))
        XCTAssertThrowsError(try ToolAccess.checkReply(reply(200,mime:"text/html"),expected:endpoint))
        XCTAssertThrowsError(try ToolAccess.checkReply(reply(200),expected:URL(string:"https://other.example/")))
        try ToolAccess.checkReply(reply(200),expected:endpoint)
        try ToolAccess.confirm(vxData(["authorized":true]))
        for invalid in [false,1,"true"] as [Any] {
            XCTAssertThrowsError(try ToolAccess.confirm(vxData(["authorized":invalid])))
        }
    }

    func testOnlineToolSessionClosesOnLockExpiryCaptureOrMaximum() {
        let id = UUID()
        func scope(_ now: Int64 = 90, grant: Bool = true, captured: Bool = false,
                   max: Bool = false, active: Bool = true, busy: Bool = false) -> OnlineToolScope? {
            OnlineToolScope.current(account:id,receipt:100,now:now,active:active,authorised:grant,
                                    captured:captured,maximum:max,busy:busy)
        }
        XCTAssertEqual(scope(),OnlineToolScope(session:id,expiry:100))
        XCTAssertNil(scope(100))
        XCTAssertNil(scope(grant:false))
        XCTAssertNil(scope(captured:true))
        XCTAssertNil(scope(max:true))
        XCTAssertNil(scope(active:false))
        XCTAssertNil(scope(busy:true))
    }

    @MainActor func testEveryToolContentRuleSetCompilesWithoutLoadingAPage() async throws {
        for selected in OnlineTool.allCases {
            _ = try await ToolBrowser.compile(selected)
        }
    }

    @MainActor func testToolSignInIsBoundToBrokerFlowAndUsesNoMessengerCredentials() throws {
        let flow = Data(repeating:9,count:32).sealedBase64URL
        let secret = Data(repeating:5,count:32).sealedBase64URL
        let base = "https://call.vellivex.com/access?flow="
        let url = try XCTUnwrap(URL(string:base+flow))
        let cookie = try XCTUnwrap(HTTPCookie(properties:[
            .domain:"call.vellivex.com",.name:"__Host-vellivex_apps_browser",.value:secret,.path:"/",.secure:"TRUE"
        ]))
        let valid = try XCTUnwrap(ToolAccess(tool:.number,address:url,cookies:[cookie]))
        let marked = try XCTUnwrap(URL(string:base+flow+"#_"))
        XCTAssertEqual(valid,ToolAccess(tool:.number,address:marked,cookies:[cookie]))
        XCTAssertNotEqual(valid,ToolAccess(tool:.mail,address:marked,cookies:[cookie]))
        let changed = try XCTUnwrap(HTTPCookie(properties:[
            .domain:"call.vellivex.com",.name:"__Host-vellivex_apps_browser",.value:flow,.path:"/",.secure:"TRUE"
        ]))
        XCTAssertNotEqual(valid,ToolAccess(tool:.number,address:marked,cookies:[changed]))
        XCTAssertNil(ToolAccess(tool:.mail,address:url,cookies:[]))
        XCTAssertNil(ToolAccess(tool:.key,address:url,cookies:[cookie,cookie]))
        for bad in [base+flow+"&flow="+flow,base+"wrong",base+flow+"#anything",
                    "https://other.example/access?flow="+flow] {
            XCTAssertNil(ToolAccess.identifier(URL(string:bad)))
        }
        let request = try valid.proofRequest("example@fixture.test")
        let fields = try vxObject(request)
        XCTAssertEqual(fields["flow"] as? String,flow)
        XCTAssertEqual(fields["audience"] as? String,"https://www.vellivex.com")
        XCTAssertEqual(fields["path"] as? String,"/apps/sms")
        XCTAssertFalse(String(decoding:request,as:UTF8.self).contains(secret))
        XCTAssertThrowsError(try valid.proofRequest("invalid"))
        let signed = "VXTOOLS1."+flow+"."+Data(repeating:11,count:64).sealedBase64URL
        let send = try ToolAccess.destination(vxData(["proof":signed]))
        XCTAssertEqual(send.url?.absoluteString,"https://call.vellivex.com/api/app-access/messenger-authorize")
        XCTAssertEqual(send.httpMethod,"POST")
        XCTAssertFalse(send.httpShouldHandleCookies)
        XCTAssertEqual(send.value(forHTTPHeaderField:"X-Vellivex-Client"),"ios-messenger")
        XCTAssertNil(send.value(forHTTPHeaderField:"Authorization"))
        XCTAssertNil(send.value(forHTTPHeaderField:"Cookie"))
        XCTAssertNil(send.value(forHTTPHeaderField:"Origin"))
        XCTAssertFalse(String(decoding:try XCTUnwrap(send.httpBody),as:UTF8.self).contains("fixture.test"))
        XCTAssertThrowsError(try ToolAccess.destination(vxData(["proof":"VXTOOLS1.bad"])))
    }
}
