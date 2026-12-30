let mode='direct',silence=60000
let phase='off',micStream,micModule,micNode,micSource,generation=0,micTicket=0,detector=null
let lease='',heartbeat=0,live=true,call=null,epoch=0,delayUntil=0,trial=0
const warn=msg=>{ $('voiceIssue').textContent=msg;if(!panelTalk.open)homeNote(msg) }
const panelTalk=$('hands')
let nativeWake={}
try{nativeWake=JSON.parse(window.Kohaku?.wakeSettings?.()||'{}')}catch{}
let hardwareMuted=!!nativeWake.muted,wakeThreshold=1
const wakeDetected=audio=>keyword.matches(audio,wakeThreshold)
function setSensitivity(value){
 if(typeof value==='number'){
  wakeThreshold=keyword.threshold(value)
  value=({1:'normal',6:'careful','-1':'sensitive'})[wakeThreshold]||'custom'
 }else{
  if(!['normal','careful','sensitive'].includes(value))value='normal'
  wakeThreshold=keyword.threshold(value)
 }
 $('accuracy').value=$('hubAccuracy').value=value
}
setSensitivity(prefs.wakeSensitivity==='custom'?Number(prefs.wakeThreshold):prefs.wakeSensitivity)
function saveSensitivity(value){
 setSensitivity(value)
 try{prefs.wakeThreshold=String(wakeThreshold);prefs.wakeSensitivity=$('hubAccuracy').value}catch{}
 window.syncAssistantWake?.()
}
for(const id of ['accuracy','hubAccuracy'])$(id).onchange=()=>{
 saveSensitivity($(id).value)
}
// The visible state and Android audio focus follow a turn, not the open mic.
let lastSignal='',lastDuck=false
function signalVoice(state){
 const active=!!state&&state!=='muted'
 if(active!==lastDuck){lastDuck=active;window.echoDuck?.(active)}
 const current=$('voiceEdge').checked?state:''
 if(lastSignal!==current){lastSignal=current;$('voiceFrame').className=current}
}
function voiceTone(freq=660,at=0,level=.14){
 if(!context||context.state!=='running')return
 const o=context.createOscillator(),g=context.createGain(),t=context.currentTime+at
 o.frequency.value=freq;g.gain.setValueAtTime(.0001,t);g.gain.exponentialRampToValueAtTime(level,t+.01);g.gain.exponentialRampToValueAtTime(.0001,t+.20)
 o.connect(g).connect(context.destination);o.start(t);o.stop(t+.21)
}
function voiceCue(kind){
 if(!$('voiceCues').checked||!sound||inQuiet()||document.hidden)return
 if(kind==='ready')voiceTone(700,0,.10)
 if(kind==='sent')voiceTone(980,0,.06)
 if(kind==='end'){voiceTone(580,0,.06);voiceTone(410,.09,.06)}
}
// Keep a rolling, in-memory log. Realtime input transcripts arrive asynchronously.
const captionLog=[]
function recordCaption(role,text,key=''){
 if(!text&&!key)return
 let row=key&&captionLog.find(x=>x.key===key)
 if(!row){
  row={key,role};captionLog.push(row)
  if(captionLog.length>100)captionLog.shift()
 }
 row.text=String(text||'').slice(-12000)
 if($('captionBook').open)renderCaptions()
}
function renderCaptions(latest=false){
 const list=$('captionRows'),position=list.scrollTop
 latest=latest||position+list.clientHeight>=list.scrollHeight-20
 list.replaceChildren()
 for(const entry of captionLog){
  if(!entry.text)continue
  const item=document.createElement('p'),who=document.createElement('b')
  who.textContent=entry.role==='user'?'あなた':'こはく'
  item.className=entry.role;item.append(who,document.createTextNode(entry.text));list.append(item)
 }
 if(!list.children.length)list.textContent='まだ字幕がありません'
 list.scrollTop=latest?list.scrollHeight:position
}
function openCaptions(){$('captionBook').showModal();renderCaptions(true)}
$('reviewCall').onclick=$('reviewHub').onclick=openCaptions
$('captionClose').onclick=()=>$('captionBook').close()
$('captionLatest').onclick=()=>renderCaptions(true)
$('captionClear').onclick=()=>{captionLog.length=0;renderCaptions()}
function sessionDuration(minutes){return Number(minutes)===60?3600000:1800000}
function remainingCall(now,c,silenceMs){
 return Math.min(c.duration-(now-c.started),silenceMs-(now-c.last))
}
const liveTalk=()=>phase==='live'||phase==='joining'
const armed=()=>phase==='waiting'||liveTalk()||phase==='test'
function setPhase(p,txt){
 const ending=liveTalk()&&!['live','joining'].includes(p)
 endDemo();phase=p
 if(ending)voiceCue('end')
 signalVoice(p==='joining'?'thinking':p==='live'?'listening':'')
 if(p!=='live')clearProgress(call)
 document.body.classList.toggle('ready',phase==='off')
 document.body.classList.toggle('callActive',liveTalk()||p==='test')
 $('callHome').hidden=phase!=='off'
 window.voiceArmed=phase!=='off'
 window.voiceBusy=['preparing','joining','live','test'].includes(p)
 window.voiceCall=p==='live'
 $('voiceBar').hidden=!armed()&&phase!=='preparing'
 $('voiceBar').classList.toggle('onair',p==='live')
 $('voiceLabel').textContent=txt||''
 $('where').textContent=p==='joining'?'一時保持中・接続後に送信':p==='live'?'OpenAI に送信中':'マイク使用中・PC内'
 $('voiceBar').classList.remove('muted')
 $('startNow').hidden=p!=='waiting'
 $('startNow').textContent=live?'今すぐ話す':'返事を試す'
 $('noiseNow').hidden=p!=='live'
 $('micToggle').hidden=p!=='live'
 $('reviewCall').hidden=p!=='live'
 $('cutCall').hidden=true
 $('micToggle').textContent='ミュート';$('micToggle').setAttribute('aria-pressed','false')
 $('hangVoice').hidden=!liveTalk()||mode!=='wake'
 $('talkToggle').querySelector('span').textContent='通話設定'
 $('arm').disabled=p!=='off'
 for(const b of $('modeTabs').children)b.disabled=p!=='off'
 $('offVoice').textContent=p==='waiting'?'停止':'終了'
 if(!liveTalk())meter(0)
 showIro();deviceStatus()
}
function chooseMode(m){
 mode=m;live=m!=='practice'
 $('inputCaptions').checked=false
 for(const child of $('modeTabs').children)child.setAttribute('aria-pressed',String(child.id===m+'Mode'))
 panelTalk.querySelector('.practice').hidden=m==='direct'
 $('realBox').hidden=!live
 $('modeHint').textContent=m==='direct'?'声の登録は不要です。返事の途中でも話しかけられます。':m==='wake'?'「ねえ、こはく」と呼んで会話を始めます。待機中の呼びかけ判定はPC内で行います。':'API キー不要。「ねぇ、こはく」と呼ぶと、内蔵音声で返事をします。'
 $('noticeLive').textContent=(m==='direct'?'開始後':'呼びかけ検出後または手動開始後')+'の音声は、周囲の音を含めて OpenAI に送信されます。接続準備中の音も最大8秒分送ります。API の従量課金と音声送信を確認しました。'
 $('arm').textContent=m==='direct'?'通話を開始':live?'呼びかけを待つ':'テストを開始'
 $('footTalk').textContent=live?'最長60分。キーはこのPCのWindowsユーザーごとに保存できます。':'呼びかけの音声を外部に送りません。'
 $('acceptTalk').checked=false
 if(!live)$('access').value=''
 warn('');setPhase('off')
}
for(const m of ['direct','wake','practice'])$(m+'Mode').onclick=()=>chooseMode(m)
const pace=()=>panelTalk.querySelector('[name=pace]:checked').value
const paceHints={fast:'短い間で返事を始めます。気軽なおしゃべり向けです。',natural:'話の内容から、まだ続きがありそうかを判断して待ちます。',relaxed:'言葉を選びながら、少し間を置いて話すときに。'}
for(const r of panelTalk.querySelectorAll('[name=pace]'))r.onchange=()=>{$('paceHelp').textContent=paceHints[pace()]}
function releaseMic(){
 micTicket++
 detector=null
 if(micNode){micNode.port.onmessage=null;micNode.port.close();micNode.disconnect();micNode=null}
 micSource?.disconnect();micSource=null
 micStream?.getTracks().forEach(t=>t.stop());micStream=null
}
function monitor(on){
 generation++
 detector=on?new Endpoint(false,segment):null
 micNode?.port.postMessage(on?generation:0)
}
async function openMic(){
 if(hardwareMuted)throw Error('本体上部のボタンでマイクをオンにしてね。')
 const ticket=++micTicket
 unlock()
 if(!context?.audioWorklet||!navigator.mediaDevices?.getUserMedia)throw Error('PC版の Chrome または Edge で開いてください。')
 if(!micModule){
  const url=URL.createObjectURL(new Blob([voiceWorklet],{type:'text/javascript'}))
  micModule=context.audioWorklet.addModule(url).finally(()=>URL.revokeObjectURL(url)).catch(err=>{micModule=null;throw err})
 }
 await Promise.all([micModule,loadRN()])
 if(ticket!==micTicket)return false
 const s=await prepareMic()
 if(ticket!==micTicket)return false
 if(!s)throw Error('マイクの許可と接続を確認し、「お部屋の設定」で会話用マイクをオンにしてください。')
 readyStream=null
 micStream=s
 micStream.getAudioTracks()[0].onended=()=>{if(ticket===micTicket)fail('マイクが切れました。接続を確認してください。')}
 micNode=new AudioWorkletNode(context,'room-mic',{numberOfInputs:1,numberOfOutputs:0})
 micSource=context.createMediaStreamSource(s);micSource.connect(micNode)
 let wasBlocked=false
 micNode.port.onmessage=e=>{
  if(!detector||e.data.id!==generation)return
  if(performance.now()<delayUntil)return
  if(speaking||preparing||(phase==='waiting'&&document.querySelector('dialog[open]'))){
   detector.reset();wasBlocked=true;return
  }
  if(wasBlocked){delayUntil=performance.now()+280;wasBlocked=false;return}
  detector.feed(e.data.samples)
 }
 return true
}
function segment(audio){
 if(phase==='waiting'&&wakeDetected(audio))beginCall()
}
$('talkToggle').onclick=()=>{
 if(armed()){kill('呼びかけ待ちを停止しました。');return}
 chooseMode('direct')
 $('access').value=$('quickKey').value
 $('quickKey').value='';$('quickAccept').checked=false
 panelTalk.showModal()
}
$('handsX').onclick=()=>panelTalk.close()
panelTalk.addEventListener('close',()=>{
 if(phase==='off'&&mode==='direct')$('quickKey').value=$('access').value
 $('access').value='';$('acceptTalk').checked=false
 if(phase==='preparing')kill()
})
function assistantFailure(path,res){
 const speech=path==='transcribe'
 const stage=speech?'音声認識':'AI 会話'
 const code=res.status
 const label=res.headers.get('X-Kohaku-Error')
 const reason={
  network:'サーバーから OpenAI に接続できません。',
  timeout:'OpenAI の応答が時間切れになりました。',
  invalid:'OpenAI の応答を読み取れませんでした。',
  answer:'返事の形式を読み取れませんでした。',
  incomplete:'返事が途中で終了しました。',
  refusal:'この依頼には回答できません。',
  empty:speech?'音声を聞き取れませんでした。':'有効な返事を取得できませんでした。'
 }
 const detail={
  400:'送信内容を確認してください。',
  401:'認証に失敗しました。キーと接続先を確認してください。',
  403:label==='upstream'?(speech?'OpenAI の音声認識の権限を確認してください。':'OpenAI の Responses API の権限を確認してください。'):'接続先の通話許可を確認してください。',
  404:label==='upstream'?'モデルの利用権限を確認してください。':'接続先を更新してください。',
  410:'接続期限が切れました。もう一度呼んでください。',
  413:'送信内容が大きすぎます。',
  422:speech?'もう一度話してください。':'返事を取得できませんでした。',
  429:'混雑または利用上限です。利用状況を確認してください。',
  502:label==='upstream'?'OpenAI 側でエラーが発生しました。':'接続先のサーバーを確認してください。',
  503:'こはくサーバーに接続できません。',
  504:'応答が時間切れになりました。'
 }
 const message=Object.hasOwn(reason,label)?reason[label]:detail[code]||'処理に失敗しました。'
 return Error(stage+'（'+code+'）'+message)
}
async function apiPost(path,body,signal){
 const res=await fetch('/'+path,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body),signal,keepalive:path==='forget',redirect:'error',cache:'no-store'})
 if(!res.ok){
  if(path==='ask'||path==='transcribe')throw assistantFailure(path,res)
  const errors={507:'暗号化して保存できません。保存のチェックを外すと今回のみ使用できます。',409:'保存されたキーを読み込めません。保存状態を確認してください。',401:'APIキーが無効です。キーをご確認ください。',403:'APIへのアクセスが許可されていません。',410:'接続用キーの保持期限が切れました。再設定してください。',429:'APIの利用上限または残高を確認してください。',400:'接続設定を確認してください。',404:'Realtime モデルの利用権限を確認してください。'}
  throw Error(errors[res.status]||'OpenAI に接続できません。ネットワークを確認してください。')
 }
 return res.text()
}
function forget(id){if(id)apiPost('forget',{id}).catch(()=>{})}
function kill(msg){
 endDemo()
 epoch++;trial++;clearInterval(heartbeat);forget(lease);lease=''
 const running=window.voiceBusy
 stopReady();releaseMic();disposeCall()
 $('quickKey').value='';$('quickAccept').checked=false
 clearTimeout(captionTimer);$('subtitle').hidden=true
 homeNote(msg)
 if(running)stop()
 $('access').value='';$('acceptTalk').checked=false
 setPhase('off')

}
window.killTalk=kill
function fail(msg){
 kill()
 if(panelTalk.open){warn(msg)}
 else homeNote(msg)
}
$('offVoice').onclick=()=>kill(mode==='direct'?'通話を終了しました。':'呼びかけ待ちを停止しました。')
$('arm').onclick=async()=>{
 if(phase!=='off')return
 if(live&&isIro()&&iroState!=='ready'){showIro();return}
 const now=++epoch
 const key=$('access').value.trim()
 if(keyBusy)return
 if(live&&((!useStored()&&key.length<15)||!$('acceptTalk').checked)){warn('APIキーを入力し、音声の送信と料金の確認にチェックしてください。');return}
 warn('');stop()
 setPhase('preparing','マイクを準備中');$('access').value=''
 try{
  if(!await openMic())return
  if(live){
   const keep=$('panelRemember').checked&&!useStored()
   const id=await apiPost('register',{key,saved:useStored(),keep})
   if(keep)showKeyState('saved')
   if(now!==epoch){forget(id);return}
   lease=id
   heartbeat=setInterval(()=>apiPost('refresh',{id}).catch(()=>{if(lease===id)fail('待機を停止しました。アプリを開き直してください。')}),30000)
  }
  if(now!==epoch)return
  panelTalk.close()
  silence=Number($('pauseAfter').value)*1000
  if(mode==='direct'){
   setPhase('waiting')
   beginCall()
  }else{
   waitAgain()
   roomLine('「ねえ、こはく」と呼んでみてね。',3700)
  }
 }catch(e){if(now===epoch)fail(e.name==='Error'?e.message:'マイクに接続できません。Windows とブラウザの許可を確認してください。')}
}
function waitAgain(msg){
 if(mode==='direct'){kill(msg||'会話を終了しました。');return}
 disposeCall()
 delayUntil=performance.now()+530
 setPhase('waiting',live?'呼びかけ待ち · PC内':'テスト待ち · PC内')
 monitor(true)
 if(msg)roomLine(msg,3300)
}
$('startNow').onclick=()=>beginCall()
$('hangVoice').onclick=()=>waitAgain('呼びかけ待ちに戻りました。')
function disposeCall(){
 const c=call;call=null;window.voiceJaw=0;window.userSpeaking=window.speakingNow=false
 if(!c)return
 livePose.stop();clearReplyText();resetReader(c.iro,true)
 clearInterval(c.watch)
 c.abort.abort()
 c.out.enabled=false;c.out.stop()
 if(micStream)micStream.getAudioTracks()[0].enabled=true
 c.gate.port.postMessage('mute')
 disconnectClean(c)
 c.gate.disconnect();c.gate.port.close()
 c.local.disconnect()

 c.pc.close();c.player.pause();c.player.srcObject=null
 c.remote?.disconnect();c.analyser?.disconnect()
}
function meter(amp){
 let i=0
 for(const bar of $('waveLive').children){
  const scale=[12,22,30,18,11][i++]
  bar.style.height=(4+scale*Math.min(1,amp))+'px'
 }
}
function rmsOf(source,b){
 if(!source)return 0
 source.getFloatTimeDomainData(b)
 let power=0
 for(const v of b)power+=v*v
 return Math.sqrt(power/b.length)
}
$('micToggle').onclick=()=>{
 const c=call
 if(!c||phase!=='live')return
 c.muted=!c.muted
 c.gate.port.postMessage(c.muted?'mute':'open')
 c.out.enabled=!c.muted
 micStream.getAudioTracks()[0].enabled=!c.muted
 c.heard=0;c.loud=0;c.duck=0
 if(c.muted)c.player.volume=1
 $('voiceBar').classList.toggle('muted',c.muted)
 $('micToggle').textContent=c.muted?'マイク再開':'ミュート'
 $('micToggle').setAttribute('aria-pressed',String(c.muted))
 window.liveDevices()
 $('where').textContent=c.muted?'音声オフ・接続中':'OpenAI に送信中'
}
function cutReply(c){
 livePose.stop();c.act=null;c.followup=null;c.rhythm=null
 clearProgress(c)
 resetReader(c.iro)
 if(c.response)c.blocked.add(c.response)
 c.response=null;c.text='';c.pendingTranscript='';c.audioHeard=false
 clearTimeout(captionTimer);$('subtitle').textContent='';$('subtitle').hidden=true
}
$('cutCall').onclick=()=>{
 const c=call
 if(!c||phase!=='live'||c.muted)return
 if(c.channel.readyState==='open'){
  if(c.response&&!c.responseEnded)c.channel.send(JSON.stringify({type:'response.cancel',response_id:c.response,event_id:'kohaku-cut'}))
  if(!c.iro)c.channel.send(JSON.stringify({type:'output_audio_buffer.clear',event_id:'kohaku-cut'}))
 }
 cutReply(c);c.last=Date.now();c.talking=c.think=0
}
async function beginCall(){
 if(phase!=='waiting'||!micStream||document.hidden||document.querySelector('dialog[open]'))return
 monitor(false);stop();perform('wink')
 if(!live){
  const seq=++trial
  setPhase('test','テスト成功 · PC内')
  replyLine('はーい！ 呼んだ？',3100)
  const voice=included.includes(chosenVoice())?chosenVoice():'IroA'
  try{await playSegments('通知',voice+'reply',playback,true)}catch{if(trial===seq){stop();roomLine('音声を再生できませんでした。')}}
  if(trial===seq&&phase==='test')waitAgain()
  return
 }
 const turn=++trial
 setPhase('joining','接続準備中')
 roomLine('今から話せます。接続後に声を届けます。',17000)
 try{
  const pc=new RTCPeerConnection()
  const bridge=context.createMediaStreamDestination()
  const out=bridge.stream.getAudioTracks()[0]
  const gate=new AudioWorkletNode(context,'first-phrase',{outputChannelCount:[1]})
  const local=context.createAnalyser()
  local.fftSize=1024
  const c=call={avatar:$('aiMotion').checked,motionStyle:$('motionStyle').value,pc,out,gate,bridge,local,abort:new AbortController(),player:new Audio(),created:Date.now(),last:Date.now(),text:'',buf:new Float32Array(1024),blocked:new Set(),loud:0,muted:false}
  if(isIro()){c.iro=makeReader($('timbre').value);c.analyser=c.iro.analyser}
  connectClean(c);gate.connect(bridge)
  pc.addTrack(out,bridge.stream)
  pc.ontrack=e=>{
   if(call!==c||c.iro)return
   const stream=new MediaStream([e.track])
   c.player.srcObject=stream
   c.player.play().catch(()=>{if(call===c)fail('音声の再生が止まりました。ブラウザの音声設定を確認してください。')})
   c.remote=context.createMediaStreamSource(stream)
   c.analyser=context.createAnalyser();c.analyser.fftSize=1024;c.remote.connect(c.analyser)
  }
  pc.onconnectionstatechange=()=>{
   if(call!==c)return
   if(['disconnected','failed','closed'].includes(pc.connectionState))fail('音声接続が途切れました。再度接続してください。')
  }
  const dc=c.channel=pc.createDataChannel('oai-events')
  dc.onclose=()=>{if(call===c)fail('会話の接続が終了しました。')}
  dc.onmessage=e=>{
   if(call!==c)return
   try{onEvent(c,JSON.parse(e.data))}catch{if(c===call)fail('通話の処理に失敗しました。もう一度接続してください。')}
  }
  c.watch=setInterval(()=>updateCall(c),30)
  const offer=await pc.createOffer()
  if(c!==call)return
  await pc.setLocalDescription(offer)
  if(c!==call)return
  const sdp=await apiPost('connect',{id:lease,sdp:offer.sdp,voice:$('timbre').value,pace:pace(),time:stamp(),avatar:c.avatar,avatarVersion:2},c.abort.signal)
  if(call===c)await pc.setRemoteDescription({type:'answer',sdp})
 }catch(e){
  if(trial===turn&&phase==='joining'&&e.name!=='AbortError')fail(e.name==='Error'?e.message:'音声接続に失敗しました。マイクと通信環境を確認してください。')
 }
}
function onEvent(c,e){
 if(e.type==='error'&&e.error?.event_id==='kohaku-cut')return
 if(e.type==='error'&&e.error?.event_id==='kohaku-captions'){
  roomLine('自分の字幕を開始できませんでした。',4500);return
 }
 if(e.type==='error'){fail('Realtime API の接続を終了しました。キーと利用状況を確認してください。');return}
 if(e.type==='session.created'&&phase==='joining'){
  c.last=c.started=Date.now()
  c.duration=sessionDuration($('callLimit').value)
  setPhase('live','聞いています')
  voiceCue('ready')
  if($('inputCaptions').checked&&c.channel.readyState==='open'){
   c.channel.send(JSON.stringify({type:'session.update',event_id:'kohaku-captions',session:{type:'realtime',
    audio:{input:{transcription:{model:'gpt-4o-mini-transcribe',language:'ja'}}}}}))
  }
  c.gate.port.postMessage('ready')
  clearTimeout(captionTimer);$('subtitle').hidden=true
  if(mode==='wake'&&!c.early&&c.channel.readyState==='open'){
   c.channel.send(JSON.stringify({type:'response.create',response:{instructions:'呼びかけに明るく「はーい」と短く答え、相手の続きを待って。'}}))
  }
  return
 }
 if(phase!=='live')return
 const now=Date.now()
 const id=e.response_id||e.response?.id
 if(e.type==='conversation.item.input_audio_transcription.completed'){
  recordCaption('user',e.transcript,e.item_id);return
 }
 if(e.type==='conversation.item.input_audio_transcription.failed'){
  recordCaption('user','（文字起こしに失敗しました）',e.item_id);return
 }
 if(id&&c.blocked.has(id))return
 if(e.type==='input_audio_buffer.speech_started'){
  if($('inputCaptions').checked)recordCaption('user','',e.item_id)
  c.heard=now;c.last=now;c.duck=now+260;c.think=0
  cutReply(c);c.player.volume=.04
  if(!automatic(c))perform('nod')
  return
 }
 if(e.type==='input_audio_buffer.speech_stopped'){c.heard=0;c.last=c.think=now;beginProgress(c,'waiting');return}
 if(e.type==='response.created'){
  c.responseEnded=false
  if(c.heard){if(id)c.blocked.add(id);return}
  const key=e.response?.metadata?.kohaku_move
  if(key&&key!==c.followup?.key){if(id)c.blocked.add(id);return}
  const next=c.followup
  c.followup=null
  if(next){
   c.act=next.act;c.act.finished=false;c.act.followup=true
  }else c.act=newAct()
  if(!c.turn||(!next&&c.turn.stage!=='waiting'))beginProgress(c,'reply')
  else aiProgress(c,'reply')
  if(c.iro)c.iro.pending=''
  c.response=id;c.text='';c.last=now;c.pendingTranscript='';c.audioHeard=false
  return
 }
 if(e.type==='response.done'&&e.response?.status==='cancelled'){
  if(!id||id===c.response)cutReply(c)
  return
 }
 if(e.type==='response.done')c.responseEnded=true
 if(c.heard||id&&c.response&&c.response!==id)return
 if(e.type==='response.function_call_arguments.done'&&e.name==='end_conversation'||e.type==='response.done'&&e.response?.output?.some(x=>x.type==='function_call'&&x.name==='end_conversation')){
  perform('wave');waitAgain(mode==='direct'?'またね。':'またね。呼びかけ待ちに戻るね。');return
 }
 if(e.type==='response.done'&&e.response?.status==='failed'){fail('返事を作れませんでした。APIの利用上限や接続状況を確認してください。');return}
 if(handleMove(c,e))return
 if(c.iro){
  if(e.type==='response.output_text.delta'||e.type==='response.text.delta')aiProgress(c,'compose')
  localEvent(c,e);return
 }
 if(e.type==='output_audio_buffer.started'||e.type?.includes('audio_transcript.'))aiProgress(c,'remote')
 if(e.type==='response.output_audio_transcript.delta'||e.type==='response.audio_transcript.delta'||e.type==='response.output_audio_transcript.done'){
  c.text=(e.transcript||c.text+(e.delta||'')).slice(-3000)
  if(e.transcript)recordCaption('assistant',c.text,id)
  c.last=now
  c.pendingTranscript=c.text.slice(-105)
 }
 if(['output_audio_buffer.stopped','output_audio_buffer.started','response.done'].includes(e.type)){
  c.last=now
  if(e.type==='output_audio_buffer.started')c.think=0
 }
}
// Cue times use the output clock so that background synthesis cannot reveal a later reply.
const captionMode=()=>$('captionMode').value
$('captionMode').value=['start','early'].includes(prefs.captionMode)?prefs.captionMode:'ready'
$('captionMode').onchange=()=>{try{prefs.captionMode=captionMode()}catch{}}
function clearReplyText(){
 clearTimeout(captionTimer)
 $('subtitle').hidden=true;$('subtitle').textContent=''
}
function displayReply(text,ms){
 roomLine(text,ms)
 $('subtitle').scrollTop=0
}
function updateSubtitles(c,power){
 if(c.heard||call!==c||phase!=='live')return
 if(!c.iro){
  if(power>.006){c.audioHeard=true;startAct(c.act,c,c.text)}
  if(c.pendingTranscript&&(c.audioHeard||captionMode()==='early')){
   displayReply(c.pendingTranscript,12000)
   $('subtitle').scrollTop=$('subtitle').scrollHeight
   c.pendingTranscript=''
  }
  return
 }
 const r=c.iro
 if(!r.cues.length||context.state!=='running')return
 const output=context.getOutputTimestamp?.()
 const now=output?.contextTime>0?Math.min(output.contextTime,context.currentTime):context.currentTime
 while(r.cues.length){
  const cue=r.cues[0]
  if(cue.start===undefined||cue.start>now)break
  startAct(cue.act,c,cue.caption)
  if(!cue.complete&&captionMode()==='ready')break
  r.cues.shift();cue.shown=true
  if(captionMode()!=='early')displayReply(cue.caption,Math.max(3200,1000*(cue.end-now)+1400))
 }
}

function updateCall(c){
 if(call!==c)return
 const now=Date.now()
 const incoming=c.muted?0:rmsOf(c.local,c.buf)
 if(phase==='joining'){
  if(incoming>.009)c.early=true
  meter(incoming*13)
  if(now-c.created>22000)fail('接続がタイムアウトしました。ブラウザと通信環境を確認してください。')
  return
 }
 if(phase!=='live')return
 const power=rmsOf(c.analyser,c.buf)
 updateSubtitles(c,power)
 renderProgress(c,false,power)
 if(incoming>.02)c.loud=Math.min(4,c.loud+1);else c.loud=Math.max(0,c.loud-1)
 if(c.loud>=2&&power>.006)c.duck=now+150
 const duck=!c.muted&&(now<c.duck||!!c.heard)
 const volume=duck?(c.heard?.04:.3):1
 if(c.player.volume!==volume)c.player.volume=volume
 if(c.iro){
  if(c.iro.gain.gain.value!==volume)c.iro.gain.gain.value=volume
  if(c.iro.processing||c.iro.sources.size)c.last=now
 }
 const amp=duck?0:Math.min(1,Math.pow(Math.max(0,power-.002)*8,.65))
 window.voiceJaw=.4*(window.voiceJaw||0)+.6*amp
 if(power>.006&&!duck){c.last=c.talking=now;c.think=0}
 if(c.heard&&now-c.heard>45000)c.heard=0
 if(c.heard)c.last=now
 window.userSpeaking=!!c.heard||c.loud>=2
 window.speakingNow=!duck&&now-(c.talking||0)<190
 animateTurn(c,amp,window.speakingNow,now)
 meter(Math.max(amp,incoming*14))
 const remaining=remainingCall(now,c,silence)
 if(remaining<=0){
  waitAgain(mode==='direct'?'会話を終了しました。':'呼びかけ待ちに戻りました。');return
 }
 const composing=c.turn&&c.turn.first===null
 signalVoice(c.muted?'muted':window.userSpeaking?'listening':window.speakingNow?'speaking':composing?'thinking':'listening')
 const cuttable=!c.muted&&!c.heard&&(window.speakingNow||composing||c.iro?.sources.size||c.iro?.processing)
 if($('cutCall').hidden===!!cuttable)$('cutCall').hidden=!cuttable
 const label=remaining<6000?'あと'+Math.ceil(remaining/1000)+'秒で切断':c.muted?'マイク停止中':window.userSpeaking?'聞いています':window.speakingNow?'こはく':composing?'返事を準備中':'会話中'
 if($('voiceLabel').textContent!==label)$('voiceLabel').textContent=label
}
document.addEventListener('visibilitychange',()=>{
 if(!document.hidden)return
 if(liveTalk())waitAgain('画面が隠れたので、通話を終了しました。')
 else if(phase==='preparing')kill()
 if(phase==='waiting')monitor(false)
})
document.addEventListener('visibilitychange',()=>{
 if(!document.hidden&&phase==='waiting'){delayUntil=performance.now()+500;monitor(true)}
})
$('devices').addEventListener('click',()=>{
 if(phase==='preparing')kill();else if(liveTalk())waitAgain(mode==='direct'?'設定を開いたので通話を終了しました。':'設定を開いたので呼びかけ待ちに戻りました。')
},true)
document.addEventListener('keydown',e=>{
 if(e.key==='Escape'&&liveTalk()){e.preventDefault();waitAgain(mode==='direct'?'会話を終了しました。':'呼びかけ待ちに戻りました。')}
 if(e.code==='KeyM'&&!e.ctrlKey&&!e.metaKey&&!e.altKey&&!e.repeat&&phase==='live')$('micToggle').click()
})
let readyStream=null,opening=null,serial=0,micFailed=false
const homeNote=msg=>$('homeNote').textContent=msg||''
function stopReady(){
 serial++
 opening=null;micFailed=false
 readyStream?.getTracks().forEach(t=>t.stop())
 readyStream=null
 window.liveDevices()
}
function prepareMic(){
 if(hardwareMuted)return Promise.resolve(null)
 if(readyStream?.getAudioTracks()[0]?.readyState==='live')return Promise.resolve(readyStream)
 if(opening)return opening
 micFailed=false
 const id=++serial
 opening=Promise.resolve().then(()=>navigator.mediaDevices.getUserMedia({
   audio:{channelCount:1,echoCancellation:true,noiseSuppression:true,autoGainControl:true},video:false
 })).then(s=>{
   if(id!==serial){s.getTracks().forEach(t=>t.stop());return null}
   readyStream=s
   s.getAudioTracks()[0].onended=()=>{
    if(readyStream!==s)return
    readyStream=null;micFailed=true;window.liveDevices()
   }
   return s
 }).catch(()=>{
   if(id===serial)micFailed=true
   return null
 }).finally(()=>{if(id===serial){opening=null;window.liveDevices();if(readyStream)window.syncAssistantWake?.(true)}})
 window.liveDevices()
 return opening
}
window.liveDevices=()=>{
 const mic=readyStream||micStream
 const button=$('micSwitch')
 toggleDisplay('micSwitch',!!mic)
 button.disabled=phase!=='off'
 if(opening)button.textContent='取消'
 else if(hardwareMuted)button.textContent='本体でオフ'
 else if(micFailed)button.textContent='再試行'
 const label=mic||opening?'通話を開始':'マイクをオンにして通話'
 const start=$('quickStart').querySelector('span')
 if(start.textContent!==label)start.textContent=label
}
$('micSwitch').onclick=()=>{
 if(phase!=='off')return
 if(hardwareMuted){$('deviceInfo').textContent='本体上部のボタンでマイクをオンにしてね。';return}
 homeNote('')
 $('deviceInfo').textContent=''
 if(readyStream||opening){stopReady();window.syncAssistantWake?.(false)}
 else {prepareMic()}
}
$('quickStart').onclick=()=>{
 if(phase!=='off'||document.querySelector('dialog[open]'))return
 if(isIro()&&iroState!=='ready')return
 const key=$('quickKey').value.trim()
 if(keyBusy)return
 if(!useStored()&&key.length<15){homeNote('OpenAI API キーを入力してください。');$('quickKey').focus();return}
 if(!$('quickAccept').checked){homeNote('音声送信と料金の確認にチェックを入れてください。');$('quickAccept').focus();return}
 chooseMode('direct')
 $('access').value=key;$('acceptTalk').checked=true
 $('quickKey').value='';$('quickAccept').checked=false
 $('arm').click()
}
$('quickKey').oninput=$('quickAccept').onchange=()=>homeNote('')
$('quickKey').onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)$('quickStart').click()}
// Phone voices. Keep the selected voice in sync on the home screen and in call settings.
let iroState='busy',iroMessage='音声を確認中',demo=null
const isIro=()=>included.includes($('timbre').value)
function showIro(){
 const local=isIro()
 for(const prefix of ['home','panel']){
  const area=$(prefix+'Iro'),btn=$(prefix+'Install')
  area.hidden=!local||iroState==='ready'
  area.firstElementChild.textContent=iroMessage
  btn.hidden=iroState==='busy'
  btn.textContent=iroState==='missing'?'モデルを取得':'再試行'
 }
 $('paceIro').hidden=!local
 $('streamIro').hidden=!local
 $('tryIro').hidden=!local
 $('speedLine').hidden=!local||iroState!=='ready'
 $('speedInfo').textContent=iroMessage
 $('quickStart').disabled=local&&iroState!=='ready'
 $('arm').disabled=phase!=='off'||(live&&local&&iroState!=='ready')
}
async function iroCheck(install=false){
 iroState='busy';iroMessage=install?'取得準備中':'音声を確認中';showIro()
 try{
  do{
   const s=JSON.parse(await apiPost('iro/state',{install}))
   install=false;iroState=s.State;iroMessage=s.Message;showIro()
   if(iroState!=='busy')break
   await new Promise(r=>setTimeout(r,750))
  }while(true)
 }catch{iroState='error';iroMessage='音声エンジンに接続できません';showIro()}
}
function changeVoice(v){
 endDemo()
 $('homeVoice').value=$('timbre').value=v
 try{prefs.callVoice=v;if(included.includes(v))prefs.irodoriSpeaker=v}catch{}
 showIro()
}
function setupVoices(){
 $('homeVoice').innerHTML=$('timbre').innerHTML
 for(const id of ['timbre','homeVoice'])$(id).onchange=()=>changeVoice($(id).value)
 for(const id of ['homeInstall','panelInstall'])$(id).onclick=()=>iroCheck(true)
 const choice=prefs.callVoice||chosenVoice()
 changeVoice([...$('timbre').options].some(o=>o.value===choice)?choice:'IroA')
 iroCheck()
}
function makeReader(voice){
 const reader={voice,sources:new Set(),controller:new AbortController(),tail:0,jobs:[],cues:[],recent:new Map(),pending:'',gain:context.createGain(),analyser:context.createAnalyser()}
 reader.analyser.fftSize=1024
 reader.gain.connect(reader.analyser);reader.analyser.connect(context.destination)
 return reader
}
function resetReader(r,dispose=false){
 if(!r)return
 r.controller.abort();r.jobs=[];r.cues=[];r.currentCue=null;r.pending='';r.tail=0;r.processing=false
 for(const s of r.sources){s.stop();s.disconnect()}
 r.sources.clear()
 if(dispose){r.recent.clear();r.gain.disconnect();r.analyser.disconnect()}
 else r.controller=new AbortController()
}
function enqueueSound(r,pcm){
 const a=context.createBuffer(1,pcm.length/2,48000)
 const samples=a.getChannelData(0),data=new DataView(pcm.buffer,pcm.byteOffset,pcm.byteLength)
 for(let i=0;i<samples.length;i++)samples[i]=data.getInt16(i*2,true)/32768
 scheduleBuffer(r,a)
}
function scheduleBuffer(r,a){
 const s=context.createBufferSource()
 s.buffer=a;s.connect(r.gain);r.sources.add(s)
 s.onended=()=>{r.sources.delete(s);s.disconnect()}
 const start=r.tail>context.currentTime?r.tail:context.currentTime+.023
 s.start(start);r.tail=start+a.duration
 if(r===demo)r.startedPlaying=true
 if(call?.iro===r&&call.turn&&call.turn.scheduled===null){
  call.turn.scheduled=start
  voiceProgress(r,'ready')
 }
 if(r.onFirst){const first=r.onFirst;r.onFirst=null;first()}
 const cue=r.currentCue
 if(cue){
  cue.start??=start;cue.end=r.tail
  if(cue.shown&&captionMode()==='start'&&$('subtitle').textContent===cue.caption)
   displayReply(cue.caption,Math.max(3200,1000*(cue.end-context.currentTime)+1400))
 }
}
async function synthLine(r,text,signal){
 const key=text.normalize('NFKC').replace(/[!。?]+$/,'')
 const cached=instant[key]?.[r.voice]
 if(cached){
  voiceProgress(r,'cache')
  const binary=Uint8Array.from(atob(cached),ch=>ch.charCodeAt(0))
  const buffer=await context.decodeAudioData(binary.buffer)
  if(!signal.aborted)scheduleBuffer(r,buffer)
  return
 }
 const steps=Number($('synthPace').value),mode=$('streamMode').value
 const cacheKey=steps+'|'+text
 if(r.recent.has(cacheKey)){
  voiceProgress(r,'cache');enqueueSound(r,r.recent.get(cacheKey));return
 }
 voiceProgress(r,'request')
 const req=await fetch('/iro/say',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({text,voice:r.voice,steps,progress:true,rolling:mode!=='full',quick:mode!=='full'}),signal,cache:'no-store',redirect:'error'})
 if(signal.aborted)return
 if(!req.ok)throw Error('voice')
 if(req.headers.get('X-Kohaku-Stream')==='1'){
  const bytes=await readSpeechFrames(req.body,r,signal,mode)
  if(!signal.aborted&&bytes)rememberSpeech(r,cacheKey,bytes)
  return
 }
 voiceProgress(r,'legacy')
 // Play a full decoder block, never the arbitrary fragments delivered by HTTP.
 const lead=Number(req.headers.get('X-First-Bytes'))
 let played=0,bytes
 if(mode!=='full'&&lead>0&&lead%2===0&&req.body){
  const stream=req.body.getReader(),parts=[]
  let length=0
  const join=()=>{
   const b=new Uint8Array(length)
   let offset=0
   for(const part of parts){b.set(part,offset);offset+=part.length}
   return b
  }
  while(true){
   const {done,value}=await stream.read()
   if(signal.aborted)return
   if(done)break
   parts.push(value);length+=value.length
   if(!played&&length>=lead){
    enqueueSound(r,join().subarray(0,lead));played=lead
   }
  }
  bytes=join()
 }else bytes=new Uint8Array(await req.arrayBuffer())
 if(signal.aborted)return
 if(!bytes.length||bytes.length%2||bytes.length<lead)throw Error('pcm')
 if(bytes.length>played)enqueueSound(r,bytes.subarray(played))
 rememberSpeech(r,cacheKey,bytes)
}
function rememberSpeech(r,cacheKey,bytes){
 if(bytes.length<=1200000){
  if(r.recent.size>=8)r.recent.delete(r.recent.keys().next().value)
  r.recent.set(cacheKey,bytes)
 }
}
function endDemo(){
 if(!demo)return
 clearInterval(demo.timer);resetReader(demo,true)
 demo=null;window.voiceCall=false;window.speakingNow=false;window.voiceJaw=0
 $('tryIro').textContent='▶ 試聴'
 $('speedRun').textContent='速度テスト'
 if(!$('speedInfo').textContent.includes('完了 '))$('speedInfo').textContent=iroMessage
}
$('tryIro').onclick=()=>previewVoice(false)
$('speedRun').onclick=()=>previewVoice(true)
async function previewVoice(measureLocal){
 if(demo){endDemo();return}
 if(phase!=='off'||!isIro())return
 unlock();stop();homeNote('')
 const r=demo=makeReader($('timbre').value)
 const el=$(measureLocal?'speedRun':'tryIro')
 el.textContent='停止'
 if(measureLocal)$('speedInfo').textContent='合成しています…'
 try{
  const t=performance.now()
  const seconds=()=>((performance.now()-t)/1000).toFixed(2)
  let first,complete=false
  r.onFirst=()=>{
   if(r!==demo)return
   first=seconds()
   $('speedInfo').textContent=measureLocal?'出だし '+first+' 秒・合成中':'再生中'
   perform('wink')
   const buf=new Float32Array(1024)
   r.timer=setInterval(()=>{
    if(complete&&!r.sources.size){endDemo();return}
    window.voiceCall=true
    window.voiceJaw=Math.min(1,rmsOf(r.analyser,buf)*10)
    window.speakingNow=window.voiceJaw>.05
   },30)
  }
  await synthLine(r,measureLocal?'お茶にしよっか？':'もしもし、こはくだよ！',r.controller.signal)
  complete=true
  if(measureLocal&&r===demo)$('speedInfo').textContent='出だし '+(first??seconds())+' 秒・完了 '+seconds()+' 秒'
 }catch{if(r===demo){endDemo();homeNote('試聴できませんでした。空きメモリを確認してください。')}}
}
// Deltas belong to a single spoken response. Never turn a short clause into its own job.
function phraseEnd(text,done){
 const chars=Array.from(text)
 const length=chars.length
 if(done&&length<=54)return text.length
 if(length<36)return 0
 // Leave enough for a real continuation. Prefer a full stop to a comma.
 let full=0,comma=0,gap=0
 const limit=Math.min(52,length-12)
 for(let i=0;i<limit;i++){
  if(/[。！？!?\n]/.test(chars[i])){
   while(i+1<limit&&/[。！？!?」』”）)]/.test(chars[i+1]))i++
   if(i>=15)full=i+1
  }else if(i>=21&&/[、，,；;]/.test(chars[i])&&!(/\d/.test(chars[i-1])&&/\d/.test(chars[i+1])))comma=i+1
  else if(i>=24&&/\s/.test(chars[i]))gap=i+1
 }
 let n=full
 if(!n){
  if(!done&&length<=54)return 0
  n=comma||gap||Math.min(44,limit)
  if(!comma&&!gap&&typeof Intl.Segmenter==='function'){
   let pos=0
   for(const seg of new Intl.Segmenter('ja',{granularity:'word'}).segment(text)){
    pos+=Array.from(seg.segment).length
    if(pos>Math.min(48,limit))break
    if(pos>=26)n=pos
   }
  }
 }
 return chars.slice(0,n).join('').length
}
function speakText(c,extra,done){
 const r=c.iro
 c.last=Date.now()
 if(extra){
  c.text+=extra
  r.pending+=extra
  if(captionMode()==='early'){roomLine(c.text.slice(-105),18000);$('subtitle').scrollTop=$('subtitle').scrollHeight}
 }
 if(done&&c.text)recordCaption('assistant',c.text,c.response)
 while(r.pending.length){
  const n=phraseEnd(r.pending,done)
  if(!n)break
  const caption=r.pending.slice(0,n).trim()
  const line=caption.normalize('NFKC').replace(/https?:\/\/\S+/g,'リンク').replace(/[\p{Extended_Pictographic}*#`~]/gu,'').replace(/(\d{1,2}):(\d{2})/g,'$1時$2分').replace(/\s*\n+\s*/g,'。').replace(/。+/g,'。').trim()
  r.pending=r.pending.slice(n)
  if(/[\p{L}\p{N}]/u.test(line))r.jobs.push({line,caption,act:c.act})
 }
 pumpSpeech(c)
}
async function pumpSpeech(c){
 const r=c.iro
 if(r.processing||!r.jobs.length)return
 r.processing=true
 const signal=r.controller.signal
 try{
  while(r.jobs.length&&!signal.aborted){
   const cue=r.currentCue=r.jobs.shift()
   r.cues.push(cue)
   await synthLine(r,cue.line,signal)
   if(signal.aborted)return
   cue.complete=true;r.currentCue=null
   c.last=Date.now()
  }
 }catch{
  if(!signal.aborted&&call===c)fail('Irodori の合成に失敗したので通話を終了しました。音声の試聴をお試しください。')
 }finally{if(!signal.aborted)r.processing=false}
}
function localEvent(c,e){
 if(e.type==='response.output_text.delta'||e.type==='response.text.delta'){
  speakText(c,e.delta||'',false)
 }else if(e.type==='response.output_text.done'||e.type==='response.text.done'){
  speakText(c,(e.text||'').slice(c.text.length),true)
 }else if(e.type==='response.done'){
  const full=(e.response?.output||[]).flatMap(x=>x.content||[]).map(x=>x.text||'').join('')
  if(!c.text&&!full){fail('返事を取得できなかったため通話を終了しました。音声設定を確認してください。');return}
  if(!c.text||c.iro.pending||full.length>c.text.length)speakText(c,full.slice(c.text.length),true)
 }
}

let keyState='empty',keyBusy=false
const useStored=()=>keyState==='saved'
function showKeyState(state){
 keyState=state
 window.refreshVoiceSetup?.()
 for(const p of ['home','panel']){
  $(p+'KeyTools').hidden=state!=='empty'
  $(p+'Stored').hidden=state==='empty'
  $(p+'Stored').firstElementChild.textContent=state==='saved'?'API キーを保存済み':'保存キーを開けません'
  $(p+'Remove').textContent='削除'
 }
 $('keyEntry').hidden=$('panelEntry').hidden=state!=='empty'
 if(state!=='empty')$('access').value=$('quickKey').value=''
}
function keyUpdate(on){
 keyBusy=on
 for(const p of ['home','panel']){
  $(p+'Remove').disabled=on
  $(p+'Save').disabled=on
 }
}
async function readKeyState(){
 try{showKeyState(await apiPost('key/status',{}))}
 catch{warn('キーの保存状態を取得できません。アプリを開き直してください。')}
}
for(const p of ['home','panel']){
 $(p+'Remember').onchange=()=>{
  const yes=$(p+'Remember').checked
  $('homeRemember').checked=$('panelRemember').checked=yes
  try{prefs.rememberApi=yes?'yes':'no'}catch{}
 }
 $(p+'Save').onclick=async()=>{
  if(keyBusy||phase!=='off')return
  const k=$(p==='home'?'quickKey':'access').value.trim()
  if(k.length<15){warn('保存する API キーを入力してください。');return}
  keyUpdate(true)
  try{
   await apiPost('key/save',{key:k})
   showKeyState('saved');warn('')
  }catch(e){warn(e.message)}
  finally{keyUpdate(false)}
 }
 $(p+'Remove').onclick=async()=>{
  if(keyBusy||phase!=='off')return
  const btn=$(p+'Remove')
  if(btn.textContent==='削除'){
   btn.textContent='削除を確定'
   setTimeout(()=>{btn.textContent='削除'},4500)
   return
  }
  keyUpdate(true)
  try{await apiPost('key/delete',{});showKeyState('empty');warn('')}
  catch{warn('キーを削除できませんでした。もう一度お試しください。')}
  finally{keyUpdate(false)}
 }
}
$('homeRemember').checked=$('panelRemember').checked=prefs.rememberApi!=='no'
$('streamMode').value=['fast','full'].includes(prefs.streamMode)?prefs.streamMode:'auto'
$('streamMode').onchange=()=>{try{prefs.streamMode=$('streamMode').value}catch{};$('speedInfo').textContent=iroMessage}
$('synthPace').value=['1','4'].includes(prefs.synthPace)?prefs.synthPace:'2'
$('synthPace').onchange=()=>{try{prefs.synthPace=$('synthPace').value}catch{};$('speedInfo').textContent=iroMessage}
$('noiseLevel').value=prefs.noiseLevel==='standard'?'standard':'strong'
$('noiseLevel').onchange=()=>{try{prefs.noiseLevel=$('noiseLevel').value}catch{};applyNoise()}
let rnModule=null
function loadRN(){
 if(context.sampleRate!==48000)return false
 if(!rnModule){
  const u=URL.createObjectURL(new Blob([rnCode],{type:'text/javascript'}))
  rnModule=context.audioWorklet.addModule(u).then(()=>true).catch(()=>false).finally(()=>URL.revokeObjectURL(u))
 }
 return rnModule
}
function applyNoise(){
 const c=call
 if(!c||!c.clean)return
 const on=$('noiseLevel').value==='strong'&&c.rnReady
 c.dry.gain.value=on?0:1;c.wet.gain.value=on?1:0
 const btn=$('noiseNow')
 btn.textContent=on?'ノイズ除去 強':'ノイズ除去 標準'
 btn.disabled=!c.rnReady;btn.setAttribute('aria-pressed',String(!!on))
 btn.title=c.rnReady?'標準と強を切り替える':'ブラウザのノイズ抑制を使用中'
}
$('noiseNow').onclick=()=>{
 $('noiseLevel').value=$('noiseLevel').value==='strong'?'standard':'strong'
 $('noiseLevel').onchange()
}
function connectClean(c){
 c.clean=context.createGain();c.dry=context.createGain();c.wet=context.createGain()
 c.wet.gain.value=0
 c.high=context.createBiquadFilter()
 c.high.type='highpass';c.high.frequency.value=85;c.high.Q.value=.707
 micSource.connect(c.high)
 c.high.connect(c.dry).connect(c.clean)
 c.wet.connect(c.clean)
 c.clean.connect(c.gate);c.clean.connect(c.local)
 c.rnReady=false;applyNoise()
 if(!rnModule)return
 try{
  const wasmBinary=Uint8Array.from(atob(rnBin),c=>c.charCodeAt(0)).buffer
  const n=c.rn=new AudioWorkletNode(context,'@sapphi-red/web-noise-suppressor/rnnoise',{channelCount:1,channelCountMode:'explicit',outputChannelCount:[1],processorOptions:{maxChannels:1,wasmBinary}})
  n.onprocessorerror=()=>{if(c===call){c.rnReady=false;applyNoise()}}
  n.port.onmessage=e=>{if(c===call&&e.data==='ready'){c.rnReady=true;applyNoise()}}
  // Keep broadband hiss outside the speech band from confusing the denoiser.
  c.low=context.createBiquadFilter()
  c.low.type='lowpass';c.low.frequency.value=8000;c.low.Q.value=.707
  c.high.connect(c.low).connect(n).connect(c.wet)
 }catch{applyNoise()}
}
function disconnectClean(c){
 if(c.rn){c.rn.onprocessorerror=null;c.rn.port.onmessage=null;c.rn.port.postMessage('destroy')}
 if(micSource&&c.high)micSource.disconnect(c.high)
 for(const a of [c.rn,c.low,c.high,c.wet,c.dry,c.clean])a?.disconnect()
}

setupVoices();chooseMode('direct');readKeyState()
if(!hardwareMuted&&prefs.echoMicOff!=='yes')prepareMic()
device('cam',true)

// This preview shares the same allowlist, mixer and Live2D model as a call.
const poseChoice={expression:'shy',gesture:'wink'}
const samples=[
 ['smile','lean'],['surprised','double_take'],['shy','giggle'],['proud','cheer'],
 ['pout','sulk'],['sleepy','doze'],['neutral','peek'],['smile','wink_right']
]
let previewTimer=0
function stopSamples(){
 clearTimeout(previewTimer);previewTimer=0
 $('poseDemo').setAttribute('aria-pressed','false')
 $('sampleTitle').textContent='連続デモ'
}
function showPose(){
 const idx=livePose.groups.findIndex(([,g])=>poseChoice.gesture in g)
 for(const b of $('moveGroups').children)b.setAttribute('aria-pressed',String(+b.dataset.group===idx))
 for(const b of $('moveOptions').children){
  b.hidden=+b.dataset.group!==idx
  b.setAttribute('aria-pressed',String(b.dataset.choice===poseChoice.gesture))
 }
 for(const b of $('faceOptions').children)b.setAttribute('aria-pressed',String(b.dataset.choice===poseChoice.expression))
 livePose.play(poseChoice)
}
function playSample(i){
 if(i>=samples.length||$('poseLab').hidden||document.hidden){stopSamples();return}
 ;[poseChoice.expression,poseChoice.gesture]=samples[i]
 $('poseDemo').setAttribute('aria-pressed','true')
 $('sampleTitle').textContent='停止 '+(i+1)+' / '+samples.length
 showPose()
 previewTimer=setTimeout(()=>playSample(i+1),2700)
}
function poseButtons(id,key,options,group){
 for(const [value,label] of Object.entries(options)){
  const b=document.createElement('button')
  b.type='button';b.textContent=label;b.dataset.choice=value
  if(group!==undefined)b.dataset.group=group
  b.onclick=()=>{stopSamples();poseChoice[key]=value;showPose()}
  $(id).append(b)
 }
}
poseButtons('faceOptions','expression',livePose.faces)
livePose.groups.forEach(([name,options],i)=>{
 const tab=document.createElement('button')
 tab.type='button';tab.textContent=name;tab.dataset.group=i
 tab.setAttribute('aria-controls','moveOptions')
 tab.onclick=()=>{
  stopSamples()
  if(!(poseChoice.gesture in options))poseChoice.gesture=Object.keys(options)[0]
  showPose()
 }
 $('moveGroups').append(tab)
 poseButtons('moveOptions','gesture',options,i)
})
$('aiMotion').checked=prefs.aiMotion!=='off'
$('motionStyle').disabled=!$('aiMotion').checked
if(['vtuber','calm','manual'].includes(prefs.motionStyle))$('motionStyle').value=prefs.motionStyle
$('aiMotion').onchange=()=>{
 $('motionStyle').disabled=!$('aiMotion').checked
 try{prefs.aiMotion=$('aiMotion').checked?'on':'off'}catch{}
}
$('motionStyle').onchange=()=>{try{prefs.motionStyle=$('motionStyle').value}catch{}}
$('tryMotion').onclick=()=>{
 if(phase!=='off')return
 if(!window.kohakuModel){warn('モデルの読み込みが終わったら、もう一度お試しください。');return}
 endDemo()
 document.body.classList.add('testingPose')
 $('poseLab').hidden=false;panelTalk.setAttribute('aria-labelledby','poseTitle')
 panelTalk.scrollTop=0;$('poseBack').focus({preventScroll:true})
 showPose()
}
function closePosePreview(){
 if($('poseLab').hidden)return
 stopSamples();livePose.stop()
 document.body.classList.remove('testingPose')
 $('poseLab').hidden=true;panelTalk.setAttribute('aria-labelledby','talkTitle')
 if(panelTalk.open)$('tryMotion').focus()
}
$('poseReplay').onclick=()=>{stopSamples();showPose()}
$('poseDemo').onclick=()=>{
 if(previewTimer){stopSamples();livePose.stop()}
 else playSample(0)
}
document.addEventListener('visibilitychange',()=>{
 if(document.hidden&&previewTimer){stopSamples();livePose.stop()}
})
$('poseBack').onclick=closePosePreview
panelTalk.addEventListener('cancel',e=>{
 if(!$('poseLab').hidden){e.preventDefault();closePosePreview()}
})
panelTalk.addEventListener('close',closePosePreview)
