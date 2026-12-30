// Offline ARMv7 NEON chibi-yomi + chibi-tts synthesis, sharing chibi-core's NEON kernels.
use std::collections::{HashMap, HashSet};
use std::sync::Mutex;

struct TtsState {
    yomi: chibi_yomi::model::Model<'static>,
    words: chibi_yomi::words::Words,
    tts: chibi_tts::model::Model<'static>,
    symbol_id: HashMap<String, usize>,
    phones: HashSet<String>,
}

static TTS: Mutex<Option<TtsState>> = Mutex::new(None);

fn is_mora_end(s: &str) -> bool {
    matches!(s, "a" | "i" | "u" | "e" | "o" | "A" | "I" | "U" | "E" | "O" | "N" | "cl")
}

fn is_voiceless_onset(s: &str) -> bool {
    matches!(s, "k" | "s" | "t" | "h" | "p" | "f" | "sh" | "ch" | "ts" | "ky" | "hy" | "py" | "fy" | "ty" | "kw")
}

fn is_fricative(s: &str) -> bool {
    matches!(s, "s" | "sh" | "h" | "f" | "hy" | "fy")
}

fn is_final_mark(s: &str) -> bool {
    matches!(s, "_" | "?" | "!" | "<eos>")
}

fn is_punct(s: &str) -> bool {
    matches!(s, "_" | "?" | "!")
}

fn devoice(symbols: &[String], pitch: &[u8], phones: &HashSet<String>) -> Vec<String> {
    struct Mora {
        onset: Vec<String>,
        end: usize,
        pitch: u8,
        after: String,
    }
    let mut morae: Vec<Mora> = Vec::new();
    let mut onset: Vec<String> = Vec::new();
    for (i, s) in symbols.iter().enumerate() {
        if s == "<sp>" || s == "<eos>" || is_punct(s) {
            if let Some(last) = morae.last_mut() {
                if last.after.is_empty() || last.after == "<sp>" {
                    last.after = s.clone();
                }
            }
            continue;
        }
        if is_mora_end(s) {
            morae.push(Mora { onset: std::mem::take(&mut onset), end: i, pitch: pitch[i], after: String::new() });
        } else if phones.contains(s) {
            onset.push(s.clone());
        }
    }
    let mut out: Vec<String> = symbols.to_vec();
    let mut done = vec![false; morae.len()];
    let candidate = |m: &Mora, out: &[String]| -> bool {
        (out[m.end] == "i" || out[m.end] == "u")
            && m.onset.last().is_some_and(|o| is_voiceless_onset(o))
    };
    let can_go = |k: usize, out: &[String]| -> bool {
        let m = &morae[k];
        if is_final_mark(&m.after) || k + 1 == morae.len() {
            return m.onset.last().is_some_and(|o| o == "s") && out[m.end] == "u";
        }
        let next = &morae[k + 1];
        m.pitch != 3
            && symbols[next.end] != "cl"
            && next.onset.first().is_some_and(|o| is_voiceless_onset(o))
    };
    let mut k = 0;
    while k < morae.len() {
        if !candidate(&morae[k], &out) || (k > 0 && done[k - 1]) || !can_go(k, &out) {
            k += 1;
            continue;
        }
        if k + 1 < morae.len()
            && !is_final_mark(&morae[k].after)
            && morae[k + 1].onset.first().is_some_and(|o| is_fricative(o))
            && candidate(&morae[k + 1], &out)
            && can_go(k + 1, &out)
        {
            done[k + 1] = true;
            k += 2;
            continue;
        }
        done[k] = true;
        k += 1;
    }
    for (j, m) in morae.iter().enumerate() {
        if done[j] {
            out[m.end] = out[m.end].to_uppercase();
        }
    }
    out
}

fn shorter(text: &str) -> Vec<String> {
    let mut pieces = Vec::new();
    let mut cur = String::new();
    for ch in text.chars() {
        cur.push(ch);
        if matches!(ch, '、' | '，' | ',' | '；' | ';' | '：' | ':') {
            pieces.push(std::mem::take(&mut cur));
        }
    }
    if !cur.is_empty() {
        pieces.push(cur);
    }
    if pieces.len() > 1 {
        return pieces;
    }
    let chars: Vec<char> = text.chars().collect();
    if chars.len() < 2 {
        return Vec::new();
    }
    let half = (chars.len() + 1) / 2;
    vec![chars[..half].iter().collect(), chars[half..].iter().collect()]
}

fn split_sentences(text: &str) -> Vec<String> {
    const ENDS: &str = "。．！？!?…";
    const OPENING: &str = "「『（(【〈《“‘";
    const CLOSING: &str = "」』）)】〉》\"'”’";
    let trimmed = text.trim_end();
    if trimmed.is_empty() {
        return Vec::new();
    }
    let chars_end: Vec<char> = trimmed.chars().collect();
    let mut end = chars_end.len();
    while end > 0 && CLOSING.contains(chars_end[end - 1]) {
        end -= 1;
    }
    let finished = if end > 0 && (ENDS.contains(chars_end[end - 1]) || matches!(chars_end[end - 1], '、' | '，' | ',')) {
        text.to_string()
    } else {
        format!("{trimmed}。")
    };

    let mut parts: Vec<String> = Vec::new();
    for line in finished.lines() {
        let chars: Vec<char> = line.trim().chars().collect();
        let mut current = String::new();
        let mut depth: usize = 0;
        let mut ended = false;
        for (i, &ch) in chars.iter().enumerate() {
            if ended && (CLOSING.contains(ch) || ENDS.contains(ch)) {
                if let Some(last) = parts.last_mut() {
                    last.push(ch);
                }
                continue;
            }
            ended = false;
            current.push(ch);
            if OPENING.contains(ch) {
                depth += 1;
            } else if CLOSING.contains(ch) && depth > 0 {
                depth -= 1;
            } else if ENDS.contains(ch) && depth == 0 {
                let is_dec = ch == '．'
                    && i > 0
                    && i + 1 < chars.len()
                    && chars[i - 1].is_numeric()
                    && chars[i + 1].is_numeric();
                if !is_dec {
                    parts.push(std::mem::take(&mut current));
                    ended = true;
                }
            }
        }
        if !current.trim().is_empty() {
            parts.push(current);
        }
    }
    let mut merged: Vec<String> = Vec::new();
    for p in parts {
        let has_alnum = p.chars().any(|c| c.is_alphanumeric());
        if !merged.is_empty() && !has_alnum {
            if let Some(last) = merged.last_mut() {
                last.push_str(&p);
            }
        } else if has_alnum {
            merged.push(p.trim().to_string());
        }
    }
    merged
}

fn synth_piece(state: &TtsState, tts: &chibi_tts::model::Model<'_>, piece: &str, voice: usize, depth: usize, out: &mut Vec<f32>) -> Result<(), String> {
    if depth > 6 {
        return Ok(());
    }
    let trimmed = piece.trim();
    if trimmed.is_empty() {
        return Ok(());
    }
    let empty_given = chibi_yomi::words::Words::default();
    let (norm, spans) = state.words.find(trimmed, &empty_given);
    let read = match state.yomi.read(&norm, &spans) {
        Ok(r) => r,
        Err(_) => {
            for sub in shorter(trimmed) {
                synth_piece(state, tts, &sub, voice, depth + 1, out)?;
            }
            return Ok(());
        }
    };
    let layer = match chibi_yomi::layer1::layer1(&norm, &read.tokens, &read.long) {
        Ok(l) => l,
        Err(_) => return Ok(()),
    };
    if layer.symbols.len() < 3 {
        return Ok(());
    }
    let unk = "<unk>".to_string();
    let named: Vec<String> = layer.symbols.iter()
        .map(|s| if state.symbol_id.contains_key(s) { s.clone() } else { unk.clone() })
        .collect();
    if !named.iter().any(|s| state.phones.contains(s) || s == "<unk>") {
        return Ok(());
    }
    let devoiced = devoice(&named, &layer.pitch, &state.phones);
    if devoiced.len() > tts.config.max_tokens.saturating_sub(12) {
        for sub in shorter(trimmed) {
            synth_piece(state, tts, &sub, voice, depth + 1, out)?;
        }
        return Ok(());
    }
    let ids: Vec<usize> = devoiced.iter()
        .map(|s| *state.symbol_id.get(s).or_else(|| state.symbol_id.get("<unk>")).unwrap_or(&0))
        .collect();
    let pitch_levels = tts.config.pitch_values;
    let stress: Vec<usize> = layer.pitch.iter()
        .map(|&p| if pitch_levels == 4 { p as usize } else if p == 3 { 2 } else { p as usize })
        .collect();
    let opts = chibi_tts::model::Options {
        voice,
        speed: 1.0,
        pitch_shift: 0.0,
        pitch_range: 1.0,
        seed: 0,
    };
    let res = tts.synthesize(&ids, &stress, &opts, None, None, |d| Ok::<_, String>(d))?;
    out.extend_from_slice(&res.audio);
    Ok(())
}

/// Initializes persistent mmap-backed chibi-yomi + chibi-tts models once.
/// Caller guarantees the backing AAsset buffers stay alive for the process lifetime.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn kohaku_tts_init(
    yomi_bytes: *const u8, yomi_len: usize,
    dict_bytes: *const u8, dict_len: usize,
    tts_bytes: *const u8, tts_len: usize,
) -> i32 {
    if yomi_bytes.is_null() || dict_bytes.is_null() || tts_bytes.is_null() {
        return -1;
    }
    if (yomi_bytes as usize) % 4 != 0 || (tts_bytes as usize) % 4 != 0 {
        return -1;
    }
    let res = std::panic::catch_unwind(|| {
        let mut guard = TTS.lock().ok()?;
        if guard.is_some() {
            return Some(0);
        }
        let yomi_slice: &'static [u8] = unsafe { std::slice::from_raw_parts(yomi_bytes, yomi_len) };
        let dict_slice: &'static [u8] = unsafe { std::slice::from_raw_parts(dict_bytes, dict_len) };
        let tts_slice: &'static [u8] = unsafe { std::slice::from_raw_parts(tts_bytes, tts_len) };

        let yomi_file = chibi_core::gguf::read(yomi_slice).ok()?;
        let yomi = chibi_yomi::model::Model::new(&yomi_file).ok()?;
        let dict_str = std::str::from_utf8(dict_slice).ok()?;
        let words = chibi_yomi::words::Words::parse(dict_str).ok()?;
        let tts_file = chibi_core::gguf::read(tts_slice).ok()?;
        let tts = chibi_tts::model::Model::new(&tts_file).ok()?;

        let mut symbol_id = HashMap::new();
        let mut phones = HashSet::new();
        for (idx, sym) in tts.config.symbols.iter().enumerate() {
            symbol_id.insert(sym.clone(), idx);
            if !matches!(sym.as_str(), "<pad>" | "<bos>" | "<eos>" | "<sp>" | "<unk>" | "_" | "?" | "!") {
                phones.insert(sym.clone());
            }
        }
        *guard = Some(TtsState { yomi, words, tts, symbol_id, phones });
        Some(0)
    });
    res.ok().flatten().unwrap_or(-1)
}

/// Synthesizes NFKC UTF-8 Japanese text to 24 kHz mono PCM16 into a heap buffer
/// owned by Rust until freed with `kohaku_tts_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn kohaku_tts_speak(
    utf8_text: *const u8, text_len: usize, voice: i32,
    extra: *const u8, extra_len: usize,
    out_ptr: *mut *mut i16, out_samples: *mut usize,
) -> i32 {
    if utf8_text.is_null() || text_len == 0 || out_ptr.is_null() || out_samples.is_null() {
        return -1;
    }
    let res = std::panic::catch_unwind(|| {
        let text = std::str::from_utf8(unsafe { std::slice::from_raw_parts(utf8_text, text_len) }).ok()?;
        let guard = TTS.lock().ok()?;
        let state = guard.as_ref()?;
        // Stored IDs 0 and 1 retain their original speakers. Never substitute a
        // different voice when a model is missing or incompatible.
        let name = *["mio", "yamato", "mimi", "shitora", "maid-k2-3481"].get(voice as usize)?;
        let additional;
        let tts = if voice < 2 {
            &state.tts
        } else {
            if extra.is_null() || (extra as usize) % 4 != 0 || extra_len == 0 {
                return None;
            }
            let bytes = unsafe { std::slice::from_raw_parts(extra, extra_len) };
            additional = chibi_tts::model::Model::new(&chibi_core::gguf::read(bytes).ok()?).ok()?;
            if additional.config.symbols != state.tts.config.symbols {
                return None;
            }
            &additional
        };
        let speaker = tts.config.voices.iter().position(|v| v == name)?;
        let mut audio: Vec<f32> = Vec::new();
        for sentence in split_sentences(text) {
            synth_piece(state, tts, &sentence, speaker, 0, &mut audio).ok()?;
        }
        if audio.is_empty() {
            return None;
        }
        let mut peak = 0.0f32;
        for &v in &audio {
            let a = v.abs();
            if a > peak { peak = a; }
        }
        let scale = if peak > 0.99 { 0.99 / peak } else { 1.0 };
        let mut pcm: Vec<i16> = audio.iter()
            .map(|&v| ((v * scale).clamp(-1.0, 1.0) * 32767.0).round() as i16)
            .collect();
        pcm.shrink_to_fit();
        let len = pcm.len();
        let ptr = pcm.as_mut_ptr();
        std::mem::forget(pcm);
        unsafe {
            *out_ptr = ptr;
            *out_samples = len;
        }
        Some(0)
    });
    // Keep the thread-local NEON worker pool warm across chunks on the dedicated Kohaku-TTS thread.
    res.ok().flatten().unwrap_or(-1)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn kohaku_tts_free(ptr: *mut i16, len: usize) {
    if !ptr.is_null() && len > 0 {
        unsafe { drop(Vec::from_raw_parts(ptr, len, len)); }
    }
}
