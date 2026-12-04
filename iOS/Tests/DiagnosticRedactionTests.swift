import XCTest
@testable import GGGateway

final class DiagnosticRedactionTests: XCTestCase {
    func testRedactsEveryCredentialWithoutMatchingCookieNameSuffixes() {
        let input = #"SAPISID=first; SID=second; sid=3; __Secure-1PSID="quoted value"; CUSTOM-SID=visible"#
        XCTAssertEqual(
            DiagnosticRedaction.sanitize(input),
            "SAPISID=<redacted>; SID=<redacted>; sid=<redacted>; __Secure-1PSID=<redacted>; CUSTOM-SID=visible"
        )
    }

    func testRedactsEntireSensitiveHeaderValues() {
        let input = "Cookie: unknown-name=sample\r\nAuthorization: Bearer sample\r\nSet-Cookie: SID=sample\r\nAccept: */*"
        XCTAssertEqual(
            DiagnosticRedaction.sanitize(input),
            "Cookie: <redacted>\r\nAuthorization: <redacted>\r\nSet-Cookie: <redacted>\r\nAccept: */*"
        )
    }

    func testRedactsBareAuthCredentialsAndQueryKeys() {
        let input = "Bearer aA9._~-+/= SAPISIDHASH 123_hash SAPISID1PHASH 124_hash SAPISID3PHASH 125_hash https://example.test/?foo=1&KEY=percent%2Fencoded#anchor"
        XCTAssertEqual(
            DiagnosticRedaction.sanitize(input),
            "Bearer <redacted> SAPISIDHASH <redacted> SAPISID1PHASH <redacted> SAPISID3PHASH <redacted> https://example.test/?foo=1&KEY=<redacted>#anchor"
        )
    }

    func testRedactsQuotedJSONAuthAndKeepsOtherFields() {
        let input = #"{"authorization":"Bearer x\"escaped","url":"https://example.test/?key=abcdef&p=2","message":"visible"}"#
        let expected = #"{"authorization":"<redacted>","url":"https://example.test/?key=<redacted>&p=2","message":"visible"}"#
        XCTAssertEqual(DiagnosticRedaction.sanitize(input), expected)
        XCTAssertEqual(DiagnosticRedaction.sanitize(expected), expected)
    }
}
