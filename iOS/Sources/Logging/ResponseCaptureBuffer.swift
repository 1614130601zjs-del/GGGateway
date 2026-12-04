import Foundation

struct ResponseCaptureBuffer {
    static let byteLimit = 4 * 1024 * 1024
    private static let maxChunks = 500

    private let fieldLimit: Int
    private var clientData = Data()
    private var clientDataTruncated = false
    private var upstream: ChunkList
    private var client: ChunkList
    private var chunksForMerge: [GeminiDecodedChunk] = []
    private var mergeBytesRemaining: Int
    private(set) var mergeWasTruncated = false

    init(maxBytes: Int = Self.byteLimit) {
        let fieldLimit = max(0, maxBytes) / 4
        self.fieldLimit = min(fieldLimit, CaptureText.fieldByteLimit)
        upstream = ChunkList(remainingBytes: fieldLimit)
        client = ChunkList(remainingBytes: fieldLimit)
        mergeBytesRemaining = fieldLimit
    }

    var clientRawResponse: String {
        CaptureText.limited(CaptureText.decodePrefix(clientData), to: fieldLimit, truncated: clientDataTruncated)
    }

    var upstreamChunks: [String] { upstream.snapshot }
    var clientChunks: [String] { client.snapshot }

    mutating func appendClientFrame(_ frame: String, chunk: (() -> String)? = nil) {
        if !clientDataTruncated {
            let bytes = frame.utf8
            let prefix = bytes.prefix(fieldLimit - clientData.count)
            clientData.append(contentsOf: prefix)
            clientDataTruncated = prefix.endIndex != bytes.endIndex
        }
        if let chunk { client.append(frame.utf8.count > fieldLimit ? CaptureText.truncationNotice : chunk()) }
    }

    mutating func replaceClientResponse(_ text: String) {
        clientData = Data()
        clientDataTruncated = false
        appendClientFrame(text)
    }

    mutating func appendUpstreamChunk(
        _ chunk: GeminiDecodedChunk, forMerge: Bool
    ) {
        if chunk.wireByteCount > fieldLimit {
            upstream.wasTruncated = true
            if forMerge { mergeWasTruncated = true }
            return
        }
        let keepForMerge = forMerge && !mergeWasTruncated && chunksForMerge.count < Self.maxChunks
            && max(1, chunk.wireByteCount) <= mergeBytesRemaining
        if forMerge && !keepForMerge { mergeWasTruncated = true }
        guard upstream.canAppend || keepForMerge else {
            upstream.wasTruncated = true
            return
        }

        let pretty = chunk.toGeminiJSONValue().encodedString(pretty: true)
        if keepForMerge {
            let cost = max(1, chunk.wireByteCount, pretty.utf8.count)
            if cost <= mergeBytesRemaining {
                var retained = chunk
                retained.continuationToken = nil
                chunksForMerge.append(retained)
                mergeBytesRemaining -= cost
            } else {
                mergeWasTruncated = true
            }
        }
        upstream.append(pretty)
    }

    func mergedUpstream(coalesceSignedTail: Bool = false) -> JSONValue? {
        guard !chunksForMerge.isEmpty else { return nil }
        return MakerSuiteWireDecoder.mergeChunks(chunksForMerge, coalesceSignedTail: coalesceSignedTail)
    }

    func describe(_ value: JSONValue?, truncated: Bool = false) -> String {
        CaptureText.limited(value?.encodedString(pretty: true) ?? "", to: fieldLimit, truncated: truncated)
    }

    private struct ChunkList {
        var remainingBytes: Int
        var wasTruncated = false
        private var chunks: [String] = []

        init(remainingBytes: Int) { self.remainingBytes = remainingBytes }

        var canAppend: Bool {
            !wasTruncated && chunks.count < maxChunks - 1 && remainingBytes > CaptureText.truncationNotice.utf8.count
        }

        var snapshot: [String] {
            let notice = CaptureText.truncationNotice
            guard wasTruncated, remainingBytes >= notice.utf8.count, chunks.last?.hasSuffix(notice) != true else { return chunks }
            return chunks + [notice]
        }

        mutating func append(_ makeText: @autoclosure () -> String) {
            guard canAppend else {
                wasTruncated = true
                return
            }
            let text = makeText()
            let space = remainingBytes - CaptureText.truncationNotice.utf8.count
            let entry = CaptureText.limited(text, to: min(space, 64 * 1024))
            chunks.append(entry)
            remainingBytes -= entry.utf8.count
            if text.utf8.count > space { wasTruncated = true }
        }
    }
}
