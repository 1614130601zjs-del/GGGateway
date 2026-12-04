import Foundation
import XCTest
@testable import GGGateway

final class HTTPWireParserTests: XCTestCase {
    func testFragmentedBodyWithExtensionsAndTrailers() async throws {
        let headers = "POST /v1/chat/completions?key=sample HTTP/1.1\r\nHost: localhost:18080\r\n"
            + "Transfer-Encoding: chunked\r\nExpect: 100-continue\r\n\r\n"
        let firstPacket = String(decoding: headers.utf8.dropLast(), as: UTF8.self)
        var parser = reader([firstPacket, "\n3 ; example=1\r", "\nhel\r\n2\r\n",
                             "lo\r\n0\r\nExample: value\r\n", "\r\n"])
        let head = try await parser.readHead()
        let request = try XCTUnwrap(head)
        XCTAssertEqual(request.path, "/v1/chat/completions")
        XCTAssertEqual(request.query["key"], "sample")
        XCTAssertTrue(parser.needsContinue(request))
        let body = try await parser.readBody(request)
        XCTAssertEqual(body, Data("hello".utf8))
    }

    func testAlreadyBufferedContentLengthSkipsContinue() async throws {
        var parser = reader(["POST / HTTP/1.1\r\nHost: localhost:18080\r\nContent-Length: 04\r\n"
                             + "Expect: 100-continue\r\n\r\nbody"])
        let head = try await parser.readHead()
        let request = try XCTUnwrap(head)
        XCTAssertFalse(parser.needsContinue(request))
        let body = try await parser.readBody(request)
        XCTAssertEqual(body, Data("body".utf8))
    }

    func testIncompleteAndInvalidBodiesAreRejected() async throws {
        try await assertRejected("Content-Length: 5", body: "hi", status: 400)
        try await assertRejected("Transfer-Encoding: chunked", body: "3\r\nab", status: 400)
        try await assertRejected("Transfer-Encoding: chunked", body: "1\r\na!\n0\r\n\r\n", status: 400)
        try await assertRejected("Transfer-Encoding: chunked", body: "0\r\n", status: 400)
        try await assertRejected("Transfer-Encoding: chunked", body: "\r\n", status: 400)
        try await assertRejected("Transfer-Encoding: chunked", body: "-1\r\n", status: 400)
        try await assertRejected("Transfer-Encoding: chunked", body: "7fffffffffffffff\r\n", status: 413)
        try await assertRejected("Transfer-Encoding: chunked", body: "fffffffffffffffffffffff\r\n", status: 413)
        try await assertRejected("Transfer-Encoding: chunked\r\nContent-Length: 0", body: "", status: 400)
        try await assertRejected("Content-Length: 0\r\nContent-Length: 1", body: "", status: 400)
        try await assertRejected("Content-Length: 999999999999999999999999", body: "", status: 413)
        try await assertRejected("Expect: anything-else", body: "", status: 417)
    }

    func testBrowserAccessRulesProtectLocalAPIRequests() async throws {
        let foreign = "https://example.test"
        let api = try await head(path: "/v1/chat/completions", headers: "Origin: \(foreign)\r\nSec-Fetch-Site: cross-site\r\n")
        XCTAssertThrowsError(try LocalBrowserAccess.origin(for: api, port: 18080, hasAPIKey: false))
        XCTAssertEqual(try LocalBrowserAccess.origin(for: api, port: 18080, hasAPIKey: true), foreign)

        let same = try await head(path: "/v1/models", headers: "Origin: http://localhost:18080\r\n")
        XCTAssertNil(try LocalBrowserAccess.origin(for: same, port: 18080, hasAPIKey: false))

        let noOrigin = try await head(path: "/v1/models", headers: "Sec-Fetch-Site: cross-site\r\n")
        XCTAssertThrowsError(try LocalBrowserAccess.origin(for: noOrigin, port: 18080, hasAPIKey: false))
        let nonLocalHost = try await head(path: "/", host: "elsewhere.test:18080")
        XCTAssertThrowsError(try LocalBrowserAccess.origin(for: nonLocalHost, port: 18080, hasAPIKey: true))

        let lanHost = try await head(path: "/v1/models", host: "192.168.1.23:18080")
        XCTAssertThrowsError(try LocalBrowserAccess.origin(for: lanHost, port: 18080, hasAPIKey: true, allowLANAccess: false))
        XCTAssertNil(try LocalBrowserAccess.origin(for: lanHost, port: 18080, hasAPIKey: true, allowLANAccess: true))

        let lanCrossOrigin = try await head(
            path: "/v1/chat/completions",
            host: "172.20.10.1:18080",
            headers: "Origin: http://192.168.1.10:3000\r\n"
        )
        XCTAssertEqual(
            try LocalBrowserAccess.origin(for: lanCrossOrigin, port: 18080, hasAPIKey: true, allowLANAccess: true),
            "http://192.168.1.10:3000"
        )
        XCTAssertThrowsError(try LocalBrowserAccess.origin(for: nonLocalHost, port: 18080, hasAPIKey: true, allowLANAccess: true))
        let publicIPHost = try await head(path: "/v1/models", host: "8.8.8.8:18080")
        XCTAssertThrowsError(try LocalBrowserAccess.origin(for: publicIPHost, port: 18080, hasAPIKey: true, allowLANAccess: true))
        let octalHost = try await head(path: "/v1/models", host: "010.0.0.1:18080")
        XCTAssertThrowsError(try LocalBrowserAccess.origin(for: octalHost, port: 18080, hasAPIKey: true, allowLANAccess: true))
    }

    private func assertRejected(_ headers: String, body: String, status: Int) async throws {
        var parser = reader(["POST / HTTP/1.1\r\nHost: localhost:18080\r\n\(headers)\r\n\r\n", body])
        do {
            let head = try await parser.readHead()
            _ = try await parser.readBody(XCTUnwrap(head))
            XCTFail("Expected status \(status)")
        } catch let error as HTTPRequestError {
            XCTAssertEqual(error.status, status)
        }
    }

    private func head(path: String, host: String = "localhost:18080", headers: String = "") async throws -> HTTPRequestHead {
        var parser = reader(["POST \(path) HTTP/1.1\r\nHost: \(host)\r\n\(headers)\r\n"])
        let result = try await parser.readHead()
        return try XCTUnwrap(result)
    }

    private func reader(_ packets: [String]) -> HTTPWireParser {
        let source = PacketSource(packets)
        return HTTPWireParser { await source.nextPacket() }
    }
}

private actor PacketSource {
    private var remaining: ArraySlice<String>

    init(_ packets: [String]) {
        remaining = packets[...]
    }

    func nextPacket() -> Data? {
        remaining.popFirst().map { Data($0.utf8) }
    }
}
