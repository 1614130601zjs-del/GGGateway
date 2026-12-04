import Foundation

enum DiagnosticRedaction {
    private static let sensitiveHeaders = "authorization|proxy-authorization|cookie|set-cookie|x-api-key|x-goog-api-key"
    private static let patterns = [
        #"(?i)("(?:\#(sensitiveHeaders))"[ \t]*:[ \t]*")(?:[^"\\\r\n]|\\[^\r\n])*(?=")"#,
        #"(?im)(?<![\w-])((?:\#(sensitiveHeaders))[ \t]*:[ \t]*)[^\r\n]+"#,
        #"(?i)(?<![\w-])((?:SID(?:CC|TS)?|HSID|SSID|LSID|APISID|SAPISID|__Secure-(?:[13]P)?(?:APISID|SID(?:CC|TS)?))[ \t]*=[ \t]*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^;\s"',\]\}]+)"#,
        #"(?i)(?<![\w-])((?:Bearer|SAPISID(?:[13]P)?HASH)[ \t]+)(?:<[^<>\s]+>|[A-Za-z0-9._~+/=-]+)"#,
        #"(?i)([?&](?:amp;)?key=)[^&#\s"'<>\\\]\}]+"#
    ].map { try! NSRegularExpression(pattern: $0) }

    static func sanitize(_ input: String) -> String {
        patterns.reduce(input) { text, pattern in
            pattern.stringByReplacingMatches(in: text, range: NSRange(text.startIndex..., in: text), withTemplate: "$1<redacted>")
        }
    }
}
