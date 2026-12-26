// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Check the complete GIF record stream before invoking ImageIO. Every frame
/// can cost a full canvas, even when it only changes a small rectangle.
struct ReactionGIF {
    let width, height: Int
    let delays: [Int]
    var animates: Bool {
        delays.count > 1 && width <= 1280 && height <= 1280 && width * height * delays.count <= 48_000_000
    }

    init?(_ data: Data) {
        guard (14...12_582_912).contains(data.count),
              data.starts(with:"GIF89a".utf8) || data.starts(with:"GIF87a".utf8) else { return nil }
        let bytes = [UInt8](data)
        func word(_ i: Int) -> Int { Int(bytes[i]) | Int(bytes[i+1]) << 8 }
        func palette(_ i: Int) -> Int { bytes[i] & 128 == 0 ? 0 : 6 << (bytes[i] & 7) }
        width = word(6)
        height = word(8)
        guard (1...4096).contains(width), (1...4096).contains(height) else { return nil }
        var pos = 13 + palette(10), delay = 100
        var frames = [Int]()
        while pos < bytes.count {
            let marker = bytes[pos]
            pos += 1
            switch marker {
            case 0x3b:
                guard pos == bytes.count, !frames.isEmpty else { return nil }
                delays = frames
                return
            case 0x21:
                guard pos < bytes.count else { return nil }
                if bytes[pos] == 0xf9 {
                    guard pos + 6 < bytes.count, bytes[pos+1] == 4, bytes[pos+6] == 0 else { return nil }
                    let ms = word(pos+3) * 10
                    delay = ms < 20 ? 100 : max(50,min(3000,ms))
                }
                pos += 1
            case 0x2c:
                guard pos+9 < bytes.count, frames.count < 180,
                      word(pos+4) > 0, word(pos+6) > 0,
                      word(pos) + word(pos+4) <= width,
                      word(pos+2) + word(pos+6) <= height else { return nil }
                pos += 9 + palette(pos+8)
                guard pos+1 < bytes.count, (2...8).contains(bytes[pos]), bytes[pos+1] > 0 else { return nil }
                pos += 1
                frames.append(delay)
                delay = 100
            default: return nil
            }
            while true {
                guard pos < bytes.count else { return nil }
                let length = Int(bytes[pos])
                pos += 1 + length
                if length == 0 { break }
            }
        }
        return nil
    }
}
