from pathlib import Path as P
import base64, io, tarfile, zipfile
dest=P('dist')
winlink=P('link-guide.txt').read_text().split('■ 必要なもの')[1].split('＝＝＝＝')[0]
winlink=winlink.replace('Kohaku-Link.', 'Kohaku-Link-2.0.0.').replace('PC で合成する文章を入力','サーバーで合成する文章を入力')
desk=P('docs/windows-guide.txt').read_text().replace('こはく Smooth','こはく Link 2.0.0').replace('Kohaku-Smooth.exe','Kohaku-Link-2.0.0.exe').replace('字幕が先に表示されます。','字幕の初期設定は「合成完了後」です。')
desk=desk.replace("再生を予約するまでの秒数","再生予約と合成完了までの秒数")
desk=desk.replace('高速（2ステップ）','高速（2ステップ・推奨）').replace('最速（1ステップ）','最速（1ステップ・音質低下）')
winlink=winlink.replace('最速（1ステップ）','高速（2ステップ・推奨）')
P('guide.txt').write_text(P('update-guide.txt').read_text()+'\n\n'+P('linux/WAN.txt').read_text()+'\n\n'+P('linux/README.txt').read_text()+'\n\n■ Windows を Android の接続先にする場合\n'+winlink+'\n＝＝＝＝ Windows 単体で使う場合 ＝＝＝＝\n'+desk)
exec(P('pack.py').read_text())
with zipfile.ZipFile(dest/'Kohaku-Link-2.0.0.apk') as apk:
    mobile=apk.read('assets/room.html')
    assert b'KOH2' in apk.read('assets/pair.html') and apk.read('assets/pair.html')==P('android/assets/pair.html').read_bytes()
    assert mobile==P('android/assets/room.html').read_bytes()
    assert b'id="rotation"' in mobile
    for page in (mobile,P('talk.html.built').read_bytes()):
        assert all(key not in page for key in (b'id="toDesk"',b'id="clapSwitch"',b'id="shareDiary"',b'id="syncNow"'))
        assert base64.b64encode(P('web/facefinder').read_bytes()) in page
        assert b'function watchApproach(' in page and b'.room.nearby #dimmer' in page and b'2013 Nenad Markus' in page
        assert b'const roomWeather=' in page and b'forecast_days:3' in page and b'id="outlook"' in page
        assert page.count(b'data:font/woff2;base64,')>=2
        assert b'id="liveInputs"' not in page and b'id="localState"' not in page
        assert b'id="hubTrain"' not in page and b'id="enroll"' not in page
        assert b'const wakeWeights=' + P('wake-weights.json').read_bytes().strip() in page
        assert b'id="voiceHome"' in page and b'id="testAssistant"' in page and b'window.resumeAssistant=' in page
        assert b'// VOICE_HOME' not in page and b'"IroA4"' in page
        assert b'id="camSwitch"' in page and b'id="micSwitch"' in page
        assert b'id="storyHome"' in page and b'personalMemory(' in page and b'archiveCodec(' in page
        for phase in ['day','sunset','night']:
            assert base64.b64encode(P('web/room',phase+'.webp').read_bytes()) in page
        assert b'id="diary"' in page and b'companionJournal(' in page and b'id="cameraAsk"' in page
        assert b'id="resident"' in page and b'hubStore(' in page and b"post('transcribe'" in page and b"post('ask'" in page
        assert b'next_gesture' in page and b'avatarVersion:2' in page and b'id="poseDemo"' in page and b'id="motionStyle"' in page
        assert b'move_live2d' in page and b'id="aiMotion"' in page and b'livePose.mix(' in page
        assert b'id="replyProgress"' in page and b'function readSpeechFrames' in page and b'id="captionMode"' in page and b'function updateSubtitles' in page
archive=dest/'Kohaku-Server-2.0.0-linux-x86_64.tar.gz'
files={n:P('linux',n).read_bytes() for n in ('README.txt','kohaku-link.service','WAN.txt','kohaku-wan.service','Caddyfile.example','openapi.yaml')}
files['kohaku-server']=P('linux/dist/kohaku-server').read_bytes()
with zipfile.ZipFile('linux/engine.zip') as z:
    for n in z.namelist():
        if n.endswith(('.txt','.md')) or n.startswith('LICENSE-'):
            files['licenses/'+n]=z.read(n)
with tarfile.open(archive,'w:gz') as t:
    for name,data in files.items():
        info=tarfile.TarInfo('kohaku-server-2.0.0/'+name)
        info.mode=0o755 if name=='kohaku-server' else 0o644
        info.size=len(data)
        t.addfile(info,io.BytesIO(data))
with tarfile.open(archive) as t:
    for member in t:
        name=member.name.split('/',1)[1]
        assert files[name]==t.extractfile(member).read()
        if name=='kohaku-server': assert member.mode==0o755
print(archive,archive.stat().st_size)

for name in ['WAN.txt','openapi.yaml']:
    (dest/('Kohaku-Server-2.0.0-'+name)).write_bytes(files[name])
