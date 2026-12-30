// Android only. All models, the reading dictionary and the module worker are APK assets.
if(Kohaku.isStandalone())window.kohakuLocal=createLocalAssistant()

function createLocalAssistant(){
 let worker=null,serial=0,active=null,preview=null,engineReady=false
 const pending=new Map()
 const aborted=()=>new DOMException('中止','AbortError')
 const errorMessage=kind=>kind==='asr'?'音声を認識できません。文字でも入力できます。':'音声を合成できません。'
 function shutdown(error){
  worker?.terminate()
  worker=null
  engineReady=false
  for(const request of [...pending.values()])request.finish(null,error)
 }
 function startWorker(){
  if(worker)return
  const own=new Worker('/chibi/worker.mjs',{type:'module',name:'kohaku-voice'})
  worker=own
  own.onmessage=({data})=>{
   if(own!==worker)return
   const request=pending.get(data.id)
   if(!request)return
   if(data.error||data.kind!==request.kind){
    console.warn('Kohaku local: worker failed',request.kind)
    request.finish(null,Error(errorMessage(request.kind)))
   }else{
    if(data.kind!=='asr')engineReady=true
    console.info('Kohaku local: '+data.kind+' '+Math.round(data.ms)+' ms')
    request.finish(data)
   }
  }
  own.onerror=own.onmessageerror=()=>{
   if(own===worker)shutdown(Error('音声モデルを起動できません。'))
  }
 }
 // Synthesis and recognition run synchronously inside the worker. A cancelled
 // recognition must not hold up the next tap, or execute a stale command.
 function request(kind,args={},signal){
  if(signal?.aborted)return Promise.reject(aborted())
  return new Promise((resolve,reject)=>{
   startWorker()
   const id=++serial
   const cancel=()=>shutdown(aborted())
   const timeout=setTimeout(()=>shutdown(Error('処理に時間がかかっています。短く言い直してください。')),kind==='asr'?60000:45000)
   function finish(value,error){
    if(!pending.delete(id))return
    clearTimeout(timeout)
    signal?.removeEventListener('abort',cancel)
    if(error)reject(error)
    else resolve(value)
   }
   pending.set(id,{kind,finish})
   signal?.addEventListener('abort',cancel,{once:true})
   try{worker.postMessage({id,kind,...args},args.samples?[args.samples.buffer]:[])}
   catch(error){finish(null,error)}
  })
 }
 function selectedVoice(){return prefs.chibiVoice==='yamato'?'yamato':'mio'}
 function synthesize(text,signal,voice=selectedVoice()){
  return request('tts',{text,voice},signal)
 }
 // Keep the original PCM until JNI succeeds. A missing library or model can
 // still use the exact same utterance in the bundled WebAssembly recognizer.
 const nativeJobs=new Map()
 function nativeResult(id,text){nativeJobs.get(id)?.(text)}
 function adjustFrameRate(){
  const ticker=window.kohakuApp?.ticker
  if(ticker)ticker.maxFPS=nativeJobs.size?6:window.voiceBusy||speaking?24:16
 }
 function nativeAsr(samples,signal){
  const id=++serial,started=performance.now()
  const bytes=new Uint8Array(samples.buffer,samples.byteOffset,samples.byteLength)
  let pcm=''
  for(let i=0;i<bytes.length;i+=8192)pcm+=String.fromCharCode(...bytes.subarray(i,i+8192))
  return new Promise((resolve,reject)=>{
   const cancel=()=>{
    try{Kohaku.cancelRecognition(id)}catch{}
    finish(null,aborted())
   }
   const timeout=setTimeout(cancel,45000)
   function finish(text,error){
    if(!nativeJobs.delete(id))return
    adjustFrameRate()
    clearTimeout(timeout)
    signal?.removeEventListener('abort',cancel)
    if(error){reject(error);return}
    if(typeof text==='string')console.info('Kohaku local: native asr '+Math.round(performance.now()-started)+' ms')
    resolve(text)
   }
   nativeJobs.set(id,finish)
   adjustFrameRate()
   signal?.addEventListener('abort',cancel,{once:true})
   try{if(!Kohaku.startRecognition(id,btoa(pcm)))finish(null)}
   catch{finish(null)}
  })
 }
 async function recognize(samples,signal){
  if(!(samples instanceof Int16Array)||!samples.length||samples.length>16000*20)throw Error('短い言葉でもう一度話してください。')
  if(signal?.aborted||document.hidden)throw aborted()
  if(samples.length<=16000*8&&typeof Kohaku.startRecognition==='function'){
   const text=await nativeAsr(samples,signal)
   if(signal?.aborted||document.hidden)throw aborted()
   if(typeof text==='string')return text.trim()
  }
  const result=await request('asr',{samples},signal)
  return result.text.trim()
 }
 async function selfTest(signal){
  // Exercise the same 16 kHz path without opening a microphone or running a command.
  const {audio,sampleRate}=await synthesize('今何時？',signal,'mio')
  const rate=sampleRate/16000
  const pcm=new Int16Array(Math.floor(audio.length/rate)+8000)
  for(let k=0;k<pcm.length-8000;k++){
   const j=k*rate,i=Math.floor(j),f=j-i
   const v=(1-f)*audio[i]+f*(audio[i+1]||0)
   pcm[k+4000]=Math.round(Math.max(-1,Math.min(1,v))*32767)
  }
  const t=performance.now()
  const heard=await recognize(pcm,signal)
  return (heard?'「'+heard+'」':'認識できませんでした')+'　'+((performance.now()-t)/1000).toFixed(1)+'秒'
 }
 function play(pcm,signal,onStart){
  return new Promise((resolve,reject)=>{
   if(signal?.aborted||document.hidden){reject(aborted());return}
   const {audio,sampleRate}=pcm
   if(!(audio instanceof Float32Array)||!audio.length||sampleRate!==24000){reject(Error(errorMessage('tts')));return}
   const source=context.createBufferSource(),meter=context.createAnalyser()
   const buffer=context.createBuffer(1,audio.length,sampleRate)
   buffer.copyToChannel(audio,0)
   source.buffer=buffer
   meter.fftSize=1024
   const values=new Float32Array(meter.fftSize)
   source.connect(meter).connect(window.echoVoiceOutput?.(context)||context.destination)
   let timer,finished=false
   function end(error){
    if(finished)return
    finished=true
    clearInterval(timer);signal?.removeEventListener('abort',cancel)
    source.onended=null
    if(error)try{source.stop()}catch{}
    source.disconnect();meter.disconnect()
    window.voiceCall=window.speakingNow=false;window.voiceJaw=0
    if(error)reject(error)
    else resolve()
   }
   const cancel=()=>end(aborted())
   signal?.addEventListener('abort',cancel,{once:true})
   source.onended=()=>end()
   try{
    source.start()
    window.voiceCall=true
    timer=setInterval(()=>{
     window.voiceJaw=Math.min(1,rmsOf(meter,values)*10)
     window.speakingNow=window.voiceJaw>.05
    },40)
    onStart?.()
   }catch(error){end(error)}
  })
 }
 async function speakParts(parts,signal,onChunkStart){
  if(signal?.aborted||document.hidden)throw aborted()
  const list=parts.map(t=>Array.from(String(t||'').trim()).slice(0,160).join('')).filter(Boolean)
  if(!list.length)return
  active?.abort()
  const ctrl=active=new AbortController(),cancel=()=>ctrl.abort()
  signal?.addEventListener('abort',cancel,{once:true})
  try{
   unlock()
   if(!context)throw Error('音声出力を利用できません。')
   if(context.state!=='running')await context.resume()
   if(ctrl.signal.aborted)throw aborted()
   // Prefetch the next sentence while the current one plays so captions and audio stay seamless.
   let next=synthesize(list[0],ctrl.signal)
   for(let i=0;i<list.length;i++){
    const result=await next
    if(ctrl.signal.aborted)throw aborted()
    if(i+1<list.length)next=synthesize(list[i+1],ctrl.signal)
    await play(result,ctrl.signal,()=>onChunkStart?.(list[i],i,result.ms))
    console.info('Kohaku local: played '+result.audio.length+' samples')
   }
  }finally{
   signal?.removeEventListener('abort',cancel)
   if(active===ctrl)active=null
  }
 }
 async function speak(text,signal,onStart){
  return speakParts([text],signal,(_part,_idx,ms)=>onStart?.(ms))
 }
 function stopPreview(){
  if(!preview)return
  preview.abort();preview=null
  window.voiceBusy=false
  $('readLine').textContent='読み上げ'
  $('tryIro').textContent='▶ 試聴'
  $('speedRun').textContent='速度テスト'
  for(const id of ['tryIro','readLine','speedRun'])$(id).disabled=false
 }
 async function previewSpeech(button,text){
  if(preview){stopPreview();$('speedInfo').textContent='';return}
  if(!text.trim()){homeNote('読み上げる文章を入力してください。');$('phrase').focus();return}
  const ctrl=preview=new AbortController()
  stop();homeNote('');window.voiceBusy=true
  for(const id of ['tryIro','readLine','speedRun'])$(id).disabled=id!==button
  $(button).textContent='停止'
  $('speedInfo').textContent='合成中…'
  try{
   const start=performance.now()
   await speak(text,ctrl.signal,()=>{
    $('speedInfo').textContent='合成 '+((performance.now()-start)/1000).toFixed(2)+' 秒'
    perform('wink')
   })
  }catch(error){
   if(preview===ctrl){$('speedInfo').textContent='';homeNote('読み上げに失敗しました。もう一度お試しください。')}
  }finally{if(preview===ctrl)stopPreview()}
 }
 function setup(){
  document.body.classList.add('standalone')
  const label=(id,text)=>$(id).lastChild.textContent=text
  $('unlink').textContent='モード切替'
  $('homeTitle').lastChild.textContent='読み上げ'
  $('speedRun').title='「お茶にしよっか？」の合成時間を計測'
  $('speedLine').hidden=false
  $('tryIro').hidden=false
  $('phrase').placeholder='読み上げる文章'
  $('hubText').placeholder='例　3分のタイマー'
  $('hubKeySetup').textContent='読み上げ設定'
  $('research').innerHTML='<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 6v6l4 2"/></svg>時刻'
  label('hubTalk','読み上げ')
  for(const id of ['hubSpeak','readFirst'])$(id).parentElement.lastChild.textContent=id==='hubSpeak'?'返事を読み上げる':'声かけも読み上げる'
  $('roomVoice').parentElement.querySelector('span').textContent='おかえり・予定時刻の声。'
  $('autoDiary').parentElement.nextElementSibling.textContent='思い出は単体モードだけで使います。'
  const voices=$('homeVoice')
  voices.replaceChildren(new Option('みお','mio'),new Option('やまと','yamato'))
  voices.value=selectedVoice()
  voices.onchange=()=>{
   stopPreview()
   try{prefs.chibiVoice=voices.value}catch{}
   $('speedInfo').textContent=''
  }
  $('tryIro').onclick=()=>previewSpeech('tryIro','もしもし、こはくだよ！')
  $('speedRun').onclick=()=>previewSpeech('speedRun','お茶にしよっか？')
  $('readLine').onclick=()=>{
   $('phrase').blur()
   previewSpeech('readLine',$('phrase').value)
  }
  const warm=async()=>{
   if(engineReady||document.hidden)return
   $('speedInfo').textContent='準備中…'
   try{
    await request('warm')
    if(!preview&&$('speedInfo').textContent==='準備中…')$('speedInfo').textContent=''
   }catch(error){
    if(!preview&&!document.hidden&&error.name!=='AbortError')$('speedInfo').textContent='音声を準備できませんでした'
   }
  }
  const pause=()=>{
   stopPreview();active?.abort()
   for(const finish of nativeJobs.values())finish(null,aborted())
   shutdown(aborted())
  }
  window.addEventListener('pagehide',pause)
  document.addEventListener('visibilitychange',()=>document.hidden?pause():warm())
  warm()
 }
 return {setup,speak,speakParts,recognize,selfTest,stopPreview,nativeResult,get recognizing(){return nativeJobs.size>0}}
}
