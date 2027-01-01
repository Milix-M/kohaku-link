"""Pinned Android Muse extension for the existing javac/d8 pipeline. No SDK tokens at build time."""
from pathlib import Path
import hashlib
import os
import subprocess
import sys
import urllib.request
import zipfile
import tempfile
import concurrent.futures

here=Path(__file__).resolve().parent
cache=Path(os.environ.get('KOHAKU_MUSE_CACHE',here/'.build')).resolve()
cache.mkdir(parents=True,exist_ok=True)
android=Path(os.environ['ANDROID_PLATFORM'])/'android.jar'
lock=(here/'deps.lock').read_text().splitlines()

def obtain(entry):
    kind,coord,digest=entry.split()
    if kind=='wake':
        url=coord
        dest=cache/(digest+'-'+Path(url).name)
    else:
        group,name,version=coord.split(':')
        ext='aar' if kind=='aar' else 'jar'
        dest=cache/f'{name}-{version}.{ext}'
        if group.startswith('com.github.nuitsjp'):
            base='https://jitpack.io'
        else:
            base='https://dl.google.com/dl/android/maven2' if kind=='dex' else 'https://repo.maven.apache.org/maven2'
        url=f'{base}/{group.replace(".","/")}/{name}/{version}/{dest.name}'
    if not dest.exists():
        with urllib.request.urlopen(url,timeout=100) as res:
            data=res.read()
        if hashlib.sha256(data).hexdigest()!=digest:
            raise ValueError(f'Unexpected SHA256: {dest.name}')
        dest.write_bytes(data)
    if hashlib.sha256(dest.read_bytes()).hexdigest()!=digest:
        raise ValueError(f'Check the cached file {dest}')
    if kind=='aar':
        with zipfile.ZipFile(dest) as z:
            jar=dest.with_suffix('.jar')
            jar.write_bytes(z.read('classes.jar'))
            return kind,jar
    return kind,dest

def run(*args):
    subprocess.run([str(x) for x in args],check=True)

def test_app(libs):
    # The host JVM needs a working org.json ahead of the SDK's stub classes.
    # Only use locked runtime dependencies and the app we just compiled.
    _,json_jar=obtain((here.parent/'tests'/'json.lock').read_text())
    cp=os.pathsep.join(map(str,[json_jar,Path('classes'),cache/'kohaku-muse.jar',*libs,android]))
    suites=['MuseSkillsTest','VoiceLifecycleTest','KohakuPolicyTest','FamilyWakeTest','HomeLayoutTest']
    with tempfile.TemporaryDirectory() as out:
        run('javac','-encoding','UTF-8','-cp',cp,'-d',out,
            *(here.parent/'tests'/(name+'.java') for name in suites))
        for name in suites:
            run('java','-ea','-cp',out+os.pathsep+cp,'jp.kohaku.roomlink.'+name)

def compile_code(libs,tools):
    cp=os.pathsep.join(map(str,[android,Path('classes'),*libs]))
    compiler=tools+[x for x in libs if x.name.startswith(('kotlin-stdlib','annotations-'))]
    jar=cache/'kohaku-muse.jar'
    kt_dir=here.parent/'kotlin'
    sources=sorted(here.glob('*.kt'))+(sorted(kt_dir.glob('*.kt')) if kt_dir.is_dir() else [])
    run('java','-Xmx1g','-cp',os.pathsep.join(map(str,compiler)),
        'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17',
        '-cp',cp,'-d',jar,*sources)
    return jar

def dex_files(libs):
    # Library dex files are independent of the UI, signing key and local credentials.
    repo=cache/('dex-'+hashlib.sha256((str(android)+'\n'.join(lock)).encode()).hexdigest()[:20])
    if not (repo/'classes.dex').exists():
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            run(*d8,'--release','--min-api','28','--lib',android,'--output',tmp,*libs)
            os.rename(tmp,repo)
    return sorted(repo.glob('classes*.dex'))

def pack(libs,deps):
    with zipfile.ZipFile('base.apk','a',compression=zipfile.ZIP_DEFLATED) as z:
        for index,path in enumerate(dex_files(libs),2):
            z.write(path,f'classes{index}.dex')
        for kind,path in deps:
            if kind=='wake':
                name=path.name.split('-',1)[1]
                if not name.endswith('.onnx'):name='onnxruntime-'+name
                z.write(path,'assets/wake/'+name)
            if kind!='aar':continue
            with zipfile.ZipFile(path.with_suffix('.aar')) as aar:
                for item in aar.namelist():
                    if item.endswith('/'):continue
                    if item.startswith('assets/'):z.writestr(item,aar.read(item))
                    if item.startswith(('jni/armeabi-v7a/', 'jni/arm64-v8a/')):z.writestr('lib/'+item[4:],aar.read(item))
        z.write(here/'LICENSES.txt','assets/muse-gadget-android/LICENSES.txt')
        for lib in libs:
            with zipfile.ZipFile(lib) as archive:
                for item in archive.namelist():
                    if item.endswith('/'):continue
                    if item.startswith(('META-INF/services/kotlinx.', 'okhttp3/internal/publicsuffix/')):
                        z.writestr(item,archive.read(item))
                    if item=='META-INF/LICENSE.md':
                        z.writestr('assets/muse-gadget-android/'+lib.stem+'-LICENSE.md',archive.read(item))

if __name__=='__main__':
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
        deps=list(pool.map(obtain,lock))
    libs=[p for kind,p in deps if kind in ('run','aar')]
    d8=['java','-Xmx2g','-cp',next(p for kind,p in deps if kind=='dex'),'com.android.tools.r8.D8']
    if sys.argv[1]=='deps':
        print([p.name for p in dex_files(libs)])
    elif sys.argv[1]=='dex':
        app=compile_code(libs,[p for kind,p in deps if kind=='tool'])
        run(*d8,'--min-api','28','--lib',android,*[v for lib in libs for v in ('--classpath',lib)],
            '--output','dex',*Path('classes/jp/kohaku/roomlink').glob('*.class'),app)
    elif sys.argv[1]=='pack':pack(libs,deps)
    elif sys.argv[1]=='test':test_app(libs)
    else:raise ValueError('Unexpected build phase')
