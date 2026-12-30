"""Prepare Android native assets (Live2D moc3/texture, wake model) without WebView."""
from pathlib import Path
import base64
import gzip
import json

root = Path(__file__).resolve().parent
repo = root.parent
assets = root / 'assets'
live2d = assets / 'live2d'
live2d.mkdir(parents=True, exist_ok=True)

# Wake word model for native WakeDetector
(assets / 'wake-model.json').write_bytes((repo / 'wake-weights.json').read_bytes())

(assets / 'wake-muse.json').write_bytes((root / 'muse' / 'wake-muse.json').read_bytes())

# Unpack compressed Live2D model files from web/model.json
model = json.loads((repo / 'web' / 'model.json').read_text(encoding='utf-8'))
mapping = {
    'Arch Chan Model0.moc3': 'kohaku.moc3',
    'Arch Chan Model0.2048/texture_00.png': 'texture_00.png',
    'Arch Chan Model0.physics3.json': 'physics3.json',
}
for src_name, dst_name in mapping.items():
    raw = gzip.decompress(base64.b64decode(model[src_name]))
    (live2d / dst_name).write_bytes(raw)
print('Prepared native Live2D assets:', [p.name for p in sorted(live2d.iterdir())])
