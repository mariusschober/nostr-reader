//! reader-core: normative Reader v2 algorithms (PROTOCOL.md).
//! Thin shells (Kotlin/TS/Swift) must mirror this file and pass codec-v2.

use sha2::{Digest, Sha256};
use unicode_normalization::UnicodeNormalization;
use unicode_properties::{GeneralCategory, GeneralCategoryGroup, UnicodeGeneralCategory};

pub const READER_PROTOCOL: &str = "reader/2";
pub const SYNC_WINDOW_DAYS: i64 = 10;
pub const TRANSPORT_TTL_DAYS: i64 = 7;
pub const MAX_COMPRESSED_BYTES: usize = 5 * 1024 * 1024;
pub const MAX_EXPANDED_BYTES: usize = 20 * 1024 * 1024;
pub const MAX_CHUNKS: usize = 512;
pub const MAX_TITLE_LEN: usize = 500;
pub const MAX_URL_LEN: usize = 2000;

/// What PROTOCOL.md counts as white space. Every runtime uses this list and never its own idea of
/// white space (`char::is_whitespace` differs from Java, JavaScript and Swift).
fn is_line_space(c: char) -> bool {
    matches!(c,
        '\t'..='\r' | '\u{1c}'..=' ' | '\u{a0}' | '\u{1680}' | '\u{180e}' | '\u{2000}'..='\u{200a}'
        | '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}')
}

/// Between two words: the same list without the control characters and U+180E.
fn is_word_space(c: char) -> bool {
    is_line_space(c) && !matches!(c, '\u{b}' | '\u{1c}'..='\u{1f}' | '\u{180e}')
}

/// Canonicalize markdown per PROTOCOL.md. Returns canonical text.
pub fn canonicalize(input: &str) -> String {
    let nfc: String = input.nfc().collect();
    let lf = nfc.replace("\r\n", "\n").replace('\r', "\n");
    let mut out = String::with_capacity(lf.len() + 1);
    let mut blanks = 0;
    for raw in lf.split('\n') {
        let line = raw.trim_end_matches(is_line_space);
        if line.is_empty() {
            blanks = if out.is_empty() { 0 } else { (blanks + 1).min(2) };
            continue;
        }
        if !out.is_empty() {
            out.push('\n');
            (0..blanks).for_each(|_| out.push('\n'));
        }
        out.push_str(line);
        blanks = 0;
    }
    out.push('\n');
    out
}

/// Escape plain text so that Markdown shows exactly that text. Mirrors `escapePlainText` in the
/// Chrome and Android cores; `text-v2.json` pins the result.
pub fn escape_plain_text(input: &str) -> String {
    input.split('\n').map(escape_line).collect::<Vec<_>>().join("\n")
}

fn escape_line(raw: &str) -> String {
    // Markdown would take the indentation of a plain text for code.
    let chars: Vec<char> = raw.trim_start_matches([' ', '\t']).chars().collect();
    let gap = |at: usize| chars.get(at).map_or(true, |c| matches!(c, ' ' | '\t'));
    let run = |mark: char| chars.iter().take_while(|c| **c == mark).count();
    let digits = chars.iter().take_while(|c| c.is_ascii_digit()).count();
    // The one character that would start a heading, quote, list, underline or rule.
    let line_mark = match chars.first() {
        Some('#') if run('#') <= 6 && gap(run('#')) => Some(0),
        Some('>') => Some(0),
        Some('+') if gap(1) => Some(0),
        Some('-') if gap(1) || chars[1] == '-' => Some(0),
        Some('=') if chars[run('=')..].iter().all(|c| matches!(c, ' ' | '\t')) => Some(0),
        Some(_) if (1..=9).contains(&digits) && matches!(chars.get(digits), Some('.' | ')')) && gap(digits + 1) => Some(digits),
        _ => None,
    };
    let mut out = String::with_capacity(raw.len() + 8);
    for (at, c) in chars.iter().enumerate() {
        let markup = match c {
            '\\' | '`' | '*' | '[' | ']' | '~' => true,
            '_' => !(at > 0 && is_letter_or_number(chars[at - 1]) && chars.get(at + 1).is_some_and(|c| is_letter_or_number(*c))),
            '<' => chars.get(at + 1).is_some_and(|c| c.is_ascii_alphabetic() || matches!(c, '!' | '/' | '?')),
            '&' => starts_entity(&chars[at + 1..]),
            _ => false,
        };
        if markup || line_mark == Some(at) {
            out.push('\\');
        }
        out.push(*c);
    }
    out
}

fn starts_entity(rest: &[char]) -> bool {
    let name = if rest.first() == Some(&'#') { &rest[1..] } else { rest };
    let length = name.iter().take_while(|c| c.is_ascii_alphanumeric()).count();
    (1..=32).contains(&length) && name.get(length) == Some(&';')
}

fn is_letter_or_number(c: char) -> bool {
    matches!(c.general_category_group(), GeneralCategoryGroup::Letter | GeneralCategoryGroup::Number)
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    hex_encode(Sha256::digest(bytes).as_slice())
}

fn hex_encode(bytes: &[u8]) -> String {
    const H: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push(H[(b >> 4) as usize] as char);
        s.push(H[(b & 0xf) as usize] as char);
    }
    s
}

pub fn document_id(canonical_markdown: &str) -> String {
    sha256_hex(canonical_markdown.as_bytes())
}

/// Gzip the canonical document (mtime=0 for determinism) and split into
/// `chunk_size`-byte data slices. Caller wraps each slice in DocumentChunkV2.
pub fn pack_chunks(canonical: &str, chunk_size: usize) -> Result<(Vec<u8>, Vec<Vec<u8>>), String> {
    use flate2::{Compression, GzBuilder};
    if chunk_size == 0 {
        return Err("chunk_size must be > 0".into());
    }
    if canonical.is_empty() || canonical.len() > MAX_EXPANDED_BYTES {
        return Err("expanded transfer must be 1 byte to 20 MiB".into());
    }
    let mut enc = GzBuilder::new()
        .mtime(0)
        .operating_system(3)
        .write(Vec::new(), Compression::default());
    use std::io::Write;
    enc.write_all(canonical.as_bytes()).map_err(|e| e.to_string())?;
    let gz = enc.finish().map_err(|e| e.to_string())?;
    if gz.len() > MAX_COMPRESSED_BYTES {
        return Err("compressed transfer exceeds 5 MiB".into());
    }
    let mut chunks = Vec::new();
    let mut i = 0;
    while i < gz.len() {
        let j = (i + chunk_size).min(gz.len());
        chunks.push(gz[i..j].to_vec());
        i = j;
    }
    if chunks.len() > MAX_CHUNKS {
        return Err("chunk count exceeds 512".into());
    }
    Ok((gz, chunks))
}

/// Decode the one-member deterministic Reader v2 gzip profile with strict
/// compressed and expanded limits. CRC/ISIZE are verified by flate2.
pub fn unpack_gzip(gzip: &[u8]) -> Result<Vec<u8>, String> {
    use flate2::bufread::GzDecoder;
    use std::io::{Cursor, Read};
    const HEADER: [u8; 10] = [0x1f, 0x8b, 0x08, 0, 0, 0, 0, 0, 0, 3];
    if gzip.len() < 18 || gzip.len() > MAX_COMPRESSED_BYTES {
        return Err("invalid Reader gzip size".into());
    }
    if gzip[..10] != HEADER {
        return Err("invalid Reader gzip framing".into());
    }
    let mut decoder = GzDecoder::new(Cursor::new(gzip));
    let mut decoded = Vec::new();
    decoder
        .by_ref()
        .take((MAX_EXPANDED_BYTES + 1) as u64)
        .read_to_end(&mut decoded)
        .map_err(|_| "invalid or truncated Reader gzip stream".to_string())?;
    if decoded.is_empty() || decoded.len() > MAX_EXPANDED_BYTES {
        return Err("expanded transfer must be 1 byte to 20 MiB".into());
    }
    if decoder.get_ref().position() as usize != gzip.len() {
        return Err("invalid Reader gzip: expected exactly one member and no trailing bytes".into());
    }
    Ok(decoded)
}

/// Rolling-window sync: return query `since` for now (unix secs).
/// NEVER use last-sync directly (NIP-59 randomized past timestamps).
pub fn sync_since(now_secs: i64) -> i64 {
    now_secs - SYNC_WINDOW_DAYS * 86400
}

/// Count readable words (excludes fenced code, bare links and list markers). A display hint: a
/// receiver counts again and never refuses an article over this number.
pub fn word_count(canonical: &str) -> usize {
    let mut in_fence = false;
    let mut n = 0;
    for line in canonical.split('\n') {
        let t = line.trim_matches(is_line_space);
        if t.starts_with("```") {
            in_fence = !in_fence;
            continue;
        }
        if in_fence {
            continue;
        }
        n += t.split(is_word_space).filter(|w| !w.is_empty() && is_word(w)).count();
    }
    n
}

fn is_word(w: &str) -> bool {
    if w.starts_with("http://") || w.starts_with("https://") {
        return false;
    }
    if w.chars().all(|c| matches!(c, '-' | '*' | '+' | '>')) {
        return false;
    }
    match w.strip_suffix(['.', ')']) {
        Some(number) => number.is_empty() || !number.chars().all(is_decimal_digit),
        None => true,
    }
}

/// Unicode general category Nd.
fn is_decimal_digit(c: char) -> bool {
    c.general_category() == GeneralCategory::DecimalNumber
}

pub fn reading_minutes(word_count: usize) -> u32 {
    ((word_count + 224) / 225).max(1) as u32
}

static PUNCT_DELAY: &[(char, f64)] = &[(',', 1.4), (';', 1.4), (':', 1.4), ('.', 2.2), ('!', 2.2), ('?', 2.2)];

/// RSVP dwell multiplier for one token. Mirrors the TS/Kotlin policy object.
pub fn rsvp_factor(token: &str, paragraph_break: bool, heading_break: bool) -> f64 {
    if heading_break || paragraph_break {
        return 2.7;
    }
    let len = token.chars().count();
    let mut f: f64 = 1.0;
    if len > 12 {
        f = 1.2;
    } else if len > 8 {
        f = 1.1;
    }
    if let Some(last) = token.chars().last() {
        for (p, m) in PUNCT_DELAY {
            if last == *p {
                f = f.max(*m);
            }
        }
    }
    f
}

/// Focal-letter index for RSVP (fixed-X anchor). Same table everywhere.
pub fn focal_index(token_len: usize) -> usize {
    match token_len {
        0 => 0,
        1 => 0,
        2..=5 => 1,
        6..=9 => 2,
        10..=13 => 3,
        _ => ((token_len as f64 * 0.35).round() as usize).min(token_len - 1),
    }
}

/// Split semantic text into narration sentences (TTS model: skip code).
pub fn narrate_sentences(blocks: &[(&str, bool)]) -> Vec<String> {
    // (text, is_code) pairs; code blocks skipped. Same rule as the app's tts/Sentences.kt.
    blocks.iter().filter(|(_, is_code)| !is_code).flat_map(|(text, _)| sentences(text)).collect()
}

/// Never the last word of a sentence.
const TITLES: &[&str] = &[
    "mr", "mrs", "ms", "dr", "prof", "st", "vs", "cf", "ca", "approx", "bzw", "vgl", "hr", "fr", "gen", "sen", "rep",
    "gov", "capt", "lt", "col", "sgt", "e.g", "i.e", "z.b", "d.h", "u.a", "u.s", "u.k", "v.a", "z.t", "sog", "ggf",
    "evtl", "inkl", "bspw",
];
/// Only an abbreviation in front of a number: "No. 5", "S. 12".
const COUNTED: &[&str] =
    &["no", "nr", "art", "abs", "vol", "fig", "pp", "p", "s", "ch", "sec", "bd", "kap", "abb", "tab"];
const STOPS: &str = ".!?…";
const WIDE_STOPS: &str = "。！？";
const CLOSERS: &str = "\"'”’»“‘«)]}›‹」』）】";

fn is_stop(c: char) -> bool {
    STOPS.contains(c) || WIDE_STOPS.contains(c)
}

fn sentences(text: &str) -> Vec<String> {
    let chars: Vec<char> = text.chars().collect();
    let mut out = Vec::new();
    let mut start = 0;
    let mut close = |end: usize| {
        let part = &chars[start..end];
        if part.iter().any(|c| !c.is_whitespace() && !is_stop(*c)) {
            out.push(part.iter().collect::<String>().trim().to_string());
        }
        start = end;
    };
    let mut at = 0;
    while at < chars.len() {
        if chars[at] == '\n' {
            close(at);
        }
        if !is_stop(chars[at]) {
            at += 1;
            continue;
        }
        let mut end = at + 1;
        while end < chars.len() && is_stop(chars[end]) {
            end += 1;
        }
        let wide = WIDE_STOPS.contains(chars[end - 1]);
        let single = end - at == 1 && chars[at] == '.';
        while end < chars.len() && CLOSERS.contains(chars[end]) {
            end += 1;
        }
        if wide || ends_here(&chars, at, end, single) {
            close(end);
        }
        at = end;
    }
    close(chars.len());
    out
}

fn ends_here(chars: &[char], stop: usize, end: usize, single: bool) -> bool {
    if end < chars.len() && !chars[end].is_whitespace() {
        return false;
    }
    let mut next = end;
    while next < chars.len() && chars[next].is_whitespace() {
        if chars[next] == '\n' {
            return true;
        }
        next += 1;
    }
    let Some(following) = chars.get(next) else { return true };
    if following.is_lowercase() {
        return false;
    }
    if !single {
        return true;
    }
    let mut from = stop;
    while from > 0 && (chars[from - 1].is_alphanumeric() || chars[from - 1] == '.') {
        from -= 1;
    }
    let word: String = chars[from..stop].iter().collect::<String>().to_lowercase();
    let length = word.chars().count();
    let number = length > 0 && word.chars().all(|c| c.is_ascii_digit());
    !(TITLES.contains(&word.as_str())
        || (COUNTED.contains(&word.as_str()) && following.is_ascii_digit())
        || (length == 1 && word.chars().all(char::is_alphabetic))
        || (length <= 2 && number && !following.is_ascii_digit()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_full_stop_is_not_always_an_end() {
        let said = narrate_sentences(&[
            ("Dr. Meyer paid 3.5 euros, z. B. on example.com. He left!\nReally? Yes.", false),
            ("let x = 1.", true),
        ]);
        assert_eq!(
            said,
            ["Dr. Meyer paid 3.5 euros, z. B. on example.com.", "He left!", "Really?", "Yes."]
        );
    }
    use serde_json::Value;

    fn codec_fixture() -> Value {
        serde_json::from_str(include_str!("../../shared/test-vectors/codec-v2.json")).unwrap()
    }

    #[test]
    fn golden_document_id() {
        let md = "Hello Reader\n\nThis is a golden-vector article. It has two paragraphs.\n\n- one\n- two\n";
        assert_eq!(canonicalize(md), md);
        assert_eq!(
            document_id(md),
            "78dad25a190e768000a895240766cbbcaab76c3d49db0129b5ba703ce5bff2d8"
        );
    }

    #[test]
    fn text_vectors_agree_with_every_other_runtime() {
        let fixture: Value = serde_json::from_str(include_str!("../../shared/test-vectors/text-v2.json")).unwrap();
        for vector in fixture["vectors"].as_array().unwrap() {
            let name = vector["name"].as_str().unwrap();
            let canonical = vector["canonicalMarkdown"].as_str().unwrap();
            assert_eq!(canonicalize(vector["source"].as_str().unwrap()), canonical, "{name}");
            assert_eq!(canonicalize(canonical), canonical, "{name}");
            assert_eq!(document_id(canonical), vector["documentId"].as_str().unwrap(), "{name}");
            assert_eq!(word_count(canonical) as u64, vector["words"].as_u64().unwrap(), "{name}");
        }
        for escape in fixture["escapes"].as_array().unwrap() {
            assert_eq!(escape_plain_text(escape["text"].as_str().unwrap()), escape["markdown"].as_str().unwrap());
        }
    }

    #[test]
    fn codec_v2_vectors_are_exact_and_decodable() {
        let fixture = codec_fixture();
        assert_eq!(fixture["protocol"], READER_PROTOCOL);
        for vector in fixture["vectors"].as_array().unwrap() {
            let source = vector["source"].as_str().unwrap();
            let canonical = vector["canonicalMarkdown"].as_str().unwrap();
            assert_eq!(canonicalize(source), canonical);
            let (gzip, chunks) = pack_chunks(canonical, 32 * 1024).unwrap();
            assert_eq!(chunks.len(), 1);
            assert_eq!(sha256_hex(&gzip), vector["normativeGzipSha256"].as_str().unwrap());
            assert_eq!(hex_encode(&gzip), vector["normativeGzipHex"].as_str().unwrap());
            let chrome = vector["chromeGzipHex"].as_str().unwrap();
            let chrome_bytes = (0..chrome.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&chrome[i..i + 2], 16).unwrap())
                .collect::<Vec<_>>();
            assert_eq!(unpack_gzip(&chrome_bytes).unwrap(), canonical.as_bytes());
            assert_eq!(unpack_gzip(&gzip).unwrap(), canonical.as_bytes());
            assert_eq!(pack_chunks(canonical, 32 * 1024).unwrap().0, gzip);
        }
    }

    #[test]
    fn codec_v2_rejects_wrong_truncated_corrupt_and_oversized_input() {
        use flate2::{Compression, GzBuilder};
        use std::io::Write;
        let (good, _) = pack_chunks("safe\n", 1024).unwrap();
        let mut zlib = vec![0x78, 0x9c];
        zlib.extend_from_slice(&good[10..good.len() - 8]);
        assert!(unpack_gzip(&zlib).is_err());
        assert!(unpack_gzip(&good[..good.len() - 1]).is_err());
        let mut corrupt = good.clone();
        let trailer = corrupt.len() - 8;
        corrupt[trailer] ^= 1;
        assert!(unpack_gzip(&corrupt).is_err());
        let mut concatenated = good.clone();
        concatenated.extend_from_slice(&good);
        assert!(unpack_gzip(&concatenated).is_err());
        let mut trailing = good.clone();
        trailing.push(0);
        assert!(unpack_gzip(&trailing).is_err());
        assert!(unpack_gzip(&vec![0; MAX_COMPRESSED_BYTES + 1]).is_err());
        assert!(pack_chunks(&"x".repeat(MAX_EXPANDED_BYTES + 1), 1024).is_err());

        let too_large = vec![0u8; MAX_EXPANDED_BYTES + 1];
        let mut encoder = GzBuilder::new()
            .mtime(0)
            .operating_system(3)
            .write(Vec::new(), Compression::default());
        encoder.write_all(&too_large).unwrap();
        assert!(unpack_gzip(&encoder.finish().unwrap()).is_err());
    }

    #[test]
    fn word_count_and_minutes() {
        let md = "Hello Reader\n\nThis is a golden-vector article. It has two paragraphs.\n\n- one\n- two\n";
        assert_eq!(word_count(md), 13);
        assert_eq!(reading_minutes(13), 1);
        assert_eq!(reading_minutes(225), 1);
        assert_eq!(reading_minutes(226), 2);
    }

    #[test]
    fn rsvp_policy_spot() {
        assert_eq!(focal_index(1), 0);
        assert_eq!(focal_index(4), 1);
        assert_eq!(focal_index(8), 2);
        assert_eq!(focal_index(12), 3);
        assert!((rsvp_factor("word", false, false) - 1.0).abs() < 1e-9);
        assert!((rsvp_factor("end.", false, false) - 2.2).abs() < 1e-9);
        assert!((rsvp_factor("x", true, false) - 2.7).abs() < 1e-9);
    }

    #[test]
    fn sync_window_is_10_days() {
        assert_eq!(sync_since(1_725_400_000) , 1_725_400_000 - 864000);
    }
}
