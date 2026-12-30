"""Package the pinned int4 models and browser modules inside the Android APK."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import tempfile
from urllib.request import urlopen

HERE = Path(__file__).resolve().parent
ASSETS = HERE.parent / 'assets' / 'chibi'
CACHE = Path(os.environ.get('CHIBI_CACHE', HERE / '.cache')).expanduser()
RUNTIME = 'https://registry.npmjs.org/chibi-runtime/-/chibi-runtime-0.6.0.tgz'
RUNTIME_SHA = 'abade9baa90cd4772739241ca1688242c22e5690854eeb1c7c07d450c65b68d8'
MODULES = ('asr.mjs', 'tts.mjs', 'yomi.mjs', 'load.mjs', 'catalog.mjs',
           'fetch.mjs', 'frontend.js', 'layer1.mjs')
FAMILIES = ('asr', 'tts', 'yomi')


def obtain(path, url, size, sha, offline):
    def verify(file):
        if file.stat().st_size != size or hashlib.sha256(file.read_bytes()).hexdigest() != sha:
            raise SystemExit(f'Chibi size or SHA-256 mismatch: {path}')

    if path.exists():
        verify(path)
    elif offline:
        raise SystemExit(f'Missing offline Chibi asset: {path}')
    else:
        path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
            part = Path(tmp) / 'download'
            print(f'Fetching {path.name}', flush=True)
            with urlopen(url, timeout=90) as response:
                part.write_bytes(response.read(size + 1))
            verify(part)
            part.replace(path)
    return path


# Extra speaker checkpoints share the original Japanese reader and phone vocabulary.
VOICES = (
    ("mimi", "imaminet/chibi-tts-mimi", "b1e044ef20c54fafe30ed4f602a9000247dd7d33",
     "chibi-tts-mimi-int4.gguf", 3101600, "72d1b2d29a1672184546a10319125dc4b781ae5e40202c46e72aa3e1fdbc11d6"),
    ("shitora", "pipolll/chibi-tts-shitora", "9a7f2e890ed236de2a832d7aa3c6ae389b14da1e",
     "chibi-runtime/chibi-tts-shitora-int4.gguf", 3101632, "3d9493dfc87c1a4332067b15a2009df1fa77fa51853cbee4092a951dacc61540"),
    ("maid", "uezo/maid-k2-3481-chibi-tts", "2292b1cd5ee37b0d00de0b29c5b33f7c34a52d25",
     "chibi-runtime/chibi-tts-int4.gguf", 3098592, "ca238cebe5d203a65f26cfaffb7460400152d6a7fb2eb023f0fe1c62075713e0"),
)


def stage(root, offline):
    archive = obtain(CACHE / 'runtime.tgz', RUNTIME, 814272, RUNTIME_SHA, offline)
    # Only files used by speech. Leave out LLMs, training data and type declarations.
    files = ['js/' + module for module in MODULES]
    for family in FAMILIES:
        for variant in ('simd', 'relaxed'):
            base = f'dist/{family}/web/{variant}/chibi_{family}'
            files.extend([base + '.js', base + '_bg.wasm'])
    with tarfile.open(archive, 'r:gz') as tgz:
        for name in files + ['LICENSE']:
            dest = root / ('LICENSE.txt' if name == 'LICENSE' else name)
            dest.parent.mkdir(parents=True, exist_ok=True)
            with tgz.extractfile('package/' + name) as stream:
                dest.write_bytes(stream.read())

    # The runtime archive pins the model repos, revisions, sizes and checksums.
    source = (root / 'js/catalog.mjs').read_text(encoding='utf-8')
    entries = json.loads(source.split('export default ', 1)[1].strip().rstrip(';'))['models']
    by_name = {entry['name']: entry for entry in entries}
    notices = ['chibi-runtime 0.6.0', 'Copyright 2026 Sakasegawa',
               'https://github.com/simulacra-inc/chibi-runtime', RUNTIME,
               '', 'Runtime, model files and dictionary under Apache-2.0 (see LICENSE.txt).']
    for family in FAMILIES:
        entry = by_name['chibi-' + family]
        repo = 'https://huggingface.co/' + entry['repository']
        revision = entry['revision']
        notices.extend(['', repo + '/tree/' + revision])
        for kind in (('int4', 'words') if family == 'yomi' else ('int4',)):
            file = next(f for f in entry['files'] if f['type'] == kind)
            url = repo + '/resolve/' + revision + '/' + file['file']
            rel = Path('models') / entry['name'] / file['file']
            src = obtain(CACHE / rel, url, file['size'], file['sha256'], offline)
            (root / rel).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, root / rel)
            notices.append(file['file'] + '  SHA-256 ' + file['sha256'])
    for key, repo, rev, filename, size, digest in VOICES:
        url = f'https://huggingface.co/{repo}/resolve/{rev}/'
        model = obtain(CACHE / (key + '.gguf'), url + filename, size, digest, offline)
        shutil.copyfile(model, root / model.name)
        notices.extend(['', f'{key}.gguf — {repo} (Apache-2.0)', url + filename, 'SHA-256 ' + digest])
        if key == 'maid':
            notice = obtain(CACHE / 'maidNOTICE', url + 'NOTICE', 2263,
                            'faa38cea7359422f9bafd0509020a09ddfc5954ce08ebed1f5e5b01b908258fc', offline)
            notices.append(notice.read_text(encoding='utf-8'))
    (root / 'NOTICE.txt').write_text('\n'.join(notices) + '\n', encoding='utf-8')
    shutil.copyfile(HERE / 'worker.mjs', root / 'worker.mjs')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--offline', action='store_true', help='Use only previously cached files')
    args = parser.parse_args()
    # Keep temporary downloads outside of the Android assets tree.
    with tempfile.TemporaryDirectory(dir=HERE) as tmp:
        ready = Path(tmp) / 'chibi'
        stage(ready, args.offline)
        if ASSETS.exists():
            shutil.rmtree(ASSETS)
        ready.rename(ASSETS)
