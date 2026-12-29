// Linked only into the offline Android recognizer. No model state or PCM escapes this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn kohaku_recognize(
    bytes: *const u8, length: usize, pcm: *const i16, count: usize,
    out: *mut u8, capacity: usize,
) -> i32 {
    if bytes.is_null() || (bytes as usize) % 4 != 0 || pcm.is_null() || out.is_null()
        || count == 0 || count > 8 * 16000 || length != 17991840 {
        return -1;
    }
    let result = std::panic::catch_unwind(|| {
        // JNI owns both slices and keeps them alive until the synchronous call returns.
        let file = chibi_core::gguf::read(unsafe {std::slice::from_raw_parts(bytes, length)}).ok()?;
        let model = model::Model::new(&file).ok()?;
        let samples: Vec<f32> = unsafe {std::slice::from_raw_parts(pcm, count)}
            .iter().map(|&s| f32::from(s) / 32768.0).collect();
        let start = std::time::Instant::now();
        let result = model.recognize(&samples, &|| start.elapsed().as_secs_f64() * 1e3);
        #[cfg(kohaku_bench)]
        eprintln!("stages {}",result.to_json()["time"]);
        let text = if result.sel.is_empty() {result.ctc} else {result.sel};
        if text.len() > capacity {return None;}
        unsafe {std::ptr::copy_nonoverlapping(text.as_ptr(), out, text.len());}
        Some(text.len() as i32)
    });
    unsafe extern "C" { fn kohaku_finish(); }
    unsafe { kohaku_finish(); }
    result.ok().flatten().unwrap_or(-1)
}
