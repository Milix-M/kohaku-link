from pathlib import Path
import zipfile
d=Path('voices')
with zipfile.ZipFile('engine.zip','w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
 for f in sorted(d.iterdir()):
  if f.is_file() and f.name in ['a.voice.gguf','b.voice.gguf','c.voice.gguf','LICENSE-APACHE-2.0','LICENSE-MIT','README.md']:
   z.write(f,f.name)
 z.write("package/LICENSE","noise-worklet-LICENSE.txt")
 z.write("rnnoise-LICENSE.txt")
 z.write("shiguredo-LICENSE.txt")
 z.write('port/irodori-kohaku.exe','irodori-kohaku.exe')
 z.write('licenses/irodori-cpu-LICENSE.txt','irodori-cpu-LICENSE.txt')
 z.write('licenses/MinGW-Copyright.txt','MinGW-Copyright.txt')
 z.write('licenses/Go-LICENSE.txt','Go-LICENSE.txt')
 z.writestr('NOTICE.txt','Kohaku Link 1.12.6, 2026-12-15. Includes RNNoise by Xiph, shiguredo rnnoise-wasm and @sapphi-red web-noise-suppressor 0.4.2 with a readiness notification. Added overlapping, incremental decoding. Modified style encoding reuse and memory management. Includes a modified version of irodori-cpu v0.1.4 (https://github.com/nyosegawa/irodori-cpu), Apache License 2.0. Changes include variable-length windows and progressive decoding, cancellation checkpoints, thread scheduling, batched text encoding, tiled voice generation and 64-channel attention, AVX2 paired integer products, fused decoder activation and workspace reuse, rolling decoder windows with shared prefix layers, live synthesis phase reporting, the Windows worker entry point, Windows memory mapping, CPU feature detection, reporting and AVX2, AVX-VNNI and AVX-512 kernels, voice projection reuse and decoder window trimming. This build is unofficial. Uses Irodori-TTS-v5-Small-MF by Aratako.\n')
print(Path('engine.zip').stat().st_size)
