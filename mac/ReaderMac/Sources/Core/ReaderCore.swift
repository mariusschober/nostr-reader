import CryptoKit
import Foundation

/// Swift mirror of reader-core + PROTOCOL.md. Codec-v2 gates every release.
/// Full app binds the Rust crate via UniFFI; this package pins the algorithms
/// and ships the Mac sender + reader UI against the same vectors.
public enum ReaderCore {
    public static let protocolVersion = "reader/2"
    public static let syncWindowDays = 10
    public static let maxCompressedBytes = 5 * 1024 * 1024
    public static let maxExpandedBytes = 20 * 1024 * 1024
    public static let maxChunks = 512

    /// What PROTOCOL.md counts as white space. Every runtime uses this list and never its own
    /// idea of white space, so that the same article has the same id everywhere.
    static func isLineSpace(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.value {
        case 0x09...0x0D, 0x1C...0x20, 0xA0, 0x1680, 0x180E, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000:
            return true
        default:
            return false
        }
    }

    /// Between two words: the same list without the control characters and U+180E.
    static func isWordSpace(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.value {
        case 0x0B, 0x1C...0x1F, 0x180E: return false
        default: return isLineSpace(scalar)
        }
    }

    public static func canonicalize(_ input: String) -> String {
        let newline: Unicode.Scalar = "\n"
        let lf = input.precomposedStringWithCanonicalMapping
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        var out = String.UnicodeScalarView()
        var blanks = 0
        for raw in lf.unicodeScalars.split(separator: newline, omittingEmptySubsequences: false) {
            guard let last = raw.lastIndex(where: { !isLineSpace($0) }) else {
                if !out.isEmpty { blanks = min(2, blanks + 1) }
                continue
            }
            if !out.isEmpty { out.append(contentsOf: repeatElement(newline, count: blanks + 1)) }
            out.append(contentsOf: raw[...last])
            blanks = 0
        }
        out.append(newline)
        return String(out)
    }

    public static func sha256Hex(_ bytes: Data) -> String {
        SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
    }

    public static func documentId(_ canonical: String) -> String {
        sha256Hex(Data(canonical.utf8))
    }

    public static func syncSince(nowSecs: Int) -> Int {
        // CRITICAL: rolling window, never last-sync (NIP-59 randomized past timestamps).
        nowSecs - syncWindowDays * 86400
    }

    /// A display hint: a receiver counts again and never refuses an article over this number.
    public static func wordCount(_ canonical: String) -> Int {
        let newline: Unicode.Scalar = "\n"
        var inFence = false
        var count = 0
        for raw in canonical.unicodeScalars.split(separator: newline) {
            guard let first = raw.firstIndex(where: { !isLineSpace($0) }),
                  let last = raw.lastIndex(where: { !isLineSpace($0) }) else { continue }
            let line = raw[first...last]
            if line.starts(with: "```".unicodeScalars) { inFence.toggle(); continue }
            if inFence { continue }
            for word in line.split(whereSeparator: isWordSpace) where isWord(word) { count += 1 }
        }
        return count
    }

    /// Bare links and the markers of lists and quotes are not words.
    static func isWord(_ word: Substring.UnicodeScalarView) -> Bool {
        if word.starts(with: "http://".unicodeScalars) || word.starts(with: "https://".unicodeScalars) { return false }
        if word.allSatisfy({ "-*+>".unicodeScalars.contains($0) }) { return false }
        guard word.count > 1, let mark = word.last, mark == "." || mark == ")" else { return true }
        return !word.dropLast().allSatisfy { $0.properties.generalCategory == .decimalNumber }
    }

    public static func readingMinutes(_ words: Int) -> Int { max(1, (words + 224) / 225) }

    public static func focalIndex(_ len: Int) -> Int {
        switch len {
        case ...1: return 0
        case 2...5: return 1
        case 6...9: return 2
        case 10...13: return 3
        default: return min(len - 1, Int((Double(len) * 0.35).rounded()))
        }
    }

    public static func rsvpFactor(token: String, paragraphBreak: Bool, headingBreak: Bool) -> Double {
        if headingBreak || paragraphBreak { return 2.7 }
        let len = token.count
        var f = 1.0
        if len > 12 { f = 1.2 } else if len > 8 { f = 1.1 }
        if let last = token.last {
            if ".!?".contains(last) { f = max(f, 2.2) }
            else if ",;:".contains(last) { f = max(f, 1.4) }
        }
        return f
    }
}
