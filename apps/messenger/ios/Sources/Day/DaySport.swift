// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

struct DayPoint: Equatable {
    var x: Float
    var y: Float
    init(_ x: Float,_ y: Float) { self.x = x; self.y = y }
    static func +(_ a: Self,_ b: Self) -> Self { Self(a.x + b.x,a.y + b.y) }
    static func -(_ a: Self,_ b: Self) -> Self { Self(a.x - b.x,a.y - b.y) }
    static func *(_ a: Self,_ b: Float) -> Self { Self(a.x * b,a.y * b) }
    func dot(_ p: Self) -> Float { x * p.x + y * p.y }
    var length: Float { hypot(x,y) }
    var unit: Self { length < 0.0001 ? Self(0,-1) : self * (1 / length) }
    var valid: Bool { (0...1000).contains(x) && (0...720).contains(y) }
    static let centre = Self(500,360)
}

struct DayTap {
    let ms: Int
    let point: DayPoint
}

struct DayShot {
    let points: Int
    let note: String
    let path: [DayPoint]
    var pins = Set<Int>()
    init(_ points: Int,_ note: String,_ path: [DayPoint] = []) {
        self.points = min(200,max(0,points)); self.note = note; self.path = path
    }
}

/// All gameplay coordinates use the same 1000 by 720 table and 32-bit
/// calculations as Android, regardless of device pixel density.
struct DaySport {
    let kind: DayActivity
    let index: Int
    let cue: Int
    let angle: Float
    let duck: Bool
    let opening: DayPoint
    let pins: [DayPoint]
    let green: DayPoint
    let wind: DayPoint
    let tee: DayPoint
    let cup: DayPoint
    let ball: DayPoint
    let pocket: DayPoint
    let white: DayPoint
    let tension: Float
    let gear: Float

    init(_ kind: DayActivity,_ key: String,_ index: Int) {
        self.kind = kind
        self.index = index
        var rng = DayGameSequence(key,"\(kind.arcadeName ?? "")-\(index)")
        cue = rng.cue()
        angle = rng.unit() * 6.28
        duck = rng.bound(3) == 0
        opening = DayPoint(rng.next(1) == 1 ? 370 : 630,rng.span(204,336))
        let pinX = rng.span(410,590)
        var layout = [DayPoint]()
        for row in 0...3 {
            for col in 0...row {
                layout.append(DayPoint(pinX + (Float(col) - Float(row) * 0.5) * 103,292 - Float(row) * 71))
            }
        }
        pins = layout
        green = DayPoint(rng.span(280,720),rng.span(146,388))
        let drift = rng.span(82,204)
        wind = DayPoint(drift * rng.sign(),rng.span(-92,92))
        tee = DayPoint(rng.span(352,648),622)
        cup = DayPoint(rng.span(310,690),113)
        ball = DayPoint(rng.span(380,620),rng.span(280,370))
        pocket = DayPoint([69,500,931][rng.bound(3)],64)
        white = DayPoint(min(848,max(152,ball.x + (ball.x - pocket.x) * 0.38 + rng.span(-68,68))),589)
        tension = rng.span(276,724)
        gear = rng.span(651,842)
    }

    var signal: Bool { [.box,.reaction,.reel].contains(kind) || (kind == .shift && index == 0) }
    var limit: Int {
        if signal { return cue + 1700 }
        if kind == .shift { return 2950 - index * 244 }
        return [.darts,.bowl].contains(kind) ? 8500 : 22_000
    }
    func second(_ ms: Int) -> Bool {
        [.bowl,.darts].contains(kind) || (kind == .reel && (cue...cue+1200).contains(ms))
    }

    func meter(_ ms: Int, phase: Float = 0) -> Float {
        let period: Float = 2080 - 160 * Float(index)
        return 500 + 405 * sin(angle + phase * 2.3 + 6.283185 * Float(ms % 30_000) / period)
    }
    func rpm(_ ms: Int) -> Float { 106 + 788 * min(1,max(0,Float(ms) / Float(limit))) }

    private func reflex(_ ms: Int) -> DayShot {
        if ms < cue { return DayShot(0,"False start") }
        let delay = ms - cue
        return DayShot(Int((200 - Float(delay - 145) * 0.32).rounded()),"\(delay) ms")
    }

    func shot(_ tap: DayTap, first: DayTap? = nil) -> DayShot {
        let ms = tap.ms, point = tap.point
        guard (0..<limit).contains(ms), point.valid, first?.point.valid != false,
              (0...ms).contains(first?.ms ?? 0) else { return DayShot(0,"Time up") }
        switch kind {
        case .reaction: return reflex(ms)
        case .box:
            guard ms >= cue else { return reflex(ms) }
            let landed = duck ? point.y >= 507 : (opening - point).length < 115
            return DayShot(landed ? reflex(ms).points : 0,landed ? (duck ? "Ducked" : "Counter") : "Guard up",[point])
        case .shift:
            if index == 0 { return reflex(ms) }
            let distance = abs(rpm(ms) - gear)
            let points = Int((200 - max(0,distance - 37) * 1.2).rounded())
            return DayShot(points,distance < 38 ? "Clean shift" : rpm(ms) > gear ? "Late shift" : "Early shift")
        case .reel:
            guard let first, second(first.ms) else { return DayShot(0,ms < cue ? "Too soon" : "Escaped") }
            let error = abs(meter(ms - first.ms,phase:1) - tension)
            guard error <= 145 else { return DayShot(0,"Escaped") }
            let points = Float(reflex(first.ms).points / 3 + 134) - error * 0.8
            return DayShot(max(1,Int(points.rounded())),"Catch landed")
        case .darts:
            guard let first else { return DayShot(0,"Miss") }
            let stop = DayPoint(meter(first.ms),360 + (meter(ms,phase:1) - 500) * 0.73)
            let ring = Int((stop - .centre).length / 57)
            return DayShot(200 - ring * 40,ring == 0 ? "Bullseye" : ring < 5 ? "Ring \(ring)" : "Miss",[stop])
        case .bowl:
            guard let first else { return DayShot(0,"Miss") }
            return bowl(first.point.x,ms)
        case .pool: return pool(point)
        case .golf:
            let landing = point + wind
            let distance = (landing - green).length
            let points = Int((200 - max(0,distance - 24) * 0.74).rounded())
            return DayShot(points,distance <= 24 ? "On the pin" : "\(Int((distance/10).rounded())) m away",[tee,landing])
        case .putt: return putt(point)
        default: return DayShot(0,"No shot")
        }
    }

    func bowlingTarget(_ x: Float,_ ms: Int) -> Float { min(780,max(220,x)) + (meter(ms) - 500) * 0.64 }
    private func bowl(_ x: Float,_ ms: Int) -> DayShot {
        let start: Float = min(780,max(220,x))
        let target = bowlingTarget(x,ms)
        var down = Set<Int>()
        if (196...804).contains(target) {
            for (i,pin) in pins.enumerated() {
                let end = target + (target - start) * (292 - pin.y) / 680
                let deflected = down.contains { index in
                    let other = pins[index]
                    let direction: Float = other.x > end ? 1 : other.x < end ? -1 : 0
                    return abs(other.y - pin.y - 71) < 1 && abs(other.x + direction * 51 - pin.x) <= 54
                }
                if abs(pin.x - end) <= 76 || deflected { down.insert(i) }
            }
        }
        let note = down.count == 10 ? "Strike" : down.isEmpty ? "Gutter" : "\(down.count) pins"
        var result = DayShot(down.count * 20,note,[DayPoint(start,635),DayPoint(target,292)])
        result.pins = down
        return result
    }

    private func pool(_ aim: DayPoint) -> DayShot {
        let travel = (aim - white).unit
        let ahead = ball - white
        let along = ahead.dot(travel)
        let offset = (ahead - travel * along).length
        guard along > 0, offset < 56 else { return DayShot(0,"Miss",[white,white + travel * 620]) }
        let contact = white + travel * (along - sqrt(3136 - offset * offset))
        let normal = (ball - contact).unit
        let distance = max(0,(pocket - ball).dot(normal))
        let stop = ball + normal * distance
        let miss = (pocket - stop).length
        let points = Int((200 - max(0,miss - 48) * 0.56).rounded())
        return DayShot(points,miss <= 48 ? "Pocketed" : "Near the rail",[white,contact,ball,miss <= 48 ? pocket : stop])
    }

    private func putt(_ point: DayPoint) -> DayShot {
        let wall: Float = point.x < 500 ? 60 : 940
        let y = min(tee.y - 5,max(cup.y + 3,point.y))
        let bank = DayPoint(wall,y)
        let slope = (wall - tee.x) / (tee.y - y)
        let last = wall - slope * (y - cup.y)
        let sand = y < 360 ? tee.x + slope * (tee.y - 360) : wall - slope * (y - 360)
        if (286...714).contains(sand) {
            let stop = DayPoint(sand,360)
            return DayShot(0,"In the sand",y < 360 ? [tee,stop] : [tee,bank,stop])
        }
        let miss = abs(last - cup.x)
        let points = Int((200 - max(0,miss - 31) * 0.49).rounded())
        return DayShot(points,miss <= 31 ? "In the cup" : "Rolled wide",
                       [tee,bank,miss <= 31 ? cup : DayPoint(min(940,max(60,last)),cup.y)])
    }
}

struct DayHockey {
    var puck = DayPoint.centre
    var velocity: DayPoint
    var player = DayPoint(500,581)
    var keeper = DayPoint(500,127)
    var elapsed = 0
    var result: DayShot?
    let index: Int

    init(_ key: String,_ index: Int) {
        self.index = index
        var rng = DayGameSequence(key,"air\(index)")
        velocity = DayPoint(rng.unit() * 730 - 365,468 + 35 * Float(index))
    }
    mutating func step(_ goal: DayPoint, ms: Int) {
        guard goal.valid else { return }
        var left = min(ms,200)
        while left > 0 && result == nil {
            let tick = min(left,8)
            let dt = Float(tick) / 1000
            left -= tick
            func move(_ a: DayPoint,_ b: DayPoint,_ speed: Float) -> DayPoint {
                let delta = b - a
                return delta.length <= speed * dt ? b : a + delta.unit * (speed * dt)
            }
            let own = move(player,DayPoint(min(908,max(92,goal.x)),min(612,max(436,goal.y))),2160)
            let other = move(keeper,DayPoint(min(860,max(140,puck.x)),puck.y < 300 ? 172 : 110),340 + Float(index) * 54)
            var v = velocity
            var p = puck + v * dt
            func bounce(_ pad: DayPoint,_ previous: DayPoint) {
                guard (p - pad).length < 98 else { return }
                let normal = (p - pad).unit
                let towards = v.dot(normal)
                let hit = min(640,max(0,((pad - previous) * (1 / dt)).dot(normal)))
                p = pad + normal * 98
                if towards < 0 || hit > 0 {
                    let outgoing = v + normal * (hit - 2 * min(0,towards))
                    v = outgoing.unit * min(1230,max(420,outgoing.length))
                }
            }
            bounce(own,player)
            bounce(other,keeper)
            if p.x < 49 || p.x > 951 {
                v.x = p.x < 49 ? abs(v.x) : -abs(v.x)
                p.x = min(951,max(49,p.x))
            }
            if p.y < 46 || p.y > 674 {
                if (322...678).contains(p.x) {
                    result = p.y < 46 ? DayShot(200,"Goal") : DayShot(0,"They scored")
                } else {
                    v.y = p.y < 46 ? abs(v.y) : -abs(v.y)
                    p.y = min(674,max(46,p.y))
                }
            }
            elapsed += tick
            if result == nil && elapsed >= 12_000 { result = DayShot(80,"Held out") }
            player = own
            keeper = other
            puck = p
            velocity = v
        }
    }
}
