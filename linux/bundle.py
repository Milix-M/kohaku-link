import zipfile
from pathlib import Path as P
with zipfile.ZipFile('linux/engine.zip','w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
 for name in ['a.voice.gguf','b.voice.gguf','c.voice.gguf','LICENSE-APACHE-2.0','LICENSE-MIT','README.md','Go-LICENSE.txt','irodori-cpu-LICENSE.txt']:
  z.write(P('licenses' if name in ['Go-LICENSE.txt','irodori-cpu-LICENSE.txt'] else 'voices',name),name)
 z.write('linux/irodori-kohaku','irodori-kohaku')
 z.writestr('NOTICE.txt','Kohaku Link 1.12.5 Linux x86_64, 2026-12-15. Unofficial build of irodori-cpu v0.1.4 (https://github.com/nyosegawa/irodori-cpu) under Apache 2.0. Changes include variable-length windows and progressive decoding, cancellation checkpoints, thread scheduling, batched text encoding, tiled voice generation and 64-channel attention, AVX2 paired integer products, fused decoder activation and workspace reuse, rolling decoder windows with shared prefix layers, live synthesis phase reporting, the worker entry point, style reuse, AVX2, AVX-VNNI, AVX-512 CPU kernels, voice projection reuse, decoder window trimming and dispatch, incremental PCM decoding and reporting. Uses Irodori-TTS-v5-Small-MF by Aratako. Includes go-qrcode by Tom White and contributors.\n')
 z.write('vendor/github.com/skip2/go-qrcode/LICENSE','qrcode-LICENSE.txt')
