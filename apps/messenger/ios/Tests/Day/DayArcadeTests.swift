// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class DayArcadeTests: XCTestCase {
    private let key = "cd5e007341c35ab9"

    func testAllTwentyFourGameHeadersRoundTripAndRejectTamperedDescriptions() {
        let games = DayActivity.allCases.filter(\.game)
        XCTAssertEqual(games.count,24)
        for game in games {
            let value: String
            switch game {
            case .stars: value = "6"
            case .draw: value = "30"
            case .cup: value = "905.500.600"
            case .chess: value = "e2e4"
            case .sketch: value = DayTable.sketch([0,3,21,255])
            case .either,.dare,.escape: value = "1"
            case .friends: value = "?"
            default: value = "405"
            }
            let post = DayPost(kind:game,key:key,reply:false,value:value)
            XCTAssertEqual(DayPost.parse(post.text),post)
            if game.arcadeName != nil {
                XCTAssertNil(DayPost.parse(post.text.replacingOccurrences(of:"Challenge",with:"Reply")))
            } else {
                XCTAssertNil(DayPost.parse(post.text.replacingOccurrences(of:"Challenge",with:"Vote")))
            }
            XCTAssertNil(DayPost.parse(post.text + "\n"))
        }
        let tournament = DayPost(kind:.cup,key:key,reply:false,value:"905.500.600")
        XCTAssertEqual(tournament.text,"Group tournament · Challenge\nThree events · 2005 / 3000\nVA1 Cup \(key) Open - 905.500.600")
        for malformed in ["1.2","+1.0.8","9.0.000","6.2.1001"] {
            XCTAssertNil(DayPost.parse(DayPost(kind:.cup,key:key,reply:false,value:malformed).text))
        }
        XCTAssertNil(DayPost.parse(DayPost(kind:.draw,key:key,reply:false,value:"32").text))
        let golf = DayPost(kind:.golf,key:key,reply:false,value:"760")
        XCTAssertEqual(golf.text,"Golf · Challenge\n760 / 1000 points\nVA1 Golf \(key) Open - 760")
        XCTAssertNil(DayPost.parse(golf.text.replacingOccurrences(of:"760",with:"0760")))
        XCTAssertNil(DayPost.parse(golf.text.replacingOccurrences(of:"Open",with:"Vote")))
    }

    func testDailyUTCRotationCourseAndParticipantLimits() throws {
        let day = "20280229"
        let kind = try XCTUnwrap(DayTable.daily(day))
        XCTAssertNil(DayTable.daily("20290229"))
        XCTAssertNil(DayTable.daily("20260230000"))
        let dates = (1...13).compactMap { DayTable.daily(String(format:"202612%02d",$0)) }
        XCTAssertEqual(Set(dates).count,13)
        let post = DayPost(kind:kind,key:key,reply:false,value:"11",day:day)
        XCTAssertEqual(post.course,"daily-20280229")
        XCTAssertEqual(DayPost.parse(post.text),post)
        XCTAssertTrue(post.label.hasSuffix("29/02/2028"))
        let other = DayPost(kind:kind,key:key,reply:true,value:"10")
        let root = DayEvent(id:"1",own:false,text:post.text)
        let wrong = DayEvent(id:"2",own:true,text:other.text)
        var reply = other
        reply.day = day
        let right = DayEvent(id:"3",own:true,text:reply.text)
        XCTAssertTrue(DayRound.accepts(reply,events:[root]))
        XCTAssertFalse(DayRound.accepts(reply,events:[root,right]))
        XCTAssertFalse(DayRound.accepts(other,events:[root]))
        XCTAssertFalse(DayRound.accepts(reply,events:[]))
        XCTAssertFalse(DayRound.accepts(post,events:[root]))
        XCTAssertNil(DayRound.collect([root,wrong]).first?.mine)
        XCTAssertEqual(DayRound.collect([root,wrong,right]).first?.mine,"10")
    }

    func testSportsRejectTimeoutsOffTableInputsAndPrematureReactions() {
        let timed: [DayActivity] = [.box,.reel,.shift,.reaction,.pool,.putt,.golf,.darts,.bowl]
        for kind in timed {
            for index in 0..<5 {
                let sport = DaySport(kind,key,index)
                XCTAssertEqual(sport.shot(DayTap(ms:sport.limit,point:.centre)).points,0)
                XCTAssertEqual(sport.shot(DayTap(ms:-1,point:.centre)).points,0)
                XCTAssertEqual(sport.shot(DayTap(ms:100,point:DayPoint(.nan,0))).points,0)
                if sport.signal { XCTAssertEqual(sport.shot(DayTap(ms:sport.cue - 1,point:.centre)).points,0) }
                for n in 0..<100 {
                    let ms = sport.limit * n / 100
                    let first = DayTap(ms:ms/2,point:.centre)
                    let shot = sport.shot(DayTap(ms:ms,point:DayPoint(Float(n*10),Float(n*7))),first:first)
                    XCTAssertTrue((0...200).contains(shot.points))
                }
            }
        }
    }

    func testPhysicsAllowWinningShotsOnBothRailsAndVaryBySeed() {
        for i in 0..<100 {
            let seed = "table\(i)"
            let pool = DaySport(.pool,seed,i%5)
            let aim = pool.ball - (pool.pocket - pool.ball).unit * 56
            XCTAssertEqual(pool.shot(DayTap(ms:1200,point:aim)).points,200)
            let golf = DaySport(.golf,seed,i%5)
            XCTAssertEqual(golf.shot(DayTap(ms:1200,point:golf.green - golf.wind)).points,200)
            let putt = DaySport(.putt,seed,i%5)
            for wall: Float in [60,940] {
                let part = (wall - putt.tee.x) / (2 * wall - putt.cup.x - putt.tee.x)
                let y = putt.tee.y + (putt.cup.y - putt.tee.y) * part
                XCTAssertEqual(putt.shot(DayTap(ms:1000,point:DayPoint(wall,y))).points,200)
            }
            let ring = DaySport(.box,seed,i%5)
            XCTAssertEqual(ring.shot(DayTap(ms:ring.cue + 80,point:ring.duck ? ring.tee : ring.opening)).points,200)
        }
        XCTAssertEqual(DaySport(.reaction,"0123456789abcdef",3).cue,1071)
        XCTAssertEqual(DaySport(.darts,"0123456789abcdef",0).angle,3.28134799,accuracy:0.00001)
    }

    func testCardsQuizAndFleetReproduceOnTheSameCourse() {
        let first = DayTable.hand(key,mask:31)
        for mask in 0...31 {
            let other = DayTable.hand(key,mask:mask)
            XCTAssertEqual(Set(other.cards).count,5)
            for i in 0..<5 { XCTAssertEqual(first.cards[i] == other.cards[i],mask & (1 << i) != 0) }
        }
        for n in 0..<40 {
            let seed = key + String(n)
            let ships = DayTable.fleet(seed)
            XCTAssertEqual(ships.count,7)
            XCTAssertTrue(ships.allSatisfy { (0...35).contains($0) })
            let quiz = DayTable.questions(seed)
            XCTAssertEqual(quiz.map(\.prompt),DayTable.questions(seed).map(\.prompt))
            XCTAssertEqual(Set(quiz.map(\.prompt)).count,5)
            for item in quiz {
                XCTAssertEqual(Set(item.options).count,4)
                XCTAssertTrue(item.options.contains(item.correct))
            }
        }
        XCTAssertEqual(DayTable.fleetScore(7,7),1000)
        XCTAssertEqual(DayTable.fleetScore(7,14),860)
    }

    func testHockeyStepsAreBoundedAndFinalResultFreezesThePuck() {
        var start = DayHockey(key,1)
        let paddle = DayPoint(200,550)
        start.step(paddle,ms:5000)
        XCTAssertEqual(start.elapsed,200)
        start.elapsed = 11990
        start.step(paddle,ms:20)
        XCTAssertEqual(start.result?.points,80)
        var goal = DayHockey(key,1)
        goal.keeper = DayPoint(200,110)
        goal.puck = DayPoint(500,47)
        goal.velocity = DayPoint(0,-750)
        goal.step(paddle,ms:16)
        XCTAssertEqual(goal.result?.points,200)
        let atGoal = goal.puck
        goal.step(paddle,ms:100)
        XCTAssertEqual(goal.puck,atGoal)
        for index in 0..<5 {
            var match = DayHockey(key,index)
            for _ in 0..<755 { match.step(paddle,ms:16) }
            XCTAssertNotNil(match.result)
            XCTAssertTrue(match.puck.valid && match.player.valid && match.keeper.valid)
        }
    }
}
