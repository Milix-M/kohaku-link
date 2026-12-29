    // Only the 32-bit ARM Android build of the speech recognizer uses this path.
    // Multiplication and reduction remain in float32 and in input order.
    if rows > 0 && inputs > 0 && outputs >= 8 && inputs % 32 == 0 {
        unsafe extern "C" {
            fn kohaku_linear(x: *const f32, raw: *const u8, y: *mut f32,
                             rows: usize, inputs: usize, outputs: usize, q4: i32);
        }
        let matrix = match w {
            Weights::Q4(raw) if raw.len() >= inputs / 32 * outputs * 20 => Some((raw.as_ptr(), 1)),
            Weights::F32(raw) if raw.len() >= inputs * outputs => Some((raw.as_ptr().cast(), 0)),
            _ => None,
        };
        if let Some((raw, q4)) = matrix {
            assert_eq!(y.len(), rows * outputs);
            // All workers finish before this returns. No two workers write the same columns.
            unsafe {kohaku_linear(x.as_ptr(),raw,y.as_mut_ptr(),rows,inputs,outputs,q4);}
            // The text and kana heads have 4646 and 87 outputs. Their last
            // partial tile uses the reference dequantizer, without overreads.
            if outputs % 8 != 0 {
                let mut line = vec![0f32; inputs];
                for col in outputs / 8 * 8..outputs {
                    w.values(col * inputs, inputs, &mut line);
                    for row in 0..rows {
                        let sum = &mut y[row * outputs + col];
                        for i in 0..inputs { *sum += x[row * inputs + i] * line[i]; }
                    }
                }
            }
            return y;
        }
    }
