// Included inside the resident assistant. Keep standby independent of cloud access.
let restoreWake=false,probe=null
// Android owns microphone capture only after the visible assistant releases it.
// Transient interruptions must not revoke the user's background setting.
let micArmed=prefs.echoMicOff!=='yes'&&(!!nativeWake.enabled||hardwareMuted),paused=false,wakePending=0
window.syncAssistantWake=armed=>{
 if(typeof armed==='boolean'){
  micArmed=armed
  try{prefs.echoMicOff=armed?'no':'yes'}catch{}
 }
 window.Kohaku?.wakeSync?.($('hubWake').checked&&micArmed,wakeThreshold)
}
$('allOff').addEventListener('click',()=>window.syncAssistantWake(false))
window.echoMute=muted=>{
 muted=!!muted
 if(hardwareMuted===muted)return
 hardwareMuted=muted
 if(muted){
  muse?.hangup()
  wakePending=0;stopTuning('マイクはオフです');closeCheck()
  stopTurn()
  if(phase!=='off')kill('本体のマイクはオフ')
  else stopReady()
 }else if(!paused&&!document.hidden&&micArmed)prepareMic()
 window.liveDevices();paint()
}
window.addEventListener('kohaku-mute',e=>window.echoMute(e.detail))
let warmFrames=0
function pickUpWake(frame){
 if(!wakePending)return
 if(Date.now()>wakePending||!wakeOK()||hardwareMuted||listen||job){wakePending=0;return}
 if(document.hidden||paused||openingWake||opening||!visible())return
 // On Android the MediaStream can report "live" before the first samples
 // arrive. The wake chime must mean that we can hear the NEXT syllable.
 if(canListen()){
  if(!frame||!node||stream!==readyStream||context?.state!=='running')return
  if(++warmFrames<8||(!frame.some(x=>x!==0)&&warmFrames<42))return
 }
 wakePending=0;showTools(false)
 if(canListen())capture(false,true)
 else replyLine('はーい！ 呼んだ？',3200)
}
window.echoWake=()=>{
 if(!wakeOK()||hardwareMuted||!micArmed)return
 warmFrames=0;wakePending=Date.now()+8000
 unlock()
 if(!canListen()){pickUpWake();return}
 note('マイクを準備中…')
 if(!paused&&!document.hidden)prepareMic().then(()=>{if(wakePending&&!node)attach(false)})
}
window.addEventListener('kohaku-background-wake',window.echoWake)
window.echoBusy=()=>!!(listen||job||probe||tuning||liveTalk()||demo||window.voiceBusy||speaking||preparing||document.querySelector('dialog[open]'))
function showTools(open){
 body.classList.toggle('toolsOpen',open)
 $('moreTools').setAttribute('aria-expanded',String(open))
 if(open){activity();revealRoom()}
 else if($('resident').contains(document.activeElement))$('moreTools').focus({preventScroll:true})
}
$('moreTools').onclick=()=>showTools(true)
$('lessTools').onclick=()=>showTools(false)
$('voiceNext').onclick=()=>pendingReport?openDiary('work'):openBook('alerts')
$('voiceAction').onclick=()=>{
 if(job||listen||standalone){$('hubMic').click();return}
 if(wakeOK()&&(!readyStream||context?.state!=='running')){
  unlock()
  if(!readyStream){prepareMic()}
  return
 }
 if(wakeOK()||!cloudOK())openBook('settings')
 else attach(true)
}
document.addEventListener('keydown',e=>{
 if(!visible()||e.repeat||e.ctrlKey||e.metaKey||e.altKey||e.target.matches('input,select,textarea,[contenteditable]'))return
 if(e.key==='Escape'){
  if(job||listen)stopTurn()
  else showTools(false)
 }else if(e.key.toLowerCase()==='m')showTools(!body.classList.contains('toolsOpen'))
 else if(e.key.toLowerCase()==='s'&&!job&&!listen)openBook('settings')
 else if(e.code==='Space'&&!e.target.closest('button,a')){e.preventDefault();$('hubMic').click()}
})
// Restore the microphone and camera that were active before Android paused the room.
// Never resume a call, an unfinished recording, or a disabled microphone.
let resumeWake=false,resumeCamera=false,cameraResumeTimer=0
window.pauseAssistant=()=>{
 if(paused)return
 paused=true
 muse?.pause()
 clearTimeout(cameraResumeTimer)
 resumeCamera=resumeCamera||!!(inputDevices.cam.pending||inputDevices.cam.stream)
 resumeWake=!!(enabled()&&(readyStream||opening))
 stopTurn();stopTuning();cancelProbe();shutAll()
}
window.resumeAssistant=()=>{
 paused=false
 if((resumeWake||micArmed&&wakeOK())&&enabled()&&!hardwareMuted){
  unlock()
  prepareMic().then(()=>{if(!paused&&!node&&wakeOK())attach(false)})
 }
 // Opening the front camera concurrently with the microphone can delay the
 // latter by over a second on cronos. Defer it through the first utterance.
 if(resumeCamera){
  const later=()=>{
   if(paused||!resumeCamera)return
   if(wakePending||listen||job){cameraResumeTimer=setTimeout(later,500);return}
   resumeCamera=false
   if(!inputDevices.cam.stream&&!inputDevices.cam.pending)device('cam',true)
  }
  clearTimeout(cameraResumeTimer);cameraResumeTimer=setTimeout(later,1200)
 }
 resumeWake=false
 pickUpWake()
}
// Calibration runs the same endpoint and classifier as normal wake detection.
// Samples, levels and scores never leave this page.
let tuning=null,trace=[],margins=[]
const tuneDialog=$('tuneWake')
function drawTuning(){
 const plot=$('tuneGraph'),ctx=plot.getContext('2d'),w=plot.width,h=plot.height
 const cut=Number($('tuneLevel').value),y=n=>h/2-(h-16)*Math.atan(n/6)/Math.PI
 label('tuneValue',cut.toFixed(2))
 ctx.clearRect(0,0,w,h)
 ctx.fillStyle='#655a83'
 for(let i=0;i<trace.length;i++){
  const tall=Math.max(2,Math.min(h*.6,trace[i]*920))
  ctx.fillRect(i*w/150,h-tall,3,tall)
 }
 ctx.fillStyle='#ffcd91'
 ctx.fillRect(0,y(cut)-1,w,3)
 for(const point of margins){
  ctx.fillStyle=point.score>=cut?'#8df5d9':'#ffb8cb'
  ctx.beginPath();ctx.arc(Math.min(w-8,point.at*w/150),y(point.score),8,0,Math.PI*2);ctx.fill()
 }
 if(tuning){
  ctx.fillStyle='#f4eefb';ctx.fillRect(Math.min(w-2,trace.length*w/150),0,2,h)
 }
 if(!tuning&&trace.length){
  const peak=Math.max(...margins.map(p=>p.score))
  label('tuneResult',Number.isFinite(peak)?(peak>=cut?'検知':'未検知')+'　最高スコア '+peak.toFixed(2):'声を検出できませんでした')
 }
}
function stopTuning(result){
 const t=tuning
 if(!t)return
 tuning=null;clearTimeout(t.timer)
 if(t.node){t.node.port.onmessage=null;t.node.port.close();t.node.disconnect()}
 t.source?.disconnect();t.extra?.getTracks().forEach(track=>track.stop())
 $('tuneStart').disabled=$('tuneSave').disabled=false
 if(result){trace=[];margins=[];label('tuneResult',result)}
 drawTuning()
}
$('openTune').onclick=()=>{
 if(job||probe){label('bookStatus','処理が終わってから試してね。');return}
 hideCheck();detach()
 $('tuneLevel').value=wakeThreshold
 trace=[];margins=[];label('tuneResult','通話せずに感度を確認します')
 tuneDialog.showModal();drawTuning()
}
$('tuneLevel').oninput=drawTuning
$('tuneReset').onclick=()=>{$('tuneLevel').value=1;drawTuning()}
$('tuneClose').onclick=()=>tuneDialog.close()
$('tuneSave').onclick=()=>{saveSensitivity(Number($('tuneLevel').value));tuneDialog.close()}
tuneDialog.addEventListener('close',()=>stopTuning())
document.addEventListener('visibilitychange',()=>{if(document.hidden)stopTuning('中断しました')})
$('tuneStart').onclick=async()=>{
 if(tuning)return
 if(hardwareMuted){label('tuneResult','本体上部のボタンでマイクをオンにしてね。');return}
 const t=tuning={}
 trace=[];margins=[];drawTuning()
 $('tuneStart').disabled=$('tuneSave').disabled=true
 label('tuneResult','マイクを準備中')
 try{
  unlock()
  const input=readyStream||(t.extra=await navigator.mediaDevices.getUserMedia({audio:{channelCount:1,echoCancellation:true,noiseSuppression:true,autoGainControl:true},video:false}))
  if(t!==tuning){t.extra?.getTracks().forEach(track=>track.stop());return}
  if(!micModule){
   const url=URL.createObjectURL(new Blob([voiceWorklet],{type:'text/javascript'}))
   micModule=context.audioWorklet.addModule(url).finally(()=>URL.revokeObjectURL(url)).catch(err=>{micModule=null;throw err})
  }
  await micModule
  if(t!==tuning)return
  const endpoint=new Endpoint(false,audio=>{
   const score=keyword.score(audio)
   if(Number.isFinite(score))margins.push({at:trace.length,score})
  })
  t.source=context.createMediaStreamSource(input)
  t.node=new AudioWorkletNode(context,'room-mic',{numberOfInputs:1,numberOfOutputs:0})
  t.node.port.onmessage=e=>{
   if(t!==tuning)return
   trace.push(endpoint.feed(e.data.samples))
   if(trace.length===150){
    const tail=new Float32Array(320)
    for(let i=0;i<32;i++)endpoint.feed(tail)
    stopTuning()
   }else if(trace.length%5===0)drawTuning()
   if(trace.length===50||trace.length===100)label('tuneResult','呼びかけてね　あと'+(3-trace.length/50)+'秒')
  }
  t.timer=setTimeout(()=>{if(t===tuning)stopTuning('音声入力を確認してください')},5500)
  label('tuneResult','呼びかけてね　あと3秒')
  t.source.connect(t.node);t.node.port.postMessage(1)
 }catch{if(t===tuning)stopTuning('マイクの許可と接続を確認してください')}
}
function cancelProbe(){
 probe?.abort()
 probe=null;$('testAssistant').disabled=false
 label('checkReport','')
}
function clearSetup(){
 cancelProbe()
 $('assistantKey').value=''
 $('voiceDetails').open=false
}
function updateSettings(){
 $('eraseWake').hidden=!prefs.wakeVoice
 if(standalone){
  $('apiRow').hidden=$('hubKey').hidden=true
  $('apiCheck').hidden=false
  label('testAssistant','合成音声で認識テスト')
  return
 }
 const local=typeof Kohaku==='undefined'
 const saved=useStored()
 $('apiRow').hidden=!local||keyState!=='empty'
 label('hubKey',saved?(local?'API キーを保存済み':'サーバーのキーを使用') :local?
  (keyState==='empty'?'キーはこの Windows ユーザー用に暗号化して保存します。':'保存キーを開けません。声・API 設定で再設定してください。'):
  'サーバーで API キーを設定し、通話を許可してください。')
 $('apiCheck').hidden=!cloudOK()
}
window.refreshVoiceSetup=()=>{if($('hubBook').open&&page==='settings')updateSettings()}
$('saveAssistantKey').onclick=async()=>{
 if(standalone||keyBusy||typeof Kohaku!=='undefined')return
 const field=$('assistantKey'),key=field.value.trim()
 if(key.length<15){label('hubKey','API キーを入力してください。');field.focus();return}
 keyUpdate(true);$('saveAssistantKey').disabled=true
 try{
  await apiPost('key/save',{key})
  field.value=''
  showKeyState('saved')
 }catch(e){label('hubKey',e.message)}
 finally{keyUpdate(false);$('saveAssistantKey').disabled=false}
}
$('assistantKey').onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)$('saveAssistantKey').click()}
// Check both production endpoints with a bundled synthetic clip and a fixed
// prompt. No microphone access, memory, picture, or local actions.
$('testAssistant').onclick=async()=>{
 if(!canListen()||probe)return
 const own=probe=new AbortController()
 const signal=own.signal
 const report=text=>{if(probe===own)label('checkReport',text)}
 $('testAssistant').disabled=true
 let id,stage='音声の準備'
 const timer=setTimeout(()=>own.abort(),55000)
 try{
  if(standalone){
   stage='音声認識'
   report('端末内で確認中…')
   report(await standalone.selfTest(signal))
   return
  }
  report('テスト音声を準備中…')
  const decoded=await new OfflineAudioContext(1,1,16000).decodeAudioData(decode64(voices.IroA4).buffer)
  stage='キーの読み込み'
  id=await apiPost('register',{saved:true},signal)
  if(!/^[a-f0-9]{48}$/.test(id))throw Error('接続先を確認してください。')
  stage='音声認識'
  report('内蔵音声で認識を確認中…')
  const result=await apiPost('transcribe',{id,pcm:pcmBase64(decoded.getChannelData(0))},signal)
  if(!result.trim())throw Error('テスト音声を認識できませんでした。')
  stage='AI 会話'
  report('音声認識 OK ・ AI 会話を確認中…')
  const answer=JSON.parse(await apiPost('ask',{id,line:'接続テストです。「こんにちは」とだけ答えて。',facts:'',learn:false},signal))
  if(!answer.reply?.trim())throw Error('返事がありません。')
  report('音声認識 OK「'+result.trim().slice(0,28)+'」 ／ AI 会話 OK「'+answer.reply.slice(0,36)+'」')
 }catch(e){
  const message=signal.aborted?stage+'が時間切れです。':e.message.startsWith(stage+'（')?e.message:stage+'で失敗。'+e.message
  report((stage==='AI 会話'?'音声認識 OK ／ ':'')+message)
 }
 finally{
  clearTimeout(timer)
  if(id)forget(id)
  if(probe===own){probe=null;$('testAssistant').disabled=false}
 }
}
