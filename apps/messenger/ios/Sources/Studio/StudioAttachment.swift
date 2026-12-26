// SPDX-License-Identifier: AGPL-3.0-only
import CommonCrypto
import CoreFoundation
import CryptoKit
import Foundation
import Security

typealias StudioTransport = (_ method: String, _ path: String, _ body: Data?, _ contentType: String) async throws -> Data

/// The Matrix v2 attachment envelope is carried *inside* the authenticated ratchet
/// message. Only the encrypted octets are handed to the homeserver upload API.
enum StudioAttachment {
    static let maximumBytes = 12 * 1024 * 1024
    private static let voice = "org.matrix.msc3245.voice"
    private static let audio = "org.matrix.msc1767.audio"
    private static let binary = "application/octet-stream"

    enum Kind {
        case photo, note, video, document
        var filename: String {
            switch self {
            case .photo: return "photo.jpg"
            case .video: return "video.mp4"
            case .note: return "voice.m4a"
            case .document: return "document"
            }
        }
    }

    struct Descriptor: CustomStringConvertible, CustomDebugStringConvertible {
        let kind: Kind
        let mime: String
        let byteCount: Int
        let caption: String
        fileprivate let path: String
        fileprivate let key: Data
        fileprivate let nonce: Data
        fileprivate let digest: Data
        var description: String { "Protected attachment" }
        var debugDescription: String { description }
    }

    static func recognizes(_ content: Data) -> Bool {
        guard let data = try? vxObject(content) else { return false }
        let fields = ["file", "url", "filename", "info", "thumbnail_file", "thumbnail_url",
                      voice, audio, "com.vellivex.view_once", "com.vellivex.profile.v1"]
        if ["m.image", "m.audio", "m.video", "m.file"].contains(data["msgtype"] as? String ?? "") ||
            fields.contains(where: { data[$0] != nil }) { return true }
        guard let expiry = data["com.vellivex.timed_text"] as? VXJSON else { return false }
        return expiry["media"] != nil || [2,3,4].contains(expiry["version"] as? Int ?? 0)
    }

    static func validate(_ content: Data, server: String) throws {
        _ = try descriptor(content, server: server)
    }

    private static func match(_ value: String, _ expression: String) -> Bool {
        value.range(of: "\\A" + expression + "\\z", options: .regularExpression) != nil
    }

    private static func encodedServer(_ server: String) throws -> String {
        guard server.utf8.count <= 255,
              match(server, "[A-Za-z0-9][A-Za-z0-9.-]*(?::[0-9]{1,5})?"),
              !server.contains(".."),
              let host = server.addingPercentEncoding(withAllowedCharacters:
                  CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._~")))
        else { throw VxFailure.invalid }
        return host
    }

    private static func encode(_ bytes: Data, url: Bool = false) -> String {
        let standard = bytes.base64EncodedString().replacingOccurrences(of: "=", with: "")
        return url ? standard.replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_") : standard
    }

    private static func decode(_ raw: Any?, count: Int, url: Bool = false) throws -> Data {
        guard let value = raw as? String, value.utf8.count == (count * 8 + 5) / 6 else { throw VxFailure.invalid }
        let base = url ? value.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/") : value
        let padding = String(repeating: "=", count: (4 - base.utf8.count % 4) % 4)
        guard let bytes = Data(base64Encoded: base + padding), bytes.count == count, encode(bytes, url: url) == value
        else { throw VxFailure.invalid }
        return bytes
    }

    static func descriptor(_ content: Data, server: String) throws -> Descriptor {
        let host = try encodedServer(server)
        let body = try vxObject(content, limit: 24_576)
        let isVoice = body[voice] != nil
        let expected = ["msgtype", "body", "filename", "info", "file"] + (isVoice ? [voice, audio] : [])
        guard Set(body.keys) == Set(expected),
              let type = body["msgtype"] as? String, let text = body["body"] as? String,
              !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, text.utf8.count <= 1024,
              let name = body["filename"] as? String, (1...120).contains(name.utf16.count),
              ![".", ".."].contains(name), name.trimmingCharacters(in: .whitespacesAndNewlines) == name,
              !name.contains("/"), !name.contains("\\"),
              name.rangeOfCharacter(from: .controlCharacters.union(.newlines)) == nil,
              let info = body["info"] as? VXJSON,
              Set(info.keys).isSubset(of: ["size", "mimetype", "duration"]),
              let mime = info["mimetype"] as? String
        else { throw VxFailure.unsupported }
        let size = try vxInt(info["size"])
        guard (1...Int64(maximumBytes)).contains(size) else { throw VxFailure.size }
        if info["duration"] != nil {
            let time = try vxInt(info["duration"])
            guard (1...86_400_000).contains(time) else { throw VxFailure.invalid }
        }
        if isVoice {
            guard type == "m.audio", (body[voice] as? VXJSON)?.isEmpty == true,
                  let sound = body[audio] as? VXJSON, sound.count == 2,
                  (sound["waveform"] as? [Any])?.isEmpty == true,
                  try vxInt(sound["duration"]) == vxInt(info["duration"]) else { throw VxFailure.invalid }
        }
        let kind: Kind
        switch (type, mime) {
        case ("m.file", _) where info["duration"] == nil && StudioDocument.accepts(mime,Int(size)):
            kind = .document
        case ("m.image", "image/jpeg"), ("m.image", "image/png"), ("m.image", "image/heif"),
             ("m.image", "image/heic"), ("m.image", "image/webp"), ("m.image", "image/avif"),
             ("m.image", "image/gif"): kind = .photo
        case ("m.video", "video/mp4"), ("m.video", "video/quicktime"), ("m.video", "video/3gpp"): kind = .video
        case ("m.audio", "audio/mp4"), ("m.audio", "audio/mpeg"), ("m.audio", "audio/aac"): kind = .note
        default: throw VxFailure.unsupported
        }
        let prefix = "mxc://\(server)/"
        guard let file = body["file"] as? VXJSON, file.count == 5, file["v"] as? String == "v2",
              let address = file["url"] as? String, address.hasPrefix(prefix),
              let jwk = file["key"] as? VXJSON, jwk.count == 5,
              jwk["alg"] as? String == "A256CTR", jwk["kty"] as? String == "oct",
              let flag = jwk["ext"] as? NSNumber, CFGetTypeID(flag) == CFBooleanGetTypeID(), flag.boolValue,
              let operations = jwk["key_ops"] as? [String], operations.sorted() == ["decrypt", "encrypt"],
              let hashes = file["hashes"] as? VXJSON, hashes.count == 1 else { throw VxFailure.invalid }
        let id = String(address.dropFirst(prefix.count))
        guard match(id, "[A-Za-z0-9_-][A-Za-z0-9._~-]{0,254}") else { throw VxFailure.invalid }
        let path = "/_matrix/client/v1/media/download/\(host)/\(id)?allow_redirect=false"
        return Descriptor(kind: kind, mime: mime, byteCount: Int(size), caption: text == name ? "" : text,
                          path: path, key: try decode(jwk["k"], count: 32, url: true),
                          nonce: try decode(file["iv"], count: 16), digest: try decode(hashes["sha256"], count: 32))
    }

    static func upload(_ output: StudioOutput, server: String, transport: StudioTransport) async throws -> Data {
        _ = try encodedServer(server)
        let type: String
        switch output.mimeType {
        case "application/pdf", "text/plain":
            guard !output.isCourier, output.durationMillis == nil else { throw VxFailure.unsupported }
            type = "m.file"
        case "image/jpeg", "image/png", "image/gif": type = "m.image"
        case "video/mp4": type = "m.video"
        case "audio/mp4": type = "m.audio"
        default: throw VxFailure.unsupported
        }
        guard (1...maximumBytes).contains(output.data.count) else { throw VxFailure.size }
        var info: VXJSON = ["size": output.data.count, "mimetype": output.mimeType]
        var message: VXJSON = ["msgtype": type, "body": output.filename, "filename": output.filename]
        if type == "m.audio" {
            guard let ms = output.durationMillis, (1...86_400_000).contains(ms) else { throw VxFailure.invalid }
            info["duration"] = ms
            message[voice] = VXJSON()
            message[audio] = ["duration": ms, "waveform": [Int]()] as VXJSON
        }
        message["info"] = info
        var key = try random(32)
        defer { key.resetBytes(in: 0..<32) }
        let nonce = try random(8) + Data(repeating: 0, count: 8)
        let encrypted = try crypt(output.data, key: key, nonce: nonce)
        try Task.checkCancellation()
        let response = try await transport("POST", "/_matrix/media/v3/upload", encrypted, binary)
        try Task.checkCancellation()
        guard let address = try vxObject(response, limit: 16_384)["content_uri"] as? String else { throw VxFailure.invalid }
        let jwk: VXJSON = ["kty": "oct", "alg": "A256CTR", "ext": true,
                            "key_ops": ["encrypt", "decrypt"], "k": encode(key, url: true)]
        message["file"] = ["v": "v2", "url": address, "key": jwk, "iv": encode(nonce),
                           "hashes": ["sha256": encode(Data(SHA256.hash(data: encrypted)))]] as VXJSON
        let inner = try vxData(message)
        try validate(inner, server: server)
        return inner
    }

    static func download(_ content: Data, server: String, transport: StudioTransport) async throws -> Data {
        let (file,encrypted) = try await verifiedCiphertext(content, server:server, transport:transport)
        return try crypt(encrypted, key:file.key, nonce:file.nonce)
    }

    /// Validate the entire ciphertext before spending a single-use grant.
    /// A failed check cannot release plaintext or trigger a normal download.
    @MainActor static func downloadChecked(_ content: Data, server: String, transport: StudioTransport,
                                           authorize: () async throws -> Void) async throws -> Data {
        let (file,encrypted) = try await verifiedCiphertext(content, server:server, transport:transport)
        try await authorize()
        try Task.checkCancellation()
        return try crypt(encrypted, key:file.key, nonce:file.nonce)
    }

    private static func verifiedCiphertext(_ content: Data, server: String, transport: StudioTransport) async throws -> (Descriptor,Data) {
        let file = try descriptor(content, server: server)
        try Task.checkCancellation()
        let encrypted = try await transport("GET", file.path, nil, binary)
        try Task.checkCancellation()
        guard encrypted.count == file.byteCount, Data(SHA256.hash(data: encrypted)) == file.digest else {
            throw VxFailure.invalid
        }
        return (file, encrypted)
    }

    private static func random(_ count: Int) throws -> Data {
        var bytes = Data(count: count)
        let result = bytes.withUnsafeMutableBytes { buffer in
            SecRandomCopyBytes(kSecRandomDefault, count, buffer.baseAddress!)
        }
        guard result == errSecSuccess else { throw VxFailure.invalid }
        return bytes
    }

    private static func crypt(_ data: Data, key: Data, nonce: Data) throws -> Data {
        guard key.count == 32, nonce.count == 16, (1...maximumBytes).contains(data.count) else { throw VxFailure.invalid }
        var cipher: CCCryptorRef?
        let status = nonce.withUnsafeBytes { iv in
            key.withUnsafeBytes { bytes in
                CCCryptorCreateWithMode(CCOperation(kCCEncrypt), CCMode(kCCModeCTR),
                                        CCAlgorithm(kCCAlgorithmAES), CCPadding(ccNoPadding),
                                        iv.baseAddress, bytes.baseAddress, key.count, nil, 0, 0,
                                        CCModeOptions(kCCModeOptionCTR_BE), &cipher)
            }
        }
        guard status == kCCSuccess, let cipher else { throw VxFailure.invalid }
        defer { CCCryptorRelease(cipher) }
        var result = Data(count: data.count)
        var moved = 0
        let update = result.withUnsafeMutableBytes { output in
            data.withUnsafeBytes { input in
                CCCryptorUpdate(cipher, input.baseAddress, input.count, output.baseAddress, output.count, &moved)
            }
        }
        guard update == kCCSuccess, moved == data.count else { throw VxFailure.invalid }
        return result
    }
}
