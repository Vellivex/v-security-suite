// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// A single point. The card never carries a map-provider URL, address,
/// tracking subscription, device identifier or location history.
struct VxLocationPoint: Equatable, CustomStringConvertible {
    let latitude: String
    let longitude: String
    let uncertainty: Int?
    var description: String { "Shared location" }
    var coordinates: String { latitude + ", " + longitude }
    var uri: String { "geo:" + latitude + "," + longitude + (uncertainty.map { ";u=" + String($0) } ?? "") }
    var label: String { coordinates + (uncertainty.map { "\nAccuracy about " + String($0) + " m" } ?? "") }

    init?(uri: String) {
        guard uri.utf8.count <= 96, uri.utf8.allSatisfy({ $0 < 128 }),
              uri.range(of:#"\Ageo:-?[0-9]{1,3}(?:\.[0-9]{1,12})?,-?[0-9]{1,3}(?:\.[0-9]{1,12})?(?:;u=[0-9]{1,8}(?:\.[0-9]{1,6})?)?\z"#,
                        options:[.regularExpression,.caseInsensitive]) != nil else { return nil }
        let fields = uri.dropFirst(4).split(separator:";")
        let components = fields[0].split(separator:",")
        guard let lat = Double(components[0]), let lon = Double(components[1]),
              (-90.0...90.0).contains(lat), (-180.0...180.0).contains(lon) else { return nil }
        if fields.count == 2 {
            guard let metres = Double(fields[1].dropFirst(2)), (0.0...20_100_000.0).contains(metres)
            else { return nil }
            uncertainty = Int(ceil(metres))
        } else { uncertainty = nil }
        latitude = Self.decimal(lat,places:12)
        longitude = Self.decimal(lon,places:12)
    }
    private static func decimal(_ value: Double, places: Int) -> String {
        var input = Decimal(string:String(value),locale:Locale(identifier:"en_US_POSIX")) ?? Decimal(value)
        var result = Decimal()
        NSDecimalRound(&result,&input,places,.plain)
        return NSDecimalNumber(decimal:result).stringValue
    }
    static func fix(latitude: Double, longitude: Double, accuracy: Double, precise: Bool) -> Self? {
        guard (-90.0...90.0).contains(latitude), (-180.0...180.0).contains(longitude),
              (0.0...20_100_000.0).contains(accuracy) else { return nil }
        let places = precise ? 5 : 2
        let lat = decimal(latitude,places:places), lon = decimal(longitude,places:places)
        let metres = max(Int(ceil(accuracy)),precise ? 0 : 1500)
        return Self(uri:"geo:\(lat),\(lon);u=\(metres)")
    }
    func packet(timer: Int64) throws -> Data {
        let point: VXJSON = ["msgtype":"m.location","body":"Shared location","geo_uri":uri]
        guard timer != 0 else { return try vxData(point) }
        guard VxSealedRoute.validTimer(timer) else { throw VxFailure.invalid }
        let timed: VXJSON = ["version":5,"duration_ms":timer,"card":point]
        return try vxData(["msgtype":"m.text","body":VxConversation.timerFallback,VxSealedRoute.timed:timed] as VXJSON)
    }
    static func decode(_ wire: VXJSON, at: Int64) throws -> (point: Self, expires: Int64)? {
        let payload: VXJSON
        let expires: Int64
        if let timer = wire[VxSealedRoute.timed] as? VXJSON, timer["card"] != nil {
            guard wire["msgtype"] as? String == "m.text", wire["body"] as? String == VxConversation.timerFallback,
                  Set(wire.keys).isSubset(of:["msgtype","body",VxSealedRoute.timed,"m.mentions"]),
                  timer.count == 3, try vxInt(timer["version"]) == 5,
                  let card = timer["card"] as? VXJSON else { throw VxFailure.invalid }
            let duration = try vxInt(timer["duration_ms"])
            guard VxSealedRoute.validTimer(duration), at > 0, at < Int64.max-duration else { throw VxFailure.invalid }
            expires = at + duration
            payload = card
        } else if wire["msgtype"] as? String == "m.location" || wire["geo_uri"] != nil {
            payload = wire
            expires = .max
        } else { return nil }
        guard payload.count == 3, payload["msgtype"] as? String == "m.location",
              payload["body"] as? String == "Shared location", let uri = payload["geo_uri"] as? String,
              let value = Self(uri:uri) else { throw VxFailure.invalid }
        return (value,expires)
    }
}

extension VxLine {
    var location: VxLocationPoint? {
        guard let card = try? VxLocationPoint.decode(vxObject(body),at:at), card.expires == expires else { return nil }
        return card.point
    }
}

/// Both clocks must still agree that this is a recent, non-future fix.
struct VxLocationFix: Equatable, CustomStringConvertible {
    let point: VxLocationPoint
    let precise: Bool
    let timestamp: TimeInterval
    let uptime: TimeInterval
    var description: String { "Location fix" }
    func usable(time: TimeInterval, elapsed: TimeInterval, permitted: Bool, preciseGrant: Bool) -> Bool {
        permitted && (!precise || preciseGrant) && timestamp > 0 && uptime > 0 &&
            (0...120).contains(time-timestamp) && (0...120).contains(elapsed-uptime)
    }
}

struct VxOutgoingPoint {
    let point: VxLocationPoint
    let recipient: VxPair
    let current: @MainActor () -> Bool
}
