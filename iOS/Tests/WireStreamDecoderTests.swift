import Foundation
import XCTest
@testable import GGGateway

final class WireStreamDecoderTests: XCTestCase {
    func testSelectsFirstValidCandidateByGenerationID() throws {
        let decoder = WireStreamDecoder()
        let otherGeneration: JSONValue = .array([.string("shared"), .string("1")])
        let selectedGeneration: JSONValue = .array([.string("updated"), .int(0)])
        let chunks = try feed([
            frame(candidates: .array([]), generation: otherGeneration),
            frame(candidates: textCandidate("A1"), generation: .array([.string("shared")])),
            frame(candidates: textCandidate("B1"), generation: otherGeneration),
            frame(
                generation: otherGeneration,
                feedback: .array([.int(1)]),
                usage: .array([.int(9), .int(99)]),
                responseID: "B"
            ),
            frame(candidates: textCandidate("A2"), generation: selectedGeneration),
            frame(candidates: finishCandidate, generation: otherGeneration),
            frame(candidates: finishCandidate, generation: selectedGeneration, usage: .array([.int(9), .int(2)]))
        ], into: decoder)

        try decoder.finish()
        XCTAssertEqual(chunks.flatMap(\.parts).compactMap(\.text), ["A1", "A2"])
        XCTAssertEqual(chunks.compactMap(\.finishReason), ["STOP"])
        XCTAssertEqual(chunks.compactMap(\.usageMetadata?.candidatesTokenCount), [2])
        XCTAssertTrue(chunks.compactMap(\.promptFeedback).isEmpty)
        XCTAssertTrue(chunks.compactMap(\.responseID).isEmpty)
    }

    func testRejectsWhenOnlyTheOtherGenerationFinishes() throws {
        let decoder = WireStreamDecoder()
        let chunks = try feed([
            frame(candidates: textCandidate("A"), generation: .array([.string("shared"), .int(1)])),
            frame(candidates: finishCandidate, generation: .array([.string("shared"), .int(2)]))
        ], into: decoder)

        XCTAssertEqual(chunks.flatMap(\.parts).compactMap(\.text), ["A"])
        XCTAssertThrowsError(try decoder.finish())
    }

    func testResponseMetadataAloneCannotCompleteStream() throws {
        let decoder = WireStreamDecoder()
        let chunks = try feed([frame(responseID: "turn")], into: decoder)

        XCTAssertEqual(chunks.compactMap(\.responseID), ["turn"])
        XCTAssertThrowsError(try decoder.finish())
    }

    func testAcceptsUntaggedStreamAndItsResponseMetadata() throws {
        let decoder = WireStreamDecoder()
        let chunks = try feed([
            frame(responseID: "turn"),
            frame(candidates: textCandidate("你好")),
            frame(candidates: finishCandidate)
        ], into: decoder)

        try decoder.finish()
        XCTAssertEqual(chunks.flatMap(\.parts).compactMap(\.text), ["你好"])
        XCTAssertEqual(chunks.compactMap(\.finishReason), ["STOP"])
        XCTAssertEqual(chunks.compactMap(\.responseID), ["turn"])
    }

    func testRequestLevelBlockCompletesWithoutCandidate() throws {
        let decoder = WireStreamDecoder()
        let chunks = try feed([frame(feedback: .array([.int(1)]))], into: decoder)

        try decoder.finish()
        XCTAssertEqual(chunks.first?.promptFeedback?.blockReason, "SAFETY")
        XCTAssertFalse(chunks.contains(where: \.hasCandidate))
    }

    func testTaggedRequestLevelBlockCompletesWithoutCandidate() throws {
        let decoder = WireStreamDecoder()
        let selected = JSONValue.array([.string("request"), .int(7)])
        let other = JSONValue.array([.string("request"), .int(8)])
        let chunks = try feed([
            frame(generation: selected, feedback: .array([.int(4)])),
            frame(candidates: textCandidate("unrelated"), generation: other, usage: .array([.int(99)]), responseID: "other"),
            frame(generation: selected, usage: .array([.int(8)]), responseID: "blocked")
        ], into: decoder)
        try decoder.finish()
        XCTAssertEqual(chunks.first?.promptFeedback?.blockReason, "PROHIBITED_CONTENT")
        XCTAssertFalse(chunks.contains(where: \.hasCandidate))
        XCTAssertEqual(chunks.compactMap(\.usageMetadata?.promptTokenCount), [8])
        XCTAssertEqual(chunks.compactMap(\.responseID), ["blocked"])
    }

    func testToolArgumentsKeepEmptyListAndNumericBoolean() throws {
        let args: JSONValue = .array([.array([
            .array([.string("list"), .array([.null, .null, .null, .null, .null, .array([])])]),
            .array([.string("yes"), .array([.null, .null, .null, .int(1)])]),
            .array([.string("no"), .array([.null, .null, .null, .int(0)])])
        ])])
        var part = Array(repeating: JSONValue.null, count: MakerSuiteWireEncoder.PartSlot.legacyFunctionCall + 1)
        part[MakerSuiteWireEncoder.PartSlot.legacyFunctionCall] = .array([.string("lookup"), args])
        let content: JSONValue = .array([.array([.array(part)]), .string("model")])
        let decoder = WireStreamDecoder()
        let chunks = try feed([frame(candidates: .array([.array([content, .int(1)])]))], into: decoder)
        try decoder.finish()
        XCTAssertEqual(chunks.first?.parts.first?.functionCall?.args,
                       .object(["list": .array([]), "yes": .bool(true), "no": .bool(false)]))
    }

    func testPartEqualityIncludesFunctionResponseIdentityAndPayload() {
        let first = GeminiPartDecoded(functionResponse: (id: "call_1", name: "lookup", response: .int(1)))
        XCTAssertEqual(first, GeminiPartDecoded(functionResponse: (id: "call_1", name: "lookup", response: .int(1))))
        XCTAssertNotEqual(first, GeminiPartDecoded(functionResponse: (id: "call_2", name: "lookup", response: .int(1))))
        XCTAssertNotEqual(first, GeminiPartDecoded(functionResponse: (id: "call_1", name: "other", response: .int(1))))
        XCTAssertNotEqual(first, GeminiPartDecoded(functionResponse: (id: "call_1", name: "lookup", response: .int(2))))
        XCTAssertNotEqual(first, GeminiPartDecoded())
    }

    private var finishCandidate: JSONValue {
        .array([.array([.null, .int(1)])])
    }

    private func textCandidate(_ text: String) -> JSONValue {
        let part: JSONValue = .array([.null, .string(text)])
        let content: JSONValue = .array([.array([part]), .string("model")])
        return .array([.array([content])])
    }

    private func frame(
        candidates: JSONValue = .null,
        generation: JSONValue = .null,
        feedback: JSONValue = .null,
        usage: JSONValue = .null,
        responseID: String? = nil
    ) -> JSONValue {
        .array([candidates, feedback, usage, .null, generation, .null, .null, responseID.map(JSONValue.string) ?? .null])
    }

    private func feed(_ frames: [JSONValue], into decoder: WireStreamDecoder) throws -> [GeminiDecodedChunk] {
        let response = try JSONValue.array([.array(frames)]).encodedData()
        return try stride(from: 0, to: response.count, by: 7).flatMap { offset in
            try decoder.feed(response.subdata(in: offset..<min(offset + 7, response.count)))
        }
    }
}
