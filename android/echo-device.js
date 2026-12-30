// Keep voice actions anchored. A passing mention in a free-form question
// must not change a system setting or trigger a remote command.
function echoAction(raw){
 let text=String(raw).normalize('NFKC').replace(/[\s、,。!？?]/gu,'')
  .replace(/^(?:ね[ぇえー]*)?こはく/,'').replace(/(?:お願い(?:します)?|ください|下さい|ちょうだい|くれる|ですか|だよ|ね)$/,'')
  .replace(/^おんりょう/,'音量').replace(/^ボリュウム/,'ボリューム')
  .replace(/ぱーせんと|パーセント|パーセントー/g,'%')
 const digits='零一二三四五六七八九'
 function number(s){
  if(/^\d+$/.test(s))return Number(s)
  if(/^(一)?百$/.test(s))return 100
  if(/^[一二三四五六七八九]?十[一二三四五六七八九]?$/.test(s)){
   const [a,b]=s.split('十');return (a?digits.indexOf(a):1)*10+(b?digits.indexOf(b):0)
  }
  if(/^[零一二三四五六七八九]$/.test(s))return digits.indexOf(s)
  return NaN
 }
 if(/^(?:画面の?)?(?:自動調光|明るさの?自動調整)(?:を)?(?:オン|有効|つけて|付けて)(?:にして)?$/.test(text)||
    /^(?:画面の?)?明るさを?自動にして$/.test(text))return ['auto',true]
 if(/^(?:画面の?)?(?:自動調光|明るさの?自動調整)(?:を)?(?:オフ|無効|切って|止めて)(?:にして)?$/.test(text))return ['auto',false]
 if(/^(?:今の?)?(?:本体|端末|こはく|システム)(?:の)?(?:調子|状態|ステータス|稼働状況)(?:は|を?教えて|どう|はどう|を?確認)?$/.test(text))return ['health']
 if(/^(?:今の?)?(?:マイク|呼びかけ)(?:の状態|は|使える|は使える|はオン|はオフ|聞こえる|は聞こえる|の状態は|の状態を教えて)$/.test(text))return ['mic']
 if(/^(?:今の?)?(?:メモリ|メモリー)(?:の空き|残り|の残り|は|の空きは|はあとどれくらい)?$/.test(text))return ['ram']
 if(/^(?:今の?)?(?:ネット|インターネット|Wi-Fi|ワイファイ)(?:の状態|は|に?つながってる|に?繋がってる|は使える|はつながってる)$/.test(text))return ['network']
 if(/^(?:今の?)?(?:画面の?)?明るさ(?:は|を教えて|は何%|は何パーセント)?$/.test(text))return ['brightness']
 if(/^(?:今の?)?(?:音量|ボリューム)(?:は|を教えて|は何%|は何パーセント)?$/.test(text))return ['volume']
 if(/^(?:画面|明るさ)(?:を)?(?:もう)?(?:少し)?(明るく|暗く)(?:して)?$/.test(text))return ['lightDelta',text.includes('暗く')?-15:15]
 if(/^(?:音|音量|ボリューム)(?:を)?(?:もう)?(?:少し)?(小さく|大きく|上げて|下げて)(?:して)?$/.test(text))return ['volumeDelta',/小さく|下げて/.test(text)?-10:10]
 const m=text.match(/^(?:(?:端末|本体|メディア)の?)?(音量|ボリューム|音|画面の?明るさ|画面|明るさ|輝度)(?:を|は)?([-+.\d一二三四五六七八九十百零]+)%?(?:に|にして|にする|に設定して|に変更して|で|にセットして)?$/)
 if(!m&&/^([\d一二三四五六七八九十百零]+)%(?:に|にして|にする|に設定して|に変更して|にセットして)$/.test(text))return ['incomplete']
 if(!m)return null
 const n=number(m[2])
 if(!(n>=0&&n<=100))return ['invalid']
 return [/音|ボリューム/.test(m[1])?'setVolume':'setLight',n]
}

;(()=>{
 if(typeof EchoDevice==='undefined')return
 const state=()=>JSON.parse(EchoDevice.status()),wake=()=>JSON.parse(Kohaku.wakeSettings())
 let gain=state().gain||0,activeOutput=null
 function updateGain(){
  if(!activeOutput)return
  const {context,level}=activeOutput
  level.gain.setTargetAtTime(10**(gain/20),context.currentTime,.015)
 }
 // One output for voice, separate from other apps, chimes and the system volume.
 window.echoVoiceOutput=ctx=>{
  if(activeOutput?.context===ctx)return activeOutput.level
  const level=ctx.createGain(),limiter=ctx.createDynamicsCompressor()
  limiter.threshold.value=-4;limiter.knee.value=5;limiter.ratio.value=16
  limiter.attack.value=.002;limiter.release.value=.085
  level.gain.value=10**(gain/20)
  level.connect(limiter).connect(ctx.destination)
  activeOutput={context:ctx,level}
  return level
 }
 window.echoDuck=on=>EchoDevice.duck(!!on)
 window.echoAnswer=async(line,signal)=>window.echoOnline?.enabled()?await window.echoOnline.answer(line,signal):null
 let result=null
 const el=id=>document.getElementById(id)
 function show(text){
  if(el('echoPanel')?.open||el('unifiedSettings')?.open)el('echoFeedback').textContent=text
  else if(typeof roomLine==='function')roomLine(text,4500)
 }
 addEventListener('echo-setting-result',e=>{
  if(result)result(e.detail)
  else show(e.detail)
  refresh()
 })
 function brightness(value,signal){
  if(signal?.aborted)return null
  if(!state().write){
   // Returning to the activity cancels an in-flight speech turn. Its completion
   // therefore goes through the native resume event, not the original promise.
   EchoDevice.brightnessPercent(value)
   return '明るさを変えるには、システム設定の変更を許可してね。'
  }
  return new Promise(resolve=>{
   if(result)result('操作を切り替えました。')
   let timer
   const abort=()=>done(null)
   function done(msg){
    if(result!==done)return
    result=null;clearTimeout(timer);signal?.removeEventListener('abort',abort);resolve(msg)
   }
   result=done
   timer=setTimeout(()=>done('明るさを確認できませんでした。'),3000)
   signal?.addEventListener('abort',abort,{once:true})
   EchoDevice.brightnessPercent(value)
  })
 }
 const clamp=n=>Math.max(0,Math.min(100,n))
 function setVolume(value){
  const actual=EchoDevice.volumePercent(value)
  return actual<0?'音量を変更できませんでした。':'音量を'+actual+'パーセントにしたよ。'
 }
 window.echoCommand=async(line,signal)=>{
  if(signal?.aborted)return null
  const action=echoAction(line)
  if(!action)return await window.echoOnline?.local(line,signal)??null
  const [op,value]=action,d=state(),w=wake()
  const mic=w.muted?'マイクはミュート中だよ。':!d.microphone?'マイクを使う許可が必要だよ。':w.enabled?'呼びかけを聞けるよ。':'マイクは使えるよ。呼びかけはオフだよ。'
  switch(op){
   case 'incomplete':return '音量か明るさを最初に言って、もう一度お願い。'
   case 'invalid':return '0から100の間で指定してね。'
   case 'setVolume':return setVolume(value)
   case 'setLight':return brightness(value,signal)
   case 'volumeDelta':return setVolume(clamp(d.volume+value))
   case 'lightDelta':return brightness(clamp(d.brightness+value),signal)
   case 'volume':return '今の音量は'+d.volume+'パーセントだよ。'
   case 'brightness':return '明るさは'+d.brightness+'パーセントだよ。'
   case 'auto':EchoDevice.autoLight(value);return value?(d.light?'部屋の明るさに合わせるね。':'時間に合わせて暗くするね。'):'自動調光を止めたよ。'
   case 'mic':return mic
   case 'network':return d.network?'ネットワークに接続しているよ。':'ネットワークはオフラインだよ。'
   case 'ram':return '空きメモリは'+d.free+'メガバイトだよ。'
   case 'health':return (d.local?'単体モード':'サーバーモード')+'で動いているよ。起動してから'+Math.floor(d.uptime/3600)+'時間'+Math.floor(d.uptime/60)%60+'分。'+mic+'空きメモリは'+d.free+'メガバイトだよ。'
  }
 }

 const box=document.createElement('dialog')
 box.id='echoPanel';box.setAttribute('aria-labelledby','echoTitle')
 box.innerHTML=`
  <header><h2 id="echoTitle">端末と連携</h2><button id="echoDone">完了</button></header>
  <div class="epBody">
   <div class="epCol">
    <label>電源オンで起動<input id="epBoot" type="checkbox"></label>
    <label>ほかのアプリでも待受<input id="epBackground" type="checkbox"></label>
    <button id="epOverlay" hidden>自動で画面を開く許可　›</button>
    <label>自動調光<span id="epLux"></span><input id="epLight" type="checkbox"></label>
    <label>話す間は音楽を下げる<input id="epDuck" type="checkbox"></label>
    <label>こはくの声<select id="epGain"><option value="-6">−6 dB</option><option value="-3">−3 dB</option><option value="0">標準</option><option value="3">＋3 dB</option><option value="6">＋6 dB</option><option value="9">＋9 dB</option></select></label>
   </div>
   <div class="epCol">
    <button id="epOnline">AI・天気・SwitchBot　›</button>
    <label class="epRange">音量<output id="epVolumeN"></output><input id="epVolume" type="range" min="0" max="100" step="1"></label>
    <label class="epRange">明るさ<output id="epBrightN"></output><input id="epBright" type="range" min="0" max="100" step="1"></label>
    <div id="epHealth"></div>
    <div id="echoFeedback" role="status"></div>
   </div>
  </div>`
 document.body.append(box)
 const linkNotice=document.createElement('div')
 linkNotice.id='echoLinkNotice';linkNotice.hidden=true
 linkNotice.innerHTML='<span role="status"></span><button>単体を続ける</button>'
 document.body.append(linkNotice)
 const text=(id,v)=>{el(id).textContent=v}
 let timer,overlayTime=0
 function refresh(){
  if(!box.open&&!el('unifiedSettings')?.open)return
  const d=state(),w=wake()
  el('epBoot').checked=!!w.boot;el('epBackground').checked=!!w.background
  el('epOverlay').hidden=!!w.overlay||(!w.boot&&!w.background)
  el('epLight').checked=!!d.dim;el('epDuck').checked=!!d.duck
  el('epGain').value=String(d.gain||0)
  text('epLux',d.dim?(d.lux>=0?d.lux+' lx':'時刻で調整'):'')
  for(const [id,value] of [['epVolume',d.volume],['epBright',d.brightness]]){
   if(!el(id).matches(':active')){el(id).value=value;text(id+'N',value+'%')}
  }
  text('epHealth',[
   (w.muted?'マイク消音中':d.microphone?w.enabled?'呼びかけオン':'呼びかけオフ':'マイク未許可')+'　'+(d.network?'ネット接続あり':'オフライン'),
   '空き '+d.free+' / '+d.total+' MB　起動 '+Math.floor(d.uptime/3600)+'時間'+(Math.floor(d.uptime/60)%60)+'分',
   'こはく Link　'+d.version
  ].join('\n'))
 }
 window.echoRefresh=refresh
 window.echoPanel=()=>{
  if(box.open)return
  text('echoFeedback','');box.showModal();box.scrollTop=0;refresh()
  timer=setInterval(refresh,2200)
 }
 box.onclose=()=>clearInterval(timer)
 el('echoDone').onclick=()=>box.close()
 el('epOnline').onclick=()=>window.echoOnline?.settings()
 const persist=()=>Kohaku.wakeOptions(el('epBoot').checked,el('epBackground').checked)
 el('epBoot').onchange=el('epBackground').onchange=()=>{persist();setTimeout(refresh,100)}
 el('epOverlay').onclick=()=>{overlayTime=Date.now();Kohaku.wakeOverlay()}
 addEventListener('echo-resumed',()=>{
  if(overlayTime&&Date.now()-overlayTime<120000&&box.open){
   if(wake().overlay){persist();show('画面を自動で開けるようになりました。')}
   else show('許可されなかったので、通知から開きます。')
  }
  overlayTime=0;refresh()
 })
 addEventListener('kohaku-mute',refresh)
 el('epLight').onchange=()=>{EchoDevice.autoLight(el('epLight').checked);setTimeout(refresh,100)}
 el('epGain').onchange=el('epDuck').onchange=()=>{
  gain=Number(el('epGain').value);EchoDevice.audioOptions(gain,el('epDuck').checked);updateGain()
 }
 for(const id of ['epVolume','epBright']){
  el(id).oninput=()=>text(id+'N',el(id).value+'%')
  el(id).onchange=async()=>{
   const value=Number(el(id).value)
   const note=id==='epVolume'?setVolume(value):await brightness(value)
   if(note)show(note)
   refresh()
  }
 }
 function free(){return !document.hidden&&!document.querySelector('dialog[open]')&&!window.echoBusy?.()&&!window.voiceBusy&&!window.speakingNow&&!document.querySelector('textarea:focus,input:focus')}
 let offlineSince=0
 window.echoLinkDown=(reason)=>{
  if(!offlineSince)offlineSince=Date.now()
  if(!free())return
  if(reason==='auth')linkNotice.firstChild.textContent='接続情報を確認してください'
  else linkNotice.firstChild.textContent='サーバーに再接続中'
  linkNotice.lastChild.textContent='単体に切替'
  linkNotice.hidden=false
  if(Date.now()-offlineSince>=10000)EchoDevice.offline()
 }
 window.echoLinkUp=()=>{offlineSince=0;linkNotice.hidden=true}
 linkNotice.lastChild.onclick=()=>{
  if(window.kohakuLocal){EchoDevice.stayLocal();linkNotice.hidden=true}
  else EchoDevice.offline()
 }
 addEventListener('echo-link-state',e=>{
  if(!window.kohakuLocal)return
  if(e.detail==='ready'&&free()){EchoDevice.reconnect();return}
  linkNotice.firstChild.textContent=e.detail==='auth'?'単体で動作中　接続情報を再確認':e.detail==='ready'?'接続復帰　待受時に切替':'単体で動作中　再接続待ち'
  linkNotice.hidden=false
 })
})()
