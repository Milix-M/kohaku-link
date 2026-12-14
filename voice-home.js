// Included inside the resident assistant. Keep standby independent of cloud access.
let restoreWake=false,probe=null
function showTools(open){
 body.classList.toggle('toolsOpen',open)
 $('moreTools').setAttribute('aria-expanded',String(open))
 if(open){activity();revealRoom()}
 else if($('resident').contains(document.activeElement))$('moreTools').focus({preventScroll:true})
}
$('moreTools').onclick=()=>showTools(true)
$('writeHome').onclick=()=>{showTools(true);$('hubText').focus()}
$('lessTools').onclick=()=>showTools(false)
$('voiceNext').onclick=()=>pendingReport?openDiary('work'):openBook('alerts')
$('voiceAction').onclick=()=>{
 if(job||listen){$('hubMic').click();return}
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
let resumeWake=false,resumeCamera=false
window.pauseAssistant=()=>{
 resumeCamera=!!(inputDevices.cam.pending||inputDevices.cam.stream)
 resumeWake=!!(enabled()&&(readyStream||opening))
 stopTurn();cancelProbe();shutAll()
}
window.resumeAssistant=()=>{
 if(resumeCamera)device('cam',true)
 resumeCamera=false
 if(resumeWake&&enabled())prepareMic()
 resumeWake=false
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
 const local=typeof Kohaku==='undefined'
 const saved=useStored()
 $('apiRow').hidden=!local||keyState!=='empty'
 label('hubKey',saved?(local?'API キーを保存済み':'サーバーのキーを使用') :local?
  (keyState==='empty'?'キーはこの Windows ユーザー用に暗号化して保存します。':'保存キーを開けません。声・API 設定で再設定してください。'):
  'サーバーで API キーを設定し、通話を許可してください。')
 $('eraseWake').hidden=!prefs.wakeVoice
 $('apiCheck').hidden=!cloudOK()
}
window.refreshVoiceSetup=()=>{if($('hubBook').open&&page==='settings')updateSettings()}
$('saveAssistantKey').onclick=async()=>{
 if(keyBusy||typeof Kohaku!=='undefined')return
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
 if(!cloudOK()||probe)return
 const own=probe=new AbortController()
 const signal=own.signal
 const report=text=>{if(probe===own)label('checkReport',text)}
 $('testAssistant').disabled=true
 let id,stage='音声の準備'
 const timer=setTimeout(()=>own.abort(),55000)
 try{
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
