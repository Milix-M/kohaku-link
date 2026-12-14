splice('<button id="talkToggle">','<button id="toDesk">')
put('<section id="dial">','<div id="homeColumn"><section id="dial">')
put('<button id="sensors" hidden>',P('hub.html').read_text()+P('companion.html').read_text()+P('home.html').read_text()+'</div>'+P('inputs.html').read_text()+'<button id="sensors" hidden>')
put('使いたい機能を一つずつオンにしてください。こはくは映像と手拍子の音をPC内で判定し、保存・送信しません。','起動時にカメラとマイクをオンにします。カメラの映像は PC 内で動きを検知します。「この写真を送信」を選ぶと、その1枚を OpenAI に送ります。画面右上で個別に停止できます。')
put("function deviceStatus(){","function deviceStatus(){\n window.liveDevices?.()")
put("async function device(key){","async function device(key,auto=false){")
put("const epoch=dev.epoch={}","dev.failed=false;const epoch=dev.epoch={}")
put("dev.epoch={};dev.pending=false","dev.failed=false;dev.epoch={};dev.pending=false")
put("if(!$('devicePanel').open)roomLine(note)","dev.failed=true;deviceStatus();if(!auto&&!$('devicePanel').open)roomLine(note)")
put("  unlock()\n  const stream=await navigator.mediaDevices.getUserMedia(cam?", "  if(!cam)unlock()\n  const stream=await navigator.mediaDevices.getUserMedia(cam?")
put("get('join').textContent='リアルタイム会話'","get('join').textContent='リアルタイム通話'")
put("showMain();enterRoom();$('talkToggle').click()","showMain();enterRoom();$('quickKey').focus()")
put("if(!cam&&window.voiceBusy)return", "if(!cam&&window.voiceArmed)return")
import base64
put('context??=new AudioContext()','context??=new AudioContext({sampleRate:48000})')
rn=P('package/dist/rnnoise/workletProcessor.js').read_text().split('//# sourceMappingURL')[0]
assert rn.count('this.destroyed&&this.destroy()')==1
rn=rn.replace('this.destroyed&&this.destroy()', 'this.destroyed?this.destroy():this.port.postMessage("ready")')
put('const voiceWorklet=', 'const rnCode='+json.dumps(rn).replace('</','<\\/')+';\nconst rnBin="'+base64.b64encode(P('package/dist/rnnoise.wasm').read_bytes()).decode()+'";\nconst voiceWorklet=')
