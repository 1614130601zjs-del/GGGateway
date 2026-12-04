import XCTest
@testable import GGGateway

final class ResponseCaptureBufferTests: XCTestCase {
    func testLongStreamsStopRetainingAndFormattingChunksAtTheBudget() {
        let budget = 2_048
        let fieldLimit = budget / 4
        let part = GeminiPartDecoded(text: String(repeating: "中🙂", count: 35))
        let chunk = GeminiDecodedChunk(parts: [part], hasCandidate: true, wireByteCount: 280)
        var capture = ResponseCaptureBuffer(maxBytes: budget)
        var formattedClientChunks = 0

        for _ in 0..<1_000 {
            capture.appendUpstreamChunk(chunk, forMerge: true)
            capture.appendClientFrame("data: \(part.text ?? "")\n\n") {
                formattedClientChunks += 1
                return part.text ?? ""
            }
        }

        let client = capture.clientRawResponse
        XCTAssertLessThanOrEqual(client.utf8.count, fieldLimit)
        XCTAssertTrue(client.contains("已截断"))
        XCTAssertFalse(client.contains("\u{FFFD}"))
        XCTAssertLessThan(formattedClientChunks, 10)
        for chunks in [capture.upstreamChunks, capture.clientChunks] {
            XCTAssertLessThanOrEqual(chunks.reduce(0) { $0 + $1.utf8.count }, fieldLimit)
            XCTAssertTrue(chunks.contains { $0.contains("已截断") })
        }
        XCTAssertTrue(capture.mergeWasTruncated)
        XCTAssertNotNil(capture.mergedUpstream())
        let description = capture.describe(capture.mergedUpstream(), truncated: capture.mergeWasTruncated)
        XCTAssertTrue(description.contains("已截断"))
        XCTAssertLessThanOrEqual(description.utf8.count, fieldLimit)
    }
}
