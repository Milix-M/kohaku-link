#!/usr/bin/env bash
# 32-bit Android Echo build. The upstream ASR algorithm stays at chibi-runtime 0.6.0.
set -euo pipefail
cd "$(dirname "$0")"
here=$PWD
rev=577cf2ba0f7dc8dbd65331bac760f380dc37bb2e
target=armv7-linux-androideabi
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to NDK r28b}"
bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
cc="$bin/armv7a-linux-androideabi26-clang"
cxx="$cc++"
cache="${KOHAKU_ASR_BUILD:-$here/.build}"
mkdir -p "$cache"
cache=$(cd "$cache" && pwd)
src="${CHIBI_SRC:-$cache/upstream}"
if [ ! -d "$src/.git" ]; then
  git clone -q --depth 1 --branch v0.6.0 https://github.com/simulacra-inc/chibi-runtime.git "$src"
fi
[ "$(git -C "$src" rev-parse HEAD)" = "$rev" ] || { echo 'Unexpected chibi-runtime revision' >&2; exit 1; }
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$cc"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="-Ctarget-cpu=cortex-a53 -Ctarget-feature=+neon --check-cfg=cfg(kohaku_bench)"
export CARGO_TARGET_DIR="$cache/target"
mode=${1:-app}
if [ "$mode" = bench ]; then
  export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="$CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS --cfg kohaku_bench"
fi
if [ "$mode" != relink ]; then
  mkdir -p "$cache/runtime"
  git -C "$src" archive "$rev" Cargo.toml Cargo.lock crates LICENSE | tar -xf - -C "$cache/runtime"
  # A clean CI runner has no registry cache. Fetch against the original lock
  # before adding the local TTS/Yomi path dependencies. Normal builds stay offline.
  if [[ ${KOHAKU_FETCH_CRATES:-0} == 1 ]]; then
    (cd "$cache/runtime" && cargo fetch --locked --target "$target")
  fi
  python3 - "$cache/runtime" <<'PY'
from pathlib import Path
import sys
base = Path(sys.argv[1])/'crates'
def edit(file,needle,replacement):
    text=file.read_text()
    assert text.count(needle)==1
    file.write_text(text.replace(needle,replacement))
edit(base/'asr/Cargo.toml','["cdylib", "rlib"]','["staticlib"]')
edit(base/'asr/Cargo.toml','chibi-core.workspace = true','chibi-core.workspace = true\nchibi-tts = { path = "../tts" }\nchibi-yomi = { path = "../yomi" }')
# Route all chibi-tts / chibi-yomi Q4 matrix multiplies to our 4-thread ARMv7 NEON kohaku_linear kernel
# instead of the single-threaded scalar Rust Q4::tile fallback.
edit(base/'core/src/integer.rs',
     'let integer = built && matches!(w, Weights::Q4(_)) && inputs.is_multiple_of(BLOCK);',
     'let _ = (built, outputs, inputs); let integer = false;')
# Route chibi-tts attention softmax through NEON kohaku_expsum.
edit(base/'tts/src/ops.rs',
     '''#[cfg(not(all(target_arch = "wasm32", target_feature = "simd128")))]
pub fn softmax(row: &mut [f32], scale: f32) {
    let top = row.iter().copied().fold(f32::NEG_INFINITY, f32::max);
    let mut total = 0.0;
    for v in row.iter_mut() {
        *v = exp_negative((*v - top) * scale);
        total += *v;
    }
    let inverse = 1.0 / total;
    for v in row.iter_mut() {
        *v *= inverse;
    }
}''',
     '''#[cfg(not(all(target_arch = "wasm32", target_feature = "simd128")))]
pub fn softmax(row: &mut [f32], scale: f32) {
    if row.len() >= 4 {
        unsafe extern "C" {
            fn kohaku_expsum(row: *mut f32, count: usize, scale: f32, store: i32, top: *mut f32) -> f32;
        }
        let mut top = 0.0f32;
        let n = row.len();
        let mut total = unsafe { kohaku_expsum(row.as_mut_ptr(), n, scale, 1, &mut top) };
        for v in row[n / 4 * 4..].iter_mut() {
            let e = exp_negative((*v - top) * scale);
            *v = e;
            total += e;
        }
        let inverse = 1.0 / total;
        for v in row.iter_mut() {
            *v *= inverse;
        }
        return;
    }
    let top = row.iter().copied().fold(f32::NEG_INFINITY, f32::max);
    let mut total = 0.0;
    for v in row.iter_mut() {
        *v = exp_negative((*v - top) * scale);
        total += *v;
    }
    let inverse = 1.0 / total;
    for v in row.iter_mut() {
        *v *= inverse;
    }
}''')
with (base/'asr/src/lib.rs').open('a') as f:
    f.write('\n'+Path('recognize.rs').read_text()+'\n'+Path('speech.rs').read_text())
needle='    let mut y = repeated(bias, rows, outputs);'
edit(base/'core/src/linear.rs',needle,needle+'\n'+Path('dispatch.rs').read_text())
needle='    assert!(x.len() >= rows * inputs && w.len() >= inputs * outputs && y.len() >= rows * outputs);'
edit(base/'core/src/linear.rs',needle,needle+"""
    if rows != 0 && inputs != 0 && outputs >= 8 {
        unsafe extern "C" {
            fn kohaku_accumulate(x: *const f32, w: *const f32, y: *mut f32, rows: usize, inputs: usize, outputs: usize);
        }
        unsafe { kohaku_accumulate(x.as_ptr(),w.as_ptr(),y.as_mut_ptr(),rows,inputs,outputs); }
        return;
    }
""")
ops=base/'core/src/ops.rs'
needle='pub fn layer_norm(x: &mut [f32], weight: &[f32], bias: &[f32]) {\n    let width = weight.len();'
edit(ops,needle,needle+"""
    if width > 0 && width % 4 == 0 && bias.len() == width && x.len() % width == 0 {
        unsafe extern "C" {
            fn kohaku_norm(x:*mut f32, weight:*const f32, bias:*const f32, rows:usize, width:usize);
        }
        unsafe { kohaku_norm(x.as_mut_ptr(),weight.as_ptr(),bias.as_ptr(),x.len()/width,width); }
        return;
    }
""")
for name in ['gelu','silu']:
    needle=f'pub fn {name}(x: &mut [f32]) {{'
    edit(ops,needle,needle+"""
    if x.len() % 4 == 0 {
        unsafe extern "C" { fn kohaku_FN(x:*mut f32, count:usize); }
        unsafe {kohaku_FN(x.as_mut_ptr(),x.len());}
        return;
    }
""".replace('FN',name))
needle='    let top = row.iter().copied().fold(f32::NEG_INFINITY, f32::max);'
edit(ops,needle,"""
    if row.len() >= 4 {
        unsafe extern "C" {
            fn kohaku_expsum(row:*mut f32,count:usize,scale:f32,store:i32,top:*mut f32) -> f32;
        }
        let mut top=0.0;
        let n=row.len();
        let mut total=unsafe {kohaku_expsum(row.as_mut_ptr(),n,scale,store as i32,&mut top)};
        for v in row[n/4*4..].iter_mut() {
            let e=exp_negative((*v-top)*scale);
            if store { *v=e; }
            total+=e;
        }
        return (top,total);
    }
"""+needle)
PY
  (cd "$cache/runtime" && cargo build -q --release --offline -p chibi-asr --lib --target "$target")
fi
flags=(-O3 -fPIC -mcpu=cortex-a53 -march=armv8-a -mfpu=neon-fp-armv8 -ffp-contract=off -fvisibility=hidden -ffunction-sections -fdata-sections -Wall -Wextra -Werror)
"$cc" "${flags[@]}" -c linear.c -o "$cache/linear.o"
link=("$cache/linear.o" "$cache/target/$target/release/libchibi_asr.a" "-Wl,--gc-sections" "-Wl,--exclude-libs,ALL" "-Wl,-z,defs" -ldl -lm -llog -landroid -s)
if [ "$mode" = app ]; then
  "$cxx" "${flags[@]}" -fno-exceptions -fno-rtti -nostdlib++ -shared bridge.cpp "${link[@]}" -o "$cache/libkohaku_asr.so"
  (cd "$cache/runtime" && cargo metadata --offline --format-version 1 --filter-platform "$target") > "$cache/meta.json"
  python3 - "$cache" "$(rustc --print sysroot)/share/doc/rust" <<'PY'
import json,sys
from pathlib import Path
cache,doc=map(Path,sys.argv[1:])
lines=['Native chibi-asr for Echo Show 5 (cronos).',
       'chibi-runtime 0.6.0 / Copyright 2026 Sakasegawa / Apache-2.0 (assets/chibi/LICENSE.txt).',
       'Modified for Android: ARM NEON kernels, multi-threaded linear layers and JNI interface.']
for p in json.loads((cache/'meta.json').read_text())['packages']:
    if not p['source']: continue
    lic=Path(p['manifest_path']).parent/'LICENSE-MIT'
    lines.extend([p['name']+' '+p['version'],lic.read_text()])
if (doc/'licenses/MIT.txt').is_file():
    lines.extend(['Rust standard library',(doc/'licenses/MIT.txt').read_text()])
(cache/'native-notices.txt').write_text('\n\n'.join(lines)+'\n')
PY
else
  "$cc" "${flags[@]}" bench.c "${link[@]}" -o "$cache/bench"
fi
