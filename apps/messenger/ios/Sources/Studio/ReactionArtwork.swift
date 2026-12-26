// SPDX-License-Identifier: AGPL-3.0-only
import UIKit
import ImageIO
import UniformTypeIdentifiers

extension StudioReaction {
    func shippedGIF() throws -> Data {
        guard let clip, Self.gifs.contains(self),
              let url = Bundle.main.url(forResource:clip,withExtension:"gif",subdirectory:"reaction-gifs"),
              let data = try? Data(contentsOf:url), let gif = ReactionGIF(data),
              gif.width == 160, gif.height == 112, gif.animates else { throw StudioError.input }
        return data
    }

    @MainActor func sticker(edge: Int, step: Int = 0) throws -> UIImage {
        guard (custom || Self.stickers.contains(self)), [128,192,512].contains(edge), (0..<10).contains(step)
        else { throw StudioError.input }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = false
        let side = CGFloat(edge)
        return UIGraphicsImageRenderer(size:CGSize(width:side,height:side),format:format).image { renderer in
            let c = renderer.cgContext
            let turn = CGFloat(step) * .pi / 5
            c.scaleBy(x:side/256,y:side/256)
            c.translateBy(x:128,y:128 + sin(turn)*7)
            c.rotate(by:cos(turn) * .pi / 45 * (design.isMultiple(of:2) ? 1 : -1))
            c.translateBy(x:-128,y:-128)
            let path = UIBezierPath()
            for i in 0...180 {
                let a = CGFloat(i) * .pi / 90
                let r = 100 + 8*cos(CGFloat(8+design%6)*a + turn)
                let p = CGPoint(x:128+r*cos(a),y:128+r*sin(a))
                if i == 0 { path.move(to:p) } else { path.addLine(to:p) }
            }
            path.close()
            path.lineWidth = 14
            UIColor.white.setStroke()
            path.stroke()
            func color(_ value: Int) -> UIColor {
                UIColor(red:CGFloat(value >> 16)/255,green:CGFloat((value>>8)&255)/255,
                        blue:CGFloat(value&255)/255,alpha:1)
            }
            color([0xa5e5ed,0xffb358,0x99c6ff,0xff95b5,0xc7affe,0xffdf61][design%6]).setFill()
            path.fill()
            color(0x142440).set()
            c.setLineCap(.round)
            c.setLineWidth(7)
            for x: CGFloat in [94,162] {
                if step == 4 || (design%3 == 0 && x > 100) {
                    c.move(to:CGPoint(x:x-8,y:87))
                    c.addLine(to:CGPoint(x:x+8,y:87))
                    c.strokePath()
                } else { c.fillEllipse(in:CGRect(x:x-7,y:74,width:14,height:22)) }
            }
            c.setLineWidth(6)
            if design == 10 {
                c.strokeEllipse(in:CGRect(x:117,y:107,width:22,height:22))
            } else {
                let sad = [3,11,12,13].contains(design)
                c.saveGState()
                c.translateBy(x:128,y:sad ? 124.5 : 104.5)
                c.scaleBy(x:1,y:sad ? 11.5/19 : 23.5/29)
                c.addArc(center:.zero,radius:sad ? 19 : 29,startAngle:(sad ? 195 : 21) * .pi/180,
                         endAngle:(sad ? 345 : 159) * .pi/180,clockwise:false)
                c.restoreGState()
                c.strokePath()
            }
            UIBezierPath(roundedRect:CGRect(x:16,y:143,width:224,height:52),cornerRadius:22).fill()
            let text = label as NSString
            var style: [NSAttributedString.Key:Any] = [.font:UIFont.boldSystemFont(ofSize:29),
                                                      .foregroundColor:UIColor.white]
            let scale = 198/max(198,text.size(withAttributes:style).width)
            style[.font] = UIFont.boldSystemFont(ofSize:29*scale)
            let size = text.size(withAttributes:style)
            text.draw(at:CGPoint(x:128-size.width/2,y:169-size.height/2),withAttributes:style)
        }
    }

    @MainActor func stickerData(animated: Bool) throws -> Data {
        if !animated {
            guard let data = try sticker(edge:512).pngData() else { throw StudioError.output }
            return data
        }
        let buffer = NSMutableData()
        guard let writer = CGImageDestinationCreateWithData(buffer as CFMutableData,UTType.gif.identifier as CFString,10,nil)
        else { throw StudioError.output }
        CGImageDestinationSetProperties(writer,[kCGImagePropertyGIFDictionary:
            [kCGImagePropertyGIFLoopCount:0]] as CFDictionary)
        let options = [kCGImagePropertyGIFDictionary:[kCGImagePropertyGIFDelayTime:0.1]] as CFDictionary
        for frame in 0..<10 {
            guard let image = try sticker(edge:192,step:frame).cgImage else { throw StudioError.output }
            CGImageDestinationAddImage(writer,image,options)
        }
        guard CGImageDestinationFinalize(writer),
              let gif = ReactionGIF(buffer as Data), gif.animates, gif.delays.count == 10,
              gif.width == 192, gif.height == 192 else { throw StudioError.output }
        return buffer as Data
    }
}
