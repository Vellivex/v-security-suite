// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

/// Scale a single play surface rather than changing the physics by screen size.
struct DayPainter {
    let context: GraphicsContext
    private let blue = Color(red:0.05,green:0.16,blue:0.29)
    private let dark = Color(red:0.025,green:0.075,blue:0.13)
    private let red = Color(red:1,green:0.37,blue:0.38)
    private let mint = Color(red:0.3,green:0.94,blue:0.78)
    private let turf = Color(red:0.04,green:0.35,blue:0.26)

    private func point(_ p: DayPoint) -> CGPoint { CGPoint(x:CGFloat(p.x),y:CGFloat(p.y)) }
    private func rect(_ x: Float,_ y: Float,_ width: Float,_ height: Float,_ colour: Color) {
        let box = CGRect(x:CGFloat(x),y:CGFloat(y),width:CGFloat(width),height:CGFloat(height))
        context.fill(Path(box),with:.color(colour))
    }
    private func ball(_ p: DayPoint,_ radius: Float,_ colour: Color) {
        let box = CGRect(x:CGFloat(p.x-radius),y:CGFloat(p.y-radius),width:CGFloat(radius*2),height:CGFloat(radius*2))
        context.fill(Path(ellipseIn:box),with:.color(colour))
    }
    private func line(_ a: DayPoint,_ b: DayPoint,_ colour: Color,_ width: CGFloat = 8) {
        var segment = Path()
        segment.move(to:point(a))
        segment.addLine(to:point(b))
        context.stroke(segment,with:.color(colour),lineWidth:width)
    }
    private func label(_ value: String,_ position: DayPoint,_ size: CGFloat = 50) {
        context.draw(Text(verbatim:value).font(.system(size:size,weight:.bold)).foregroundColor(.white),at:point(position))
    }
    private func gauge(_ aim: Float,_ marker: Float) {
        rect(84,446,832,116,dark)
        rect(aim-37,446,74,116,.cyan)
        rect(marker-9,427,18,154,.white)
    }

    func paint(_ c: DaySport,ms: Int,first: DayTap?,shot: DayShot?,hockey: DayHockey?) {
        let field = [DayActivity.putt,.pool,.golf].contains(c.kind)
        rect(0,0,1000,720,field ? turf : blue)
        for i in stride(from:0,to:1000,by:100) { rect(Float(i),0,50,720,.white.opacity(0.025)) }
        switch c.kind {
        case .box:
            for y: Float in [471,507,543] { rect(0,y,1000,7,.white.opacity(0.55)) }
            ball(DayPoint(500,305),194,dark)
            ball(DayPoint(500,200),110,.orange)
            if ms >= c.cue && c.duck { rect(0,550,1000,170,mint.opacity(0.5)); label("DUCK",DayPoint(500,628)) }
            for x: Float in [355,645] {
                ball(DayPoint(x,270),103,ms >= c.cue && c.duck ? red : .gray)
            }
            if ms >= c.cue && !c.duck {
                ball(c.opening,115,.cyan)
                ball(c.opening,76,blue)
                ball(c.opening,40,.cyan)
            }
        case .pool:
            for x: Float in [28,958] { rect(x,18,14,686,.brown) }
            for y: Float in [18,690] { rect(28,y,944,14,.brown) }
            for x: Float in [69,500,931] {
                ball(DayPoint(x,64),46,dark)
                ball(DayPoint(x,656),46,dark)
            }
            ball(c.pocket,63,mint.opacity(0.5))
            ball(c.pocket,47,dark)
            ball(c.ball,28,.orange)
            ball(c.white,28,.white)
        case .bowl:
            rect(188,0,624,720,.brown)
            for i in 0...10 { rect(190 + 62 * Float(i),0,4,720,dark.opacity(0.2)) }
            for (i,pin) in c.pins.enumerated() {
                ball(pin,29,shot?.pins.contains(i) == true ? dark.opacity(0.5) : .white)
                ball(pin,13,red)
            }
            let start = min(780,max(220,first?.point.x ?? 500))
            if first != nil { line(DayPoint(start,635),DayPoint(c.bowlingTarget(start,ms),292),mint) }
            ball(DayPoint(start,635),66,dark)
            ball(DayPoint(start,635),50,.cyan)
        case .golf:
            ball(c.green,170,mint.opacity(0.24))
            ball(c.green,89,mint.opacity(0.48))
            ball(c.green,24,dark)
            line(c.green,c.green + DayPoint(0,-105),.white)
            rect(c.green.x,c.green.y-105,80,38,red)
            ball(c.tee,23,.white)
            let a = DayPoint(500,546), b = a + c.wind
            line(a,b,.white,10)
            let stem = b - c.wind.unit * 36
            let side = DayPoint(-c.wind.unit.y,c.wind.unit.x) * 20
            line(stem + side,b,.white)
            line(stem - side,b,.white)
            label("WIND",DayPoint(500,488),32)
        case .putt:
            rect(35,40,25,640,.white)
            rect(940,40,25,640,.white)
            rect(286,334,428,52,.yellow.opacity(0.84))
            ball(c.cup,33,dark)
            ball(c.tee,23,.white)
        case .hockey:
            let puck = hockey ?? DayHockey("",0)
            line(DayPoint(0,360),DayPoint(1000,360),.white.opacity(0.4))
            ball(.centre,150,.white.opacity(0.12))
            ball(.centre,141,blue)
            rect(322,0,356,26,red)
            rect(322,694,356,26,.cyan)
            ball(puck.player,64,.cyan)
            ball(puck.player,40,dark)
            ball(puck.keeper,64,red)
            ball(puck.keeper,40,dark)
            ball(puck.puck,34,.white)
        case .darts:
            for i in (1...5).reversed() { ball(.centre,Float(i*57),i == 1 ? red : i%2 == 0 ? blue : dark) }
            let x = c.meter(first?.ms ?? ms)
            line(DayPoint(x,25),DayPoint(x,695),.cyan)
            if first != nil {
                let y = 360 + (c.meter(ms,phase:1)-500) * 0.73
                line(DayPoint(55,y),DayPoint(945,y),.white)
            }
        case .reel:
            for i in 0...7 { rect(0,250+Float(i*58),1000,6,.cyan.opacity(0.15)) }
            let y: Float = ms >= c.cue ? 373 : 238 + 16 * sin(Float(ms) / 150)
            line(DayPoint(151,0),DayPoint(500,y),.white.opacity(0.8),4)
            ball(DayPoint(500,y),50,ms >= c.cue ? mint : red)
            if let first { gauge(c.tension,c.meter(ms-first.ms,phase:1)) }
            else if ms >= c.cue { label("BITE",DayPoint(500,128)) }
        case .shift where c.index > 0:
            label("GEAR \(c.index+1)",DayPoint(500,224),86)
            gauge(c.gear,c.rpm(ms))
        case .reaction,.shift:
            if ms >= c.cue { rect(0,0,1000,720,.green) }
            for x: Float in [268,500,732] { ball(DayPoint(x,262),76,ms >= c.cue ? mint : red) }
            label(ms >= c.cue ? "GO" : "WAIT",DayPoint(500,494),92)
        default: break
        }
        if let path = shot?.path, let stop = path.last {
            for (start,end) in zip(path,path.dropFirst()) { line(start,end,.yellow,6) }
            ball(stop,18,.yellow)
        }
    }
}
