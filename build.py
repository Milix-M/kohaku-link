from pathlib import Path as P
import json,gzip,re,base64
import unicodedata
sounds=json.loads(P("sounds.json").read_text())
instant={re.sub(r'[!。?]+$','',unicodedata.normalize('NFKC',name)):data for name,data in sounds.items()}
s=P('web/room.html').read_text()
core=P('web/live2dcubismcore.min.js')
if not core.is_file():
 raise SystemExit('Place live2dcubismcore.min.js from Cubism SDK for Web in web/ before building. See README.md.')
def put(a,b):
 global s
 assert s.count(a)==1,(a[:44],s.count(a))
 s=s.replace(a,b)
for family in ['outfit','zenmarugothic']:
 font=P('web/fonts',family+'.woff2').read_bytes()
 put('@@'+family+'@@',base64.b64encode(font).decode())
put('@@facefinder@@',base64.b64encode(P('web/facefinder').read_bytes()).decode())
put('@@picoLicense@@',json.dumps(P('licenses/pico-LICENSE.txt').read_text()))
for phase in ['day','sunset','night']:
 put('@@'+phase+'.webp@@',base64.b64encode(P('web/room',phase+'.webp').read_bytes()).decode())
for name in ['proximity.js','weather.js','avatar.js', 'talk.html', 'bar.html', 'web/pixi.min.js', 'web/live2dcubismcore.min.js', 'web/cubism4.min.js', 'web/credits.json', 'web/voice-clips.json', 'web/model.json', 'web/room-clips.json', 'web/more-room-clips.json']:
 put("@@"+name+"@@",P(name).read_text())
put('</style>',P('talk.css').read_text()+P('hub.css').read_text()+P('companion.css').read_text()+P('voice-home.css').read_text()+P('room2.css').read_text()+'</style>')
put('</script><!-- Go runtime','\n;(()=>{\nconst instant='+json.dumps(instant)+';\nconst voiceWorklet='+json.dumps(P('mic.js').read_text())+';\n'+'const wakeWeights='+P('wake-weights.json').read_text().strip()+';\n'+P('wake.js').read_text()+'\n'+P('progress.js').read_text()+'\n'+P('avatar-call.js').read_text()+'\n'+P('talk.js').read_text()+'\n'+P('hub-core.js').read_text()+'\n'+P('companion-core.js').read_text()+'\n'+P('personal.js').read_text()+'\n'+P('archive.js').read_text()+'\n'+P('hub.js').read_text().replace('// COMPANION',P('companion.js').read_text().replace('// MEMORY_UI',P('memory-ui.js').read_text())).replace('// VOICE_HOME',P('voice-home.js').read_text())+'\n})();\n</script><!-- Go runtime')
exec(P("addon.py").read_text())
exec(P('host.py').read_text())
put('    if(stable>=2){','    if(stable>=2){\n     window.hubMotion?.(pointer.x)')
put("lastHello=now;cue('hello')","lastHello=now;if(!window.hubReturnToRoom?.())cue('hello')")
for term in ['KohakuDot','chatgpt.com','dotmail','dotLaunch','dotPanel','getDisplayMedia','popDot','roomDot','作業報告','dotNav','報告ファイル','dot に','dot と','/handoff','/report','dotの記憶']:
 assert term not in s,term
P('talk.html.built').write_text(s)
P('talk.gz').write_bytes(gzip.compress(s.encode(),mtime=0))
