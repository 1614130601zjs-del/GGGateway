import Foundation

enum LocalAPIKey {
    static func normalized(_ key: String) -> String {
        key.components(separatedBy: .controlCharacters).joined()
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func isValid(_ key: String) -> Bool {
        key.utf8.allSatisfy { (0x21...0x7E).contains($0) }
    }

    static func generate() -> String {
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".utf8)
        var random = SystemRandomNumberGenerator()
        var suffix: [UInt8]
        repeat {
            suffix = (0..<32).map { _ in alphabet[Int.random(in: alphabet.indices, using: &random)] }
        } while !suffix.contains(where: { (65...90).contains($0) })
            || !suffix.contains(where: { (97...122).contains($0) })
            || !suffix.contains(where: { (48...57).contains($0) })
        return "gemini-" + String(decoding: suffix, as: UTF8.self)
    }
}
