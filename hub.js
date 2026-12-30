// In-process foreground assistant. Capture, networking, and playback never
// overlap. The standby detector can only transition to a fresh local capture.
;(()=>{
 const standalone=window.kohakuLocal
 let muse=null
 const store=hubStore(prefs,!!standalone),body=document.body
 window.roomReminder=()=>{
  const a=store.state.alerts.find(x=>x.kind!=='timer'&&x.at>Date.now())
  return a?{stamp:stamp(new Date(a.at)),body:a.label}:null
 }
 let turnsLeft=0,sessionDeadline=0
 let page='alerts',job=null,source=null,node=null,stream=null,openingWake=false,listen=null,sequence=0
 let alertItem=null,ringTimer=0,ignoreUntil=0,reader=null,lastTip='',tipUntil=0
 const enabled=()=>phase==='off'&&body.classList.contains('hubHome')
 const visible=()=>enabled()&&!document.hidden&&!muse?.live()&&!document.querySelector('dialog[open]')
 const cloudOK=()=>!standalone&&$('hubCloud').checked&&useStored()
 const canListen=()=>!!standalone||cloudOK()
 const wakeOK=()=>$('hubWake').checked&&!hardwareMuted
 const settings=['hubCloud','hubWake','hubFollow','hubSpeak','hubReturn','voiceCues','voiceEdge']
 const silenceLeft=()=>listen&&!listen.detector.active?Math.max(0,Math.ceil((listen.until-Date.now())/1000)):0
 const speakingReply=()=>job?.state==='こはくが話しています'
 function endListen(message='待機に戻りました'){
  sessionDeadline=0
  stopTurn();voiceCue('end');note(message,2400)
 }
 function followCount(){
  const minutes=Number($('followLimit').value)
  sessionDeadline=$('hubFollow').checked&&minutes?Date.now()+sessionDuration(minutes):0
  turnsLeft=sessionDeadline?Infinity:5
 }
 function note(t,ms=5000){lastTip=t;tipUntil=Date.now()+ms;paint()}
 function label(id,t){const e=$(id);if(e.textContent!==t)e.textContent=t}
 function paint(){
  if(!enabled()||muse?.live())return
  const now=Date.now()
  const a=store.state.alerts[0]
  const plan=data?.plan?.find(p=>p.stamp>=stamp())
  let next='今日の予定を追加'
  if(a)next=a.kind==='timer'?'タイマー　残り '+store.duration(a.at-now):store.when(a.at)+'　'+a.label
  if(plan&&(!a||new Date(plan.stamp).getTime()<a.at))next=plan.stamp.slice(5).replace('T','　')+'　'+plan.body
  const el=$('hubNext').querySelector('span')
  if(el.textContent!==next)el.textContent=next
  const active=!!(listen||job)
  body.classList.toggle('hubActive',active)
  const btn=$('hubMic')
  btn.classList.toggle('active',active)
  const interrupt=speakingReply()&&canListen()&&!hardwareMuted
  $('stopReply').hidden=!interrupt
  const name=interrupt?'割り込んで話す':job?'停止する':listen?'聞いています ・ 取消':'話しかける'
  signalVoice(job?(speakingReply()?'speaking':'thinking'):listen?'listening':hardwareMuted?'muted':'')
  if(btn.querySelector('span').textContent!==name)btn.querySelector('span').textContent=name
  const waking=wakeOK()&&node&&stream===readyStream
  const waiting=waking&&context?.state==='running'
  const left=silenceLeft()
  const hint=(interrupt?'割り込んで話す':job?.state)||(hardwareMuted?'本体のマイクはオフ':listen?'聞いているよ'+(left?' ・ '+left+'秒':''):tipUntil>now?lastTip:
    waking&&!waiting?'待機を開始する':
    waiting?(canListen()?'「ねぇ、こはく」と呼んでね':'「ねぇ、こはく」を試す'):
    wakeOK()&&!readyStream&&!opening?'会話用マイクをオンにする':
    wakeOK()?'呼びかけを準備中':canListen()?'話しかける':'声で呼ぶ設定')
  label('hubInfo',hint)
  label('voiceHint',hint)
  $('voiceHome').classList.toggle('hearing',!!listen)
  $('voiceHome').classList.toggle('working',!!job)
  $('voiceAction').setAttribute('aria-label',hint)
  $('voiceNext').hidden=!pendingReport&&!a
  if(pendingReport||a)label('voiceNext',pendingReport?'調べものが終わったよ　›':next)
 }
 function detach(){
  sequence++;listen=null
  if(node){node.port.onmessage=null;node.port.close();node.disconnect()}
  source?.disconnect();source=null;node=null;stream=null
 }
 function stopTurn(keepPose=false){
  sessionDeadline=0
  detach()
  if(job){
   job.controller.abort()
   if(reader)resetReader(reader)
   clearInterval(job.meter);job=null
   window.voiceCall=window.voiceBusy=window.speakingNow=window.userSpeaking=false;window.voiceJaw=0
   if(keepPose!==true)livePose.stop()
  }
  ignoreUntil=performance.now()+550
  paint()
 }
 const tone=voiceTone
 function capture(follow=false,fromService=false,askMuse=false){
  if(!node||!visible()||!canListen()||job||hardwareMuted)return
  if(!follow)followCount()
  const timeout=Number($(follow?'followSilence':'listenLimit').value)*1000
  const own=listen={until:Math.min(sessionDeadline||Infinity,Date.now()+timeout),start:Date.now()}
  own.detector=new Endpoint(true,audio=>{
   if(listen!==own||!visible()||!canListen()||hardwareMuted)return
   if(sessionDeadline&&Date.now()>=sessionDeadline){endListen('会話時間の上限です');return}
   listen=null;voiceCue('sent');run('',audio,'',askMuse)
  })
  ignoreUntil=performance.now()+(fromService?100:follow?300:240)
  if(!follow){voiceCue('ready');livePose.play({gesture:'listen',expression:'smile'},.7)}
  paint()
 }
 async function attach(tap,follow=false,askMuse=false){
  if(!visible()||job||hardwareMuted||(tap?!canListen():!wakeOK()))return
  if(tap)unlock()
  if(openingWake)return
  if(node&&stream===readyStream&&context.state==='running'){if(tap)capture(follow,false,askMuse);return}
  if(!tap&&!readyStream)return
  detach()
  const seq=sequence
  openingWake=true
  try{
   unlock()
   const s=tap?await prepareMic():readyStream
   if(!s||!context?.audioWorklet)throw Error()
   if(!micModule){
    const url=URL.createObjectURL(new Blob([voiceWorklet],{type:'text/javascript'}))
    micModule=context.audioWorklet.addModule(url).finally(()=>URL.revokeObjectURL(url)).catch(err=>{micModule=null;throw err})
   }
   await micModule
   if(seq!==sequence||s!==readyStream||job||!visible())return
   stream=s;source=context.createMediaStreamSource(s)
   node=new AudioWorkletNode(context,'room-mic',{numberOfInputs:1,numberOfOutputs:0})
   const wake=new Endpoint(false,audio=>{
    if(!wakeOK()||!wakeDetected(audio))return
    showTools(false)
    if(canListen()){capture();return}
    // The local test uses a bundled phrase. Do not capture a follow-up.
    ignoreUntil=performance.now()+2300
    replyLine('はーい！ 呼んだ？',3200)
    livePose.play({gesture:'nod',expression:'smile'},.8)
    if(sound&&$('hubSpeak').checked&&!inQuiet()){
     stop()
     voices.wake=instant['はーい'][isIro()?$('timbre').value:'IroA']||instant['はーい'].IroA
     playSegments('はーい！','wake',playback,true).catch(()=>stop())
    }
   })
   node.port.onmessage=e=>{
    if(wakePending&&seq===sequence)pickUpWake(e.data.samples)
    if(seq!==sequence||!visible()||job||hardwareMuted||speaking||preparing||performance.now()<ignoreUntil||(listen?!canListen():!wakeOK())||stream!==readyStream){wake.reset();listen?.detector.reset();return}
    if(listen){
     const detector=listen.detector
     detector.feed(e.data.samples)
     // Never execute a truncated command. Exclude trailing silence while the endpoint settles.
     if(standalone&&(detector.audio.length-detector.quiet)*e.data.samples.length>16000*8){
      endListen('8秒以内で話してね。')
     }
    }
    else if(wakeOK())wake.feed(e.data.samples)
   }
   source.connect(node);node.port.postMessage(1)
   if(tap)capture(follow,false,askMuse)
  }catch{detach();note('マイクの許可と接続を確認してください。')}
  finally{openingWake=false;paint()}
 }
 function pcmBase64(audio){
  const b=new Uint8Array(audio.length*2),v=new DataView(b.buffer)
  for(let i=0;i<audio.length;i++)v.setInt16(i*2,Math.round(Math.max(-1,Math.min(1,audio[i]))*32767),true)
  let s=''
  for(let i=0;i<b.length;i+=8192)s+=String.fromCharCode(...b.subarray(i,i+8192))
  return btoa(s)
 }
 function pcmBase64Int16(samples){
  const b=new Uint8Array(samples.buffer,samples.byteOffset,samples.byteLength)
  let s=''
  for(let i=0;i<b.length;i+=8192)s+=String.fromCharCode(...b.subarray(i,i+8192))
  return btoa(s)
 }
 function prepareSpeechAudio(audio,maxSamples=16000*8){
  const pad=Math.min(3200,Math.max(0,Math.floor((maxSamples-audio.length)/2)))
  const len=Math.min(audio.length,maxSamples-pad*2)
  let peak=0
  for(let i=0;i<len;i++){const v=Math.abs(audio[i]);if(v>peak)peak=v}
  const gain=peak>=.015&&peak<.5?Math.min(4.5,.75/peak):1
  const out=new Int16Array(len+pad*2)
  for(let i=0;i<len;i++)out[pad+i]=Math.round(Math.max(-1,Math.min(1,audio[i]*gain))*32767)
  return out
 }
 function splitSpeech(text){
  if(muse?.sentences)return muse.sentences(text)
  const clean=String(text).replace(/[\x00-\x08\x0b-\x1f]/g,' ').trim()
  const result=[]
  let block=''
  for(const ch of Array.from(clean)){
   block+=ch
   const n=Array.from(block).length
   if(n>=62||n>=(result.length?18:10)&&/[。！？!?\n]/u.test(ch)||n>=42&&/[、,， ]/u.test(ch)){
    if(block.trim())result.push(block.trim())
    block=''
   }
  }
  if(block.trim())result.push(block.trim())
  return result
 }
 function step(work,state){
  if(work!==job)throw Error('中止')
  work.state=state;paint()
 }
 async function say(work,text){
  if(work!==job)return
  recordCaption('assistant',text)
  const display=()=>replyLine(text,Math.max(6000,Math.min(24000,text.length*180)))
  const act={avatar:$('aiMotion').checked,motionStyle:$('motionStyle').value,act:newAct()}
  if(act.avatar&&livePose.valid(work.pose))act.act.pose=work.pose
  if(!$('hubSpeak').checked||!sound||(!standalone&&(iroState!=='ready'||!context||context.state!=='running'))){
   display();startAct(act.act,act,text);return
  }
  if(standalone){
   step(work,'声を準備中')
   let lastShown=''
   try{
    const parts=splitSpeech(text)
    await standalone.speakParts(parts,work.controller.signal,(part,idx)=>{
     if(work!==job)return
     lastShown=part
     step(work,'こはくが話しています')
     replyLine(part,0)
     if(idx===0)startAct(act.act,act,text)
     window.voiceCall=true
    })
    if(work===job&&lastShown)replyLine(lastShown,7000)
   }catch{
    if(work===job){display();work.warning='音声を再生できないため文字で表示しました'}
   }
   return
  }
  const voice=isIro()?$('timbre').value:'IroA'
  if(!reader||reader.voice!==voice){
   if(reader)resetReader(reader,true)
   reader=makeReader(voice)
  }
  const r=reader
  step(work,'声を準備中')
  if(captionMode()==='early')display()
  const buf=new Float32Array(1024)
  r.hubProgress=(stage,n,total)=>{if(job===work&&!work.meter)step(work,stageText(stage,n,total))}
  r.onFirst=()=>{
   if(work!==job)return
   step(work,'こはくが話しています')
   if(captionMode()==='start')display()
   startAct(act.act,act,text)
   window.voiceCall=true
   work.meter=setInterval(()=>{
    window.voiceJaw=Math.min(1,rmsOf(r.analyser,buf)*10)
    window.speakingNow=window.voiceJaw>.05
    animateTurn(act,window.voiceJaw,window.speakingNow,Date.now())
   },32)
  }
  try{
   let rest=text
   while(rest&&work===job){
    const n=phraseEnd(rest,true)||Math.min(rest.length,120)
    const part=rest.slice(0,n).trim();rest=rest.slice(n)
    if(part&&/[\p{L}\p{N}]/u.test(part))await synthLine(r,part,r.controller.signal)
    if(job!==work)return
    if(captionMode()==='ready')display()
   }
   while(job===work&&r.sources.size)await new Promise(resolve=>setTimeout(resolve,45))
  }catch{if(work===job){resetReader(r);display();work.warning='音声を再生できないため文字で表示しました'}}
 }
 async function run(input,audio,picture='',askMuse=false){
  if(!visible()||job||(!audio&&!input.trim()))return
  if(!audio)sessionDeadline=0
  unlock();detach();stop()
  const work=job={controller:new AbortController(),state:'確認中'}
  window.voiceBusy=true
  let id='',line=input.trim(),again=false
  const post=async(path,args)=>{
   if(!cloudOK()||job!==work)throw Error('常駐設定から音声認識と AI 会話を有効にしてください。')
   if(!id)id=await apiPost('register',{saved:true},work.controller.signal)
   if(!/^[0-9a-f]{48}$/.test(id)||job!==work)throw Error('接続先を確認してください。')
   const s=await apiPost(path,{id,...args},work.controller.signal)
   if(work!==job)throw Error('中止')
   return s.trim()
  }
  try{
   const sendAudio=!!(audio&&muse?.audio())
   if(audio&&!sendAudio){
    step(work,'音声を文字にしています')
    if(standalone){
     if(audio.length>16000*8)throw Error('8秒以内で話してね。')
     const samples=prepareSpeechAudio(audio,16000*8)
     line=(await standalone.recognize(samples,work.controller.signal)).trim()
    }else line=await post('transcribe',{pcm:pcmBase64(audio)})
    if(!line||/^(ご視聴ありがとうございました|字幕をご覧いただきありがとうございました)[。！]*$/.test(line))throw Error('聞き取れませんでした。')
   }
   step(work,'内容を確認中')
   recordCaption('user',sendAudio?'（音声で Muse に質問）':line)
   if(/^(またね|待機に戻って|会話終了|もういいよ|さようなら)[。！]*$/.test(line)){replyLine('またね！');recordCaption('assistant','またね！');return}
   if((!standalone||muse?.photos())&&!picture&&/^(これを?見て|これなに|これ何)[！？?。]*$/.test(line)){
    work.openPhoto=true;return
   }
   const topic=!picture&&line.match(/^(.{2,160}?)(?:を|について)?(?:調べておいて|調べといて)[。！]*$/)
   if(!standalone&&topic){work.openResearch=topic[1];return}
   if(!picture&&/^(?:今日は静かにして|今日は話しかけないで)[。！]*$/.test(line)){
    journal.db.rest=journal.future(Date.now(),1,8);journal.save();replyLine('うん、今日は静かにしているね。');return
   }
   if(!picture&&/^(?:明日また聞いて|また明日|この話はおしまい)[。！]*$/.test(line)&&activeTopic){finishTopic(line.includes('明日'));return}
   if(!picture&&/^(?:メニューを?開いて|設定を?開いて|手帳を?開いて)[。！]*$/.test(line)){
    work.openMenu=line;return
   }
   hideTopic()
   const route=muse?.route(line,sendAudio,picture,askMuse)
   if(route){
    if(route.kind==='call'){work.openMuseCall=true;return}
    if(route.kind==='next'){work.askMuse=true;return}
    work.muse=true
    step(work,'Muse に聞いています')
    if($('aiMotion').checked&&$('motionStyle').value!=='manual')livePose.play({expression:'thinking',gesture:'up'},.48)
    const reply=await muse.ask(route,sendAudio?pcmBase64Int16(prepareSpeechAudio(audio,16000*8)):picture,work.controller.signal)
    if(work!==job)return
    work.pose=muse.pose(reply)
    await say(work,reply)
    again=!!audio&&muse.primary()&&turnsLeft>0&&$('hubFollow').checked&&!work.warning&&(!sessionDeadline||Date.now()<sessionDeadline)
    return
   }
   let text=picture?null:await window.echoCommand?.(line,work.controller.signal)
   if(work!==job)return
   if(!picture&&text==null)text=store.local(line,{...roomWeather.summary(),plans:data?.plan||[],offline:!!standalone})
   if(standalone&&text===null&&window.echoOnline?.enabled?.()&&(!muse||muse.openAI())){
    step(work,'返事を考えています')
    text=(await window.echoAnswer?.(line,work.controller.signal))??null
    if(work!==job)return
   }
   if(text===null){
    if(!cloudOK()&&auto()&&journal.guess(line,Date.now())&&!journal.sensitive(line)){
     const entry=learnFrom(line,{})
     if(entry){await say(work,entry.question?'そうなんだ。応援しているよ！':'うん、覚えておくね。');return}
    }
    if(standalone){
     await say(work,'時刻、予定、タイマー、メモなどを頼んでね。')
     return
    }
    if(!cloudOK()){openBook('settings');label('bookStatus','自由会話には保存済みキーと AI の有効化が必要です。');$('hubText').value=line;return}
    step(work,'返事を考えています')
    if($('aiMotion').checked&&$('motionStyle').value!=='manual')livePose.play({expression:'thinking',gesture:'up'},.48)
    const learn=auto()&&!picture&&!journal.sensitive(line)
    const facts=picture?'':JSON.stringify({memory:store.state.facts.slice(0,12).map(x=>x.slice(0,100)),recent:store.state.history.slice(-4),...(auto()?journal.context(line):{})})
    const answer=JSON.parse(await post('ask',{line,facts,time:stamp(),learn,picture}))
    text=typeof answer.reply==='string'?answer.reply.trim():''
    work.pose={expression:answer.expression,gesture:answer.gesture,next_gesture:answer.next_gesture}
    if(!picture)work.proposal=proposal(answer)
    if(!text)throw Error('応答を取得できませんでした。接続先を更新してください。')
    if(learn&&auto())learnFrom(line,answer)
    if(!picture&&!journal.sensitive(line))store.commit(s=>{s.history.push({user:line.slice(0,200),reply:text.slice(0,240)});s.history=s.history.slice(-4)})
   }
   if(id){forget(id);id=''}
   step(work,'返事を準備中')
   await say(work,text)
   if(work===job&&work.proposal)confirmAction(work.proposal)
   again=!!audio&&turnsLeft>0&&$('hubFollow').checked&&!work.warning&&!work.proposal&&(!sessionDeadline||Date.now()<sessionDeadline)
  }catch(e){if(work===job)work.warning=e.message||'接続を確認してください。'}
  finally{
   if(id)forget(id)
   if(work===job){
    clearInterval(work.meter);job=null
    window.voiceCall=window.voiceBusy=window.speakingNow=false;window.voiceJaw=0
    ignoreUntil=performance.now()+550
    if(work.warning)note(work.warning,9500)
    if(work.openMenu){
     if(work.openMenu.startsWith('設定'))openBook('settings')
     else if(work.openMenu.startsWith('手帳')&&!standalone)openDiary()
     else showTools(true)
    }
    if(work.openPhoto)photo('')
    if(work.openMuseCall){muse.startCall();return}
    if(work.askMuse){muse.askNext();return}
    if(work.openResearch){$('researchTopic').value=work.openResearch;openDiary('work')}
    if(again&&visible()&&readyStream&&canListen()&&!hardwareMuted){
     turnsLeft--
     await attach(true,true)
    }else{sessionDeadline=0;if(audio)voiceCue('end')}
    paint()
   }
  }
 }
 function proposal(a){
  const names={facts:'記憶',shopping:'買い物',todos:'タスク',reminder:'予定',alarm:'アラーム'}
  if(!Object.prototype.hasOwnProperty.call(names,a.action)||typeof a.value!=='string'||!a.value.trim()||a.value.length>100)return null
  const timed=['reminder','alarm'].includes(a.action)
  const at=timed?new Date(a.at):null
  if(timed&&(!Number.isFinite(+at)||stamp(at)!==a.at||at<=Date.now()))return null
  return {kind:a.action,text:a.value.trim(),at,title:names[a.action]}
 }
 function confirmAction(item){
  label('proposalTitle',item.title+'に追加しますか？')
  label('proposalText',(item.at?store.when(item.at)+'　':'')+item.text)
  $('proposal').showModal()
  $('proposalAdd').onclick=()=>{
   try{
    roomLine(item.at?store.add(item.kind,item.text,+item.at,Date.now()):store.remember(item.kind,item.text))
   }catch(e){note(e.message)}
   $('proposal').close();paint()
  }
 }
 $('proposalCancel').onclick=()=>$('proposal').close()
 let meterTimer,levelSource
 function closeCheck(){
  clearInterval(meterTimer)
  levelSource?.disconnect();levelSource=null
  $('hubPreview').srcObject=null;$('hubLevel').value=0
 }
 $('hubTone').onclick=()=>{unlock();tone(523,.06);tone(784,.31)}
 $('hubHardware').ontoggle=()=>{
  closeCheck()
  if(!$('hubHardware').open||!$('hubBook').open||page!=='settings')return
  unlock()
  const v=inputDevices.cam.video
  if(v)$('hubPreview').srcObject=v.srcObject
  label('hubHardwareInfo',(v?.videoWidth?'映像 '+v.videoWidth+' × '+v.videoHeight:'映像なし')+(readyStream?' ／ マイク入力':' ／ マイクなし'))
  if(!readyStream||!context)return
  const analyser=context.createAnalyser()
  analyser.fftSize=1024
  const buf=new Float32Array(1024)
  levelSource=context.createMediaStreamSource(readyStream);levelSource.connect(analyser)
  meterTimer=setInterval(()=>{$('hubLevel').value=Math.min(1,rmsOf(analyser,buf)*15)},90)
 }
 function hideCheck(){closeCheck();$('hubHardware').open=false}
 $('hubBook').addEventListener('close',()=>{hideCheck();clearSetup()})
 document.addEventListener('visibilitychange',()=>{if(document.hidden)hideCheck()})
 // VOICE_HOME
 function showRows(){
  const list=$('bookList');list.replaceChildren()
  const row=(text,action,fn)=>{
   const div=document.createElement('div'),p=document.createElement('span'),b=document.createElement('button')
   div.className='bookRow';p.textContent=text;b.textContent=action
   b.onclick=()=>{try{fn();showRows();paint()}catch(e){label('bookStatus',e.message)}}
   div.append(p,b);list.append(div)
  }
  store.state[page].forEach((item,i)=>{
   const name=page==='alerts'?store.when(item.at)+'　'+item.label:item
   row(name,['shopping','todos'].includes(page)?'完了':'削除',()=>store.commit(s=>s[page].splice(i,1)))
  })
  if(!list.children.length)list.textContent='まだありません'
  if(page==='facts'&&store.state.history.length){
   row('最近の AI 会話（最大4往復）','履歴を消す',()=>store.commit(s=>s.history=[]))
   for(const x of store.state.history.slice().reverse()){
    const p=document.createElement('p');p.textContent='あなた　'+x.user+' ／ こはく　'+x.reply;list.append(p)
   }
  }
 }
 function openBook(name){
  if(name==='settings'&&window.openUnifiedSettings){
   if(job?.first||standalone&&job)stopTurn()
   detach()
   window.openUnifiedSettings('voice')
   return
  }
  if(standalone&&name!=='alerts'&&name!=='settings')name='alerts'
  if(job?.first||standalone&&job)stopTurn()
  $('openDays').hidden=name!=='facts'
  hideCheck();page=name;detach()
  if(!$('hubBook').open)$('hubBook').showModal()
  $('hubBook').scrollTop=0
  const opt=name==='settings',timed=name==='alerts'
  $('hubOptions').hidden=!opt;$('bookPage').hidden=opt
  label('bookStatus','')
  for(const b of $('bookTabs').children)b.setAttribute('aria-pressed',String(b.dataset.page===name))
  $('hubBook').classList.toggle('voiceSetup',opt)
  label('bookTitle',opt?'声で呼ぶ設定':standalone?'タイマー・予定':'こはくのノート')
  if(opt){updateSettings();return}
  clearSetup()
  $('bookItem').value=''
  $('bookItem').placeholder=({alerts:'予定の内容',facts:'覚えてほしいこと',shopping:'買うもの',todos:'やること'})[name]
  $('bookWhen').hidden=$('timerPresets').hidden=!timed
  $('bookAt').value=stamp(new Date(Date.now()+3600000))
  label('bookTip',timed?'こはくを開いたまま使ってね。終了中・スリープ中は鳴りません。':name==='facts'?(standalone?'この端末に保存します。':'この端末に保存します。自由会話には新しい記憶12件と直近4往復を使用します。'):'この端末に保存します。終わったら完了を押してね。')
  showRows()
 }
 function timerChange(fn){
  try{label('bookStatus',fn());showRows();paint()}catch(e){label('bookStatus',e.message)}
 }
 for(const b of document.querySelectorAll('#bookTabs button,#shortcuts [data-page]'))b.onclick=()=>openBook(b.dataset.page)
 $('hubSettings').onclick=()=>openBook('settings')
 $('echoSettings').hidden=typeof Kohaku==='undefined'
 $('echoSettings').onclick=()=>window.echoPanel?.()
 $('hubNext').onclick=()=>openBook('alerts')
 $('bookClose').onclick=()=>$('hubBook').close()
 for(const b of $('timerPresets').children)b.onclick=()=>timerChange(()=>{
  const now=Date.now()
  return store.add('timer','タイマー',now+Number(b.dataset.sec)*1000,now)
 })
 $('bookSave').onclick=()=>timerChange(()=>{
  const item=$('bookItem').value.trim(),kind=$('bookKind').value
  const message=page==='alerts'?store.add(kind,item||(kind==='alarm'?'アラーム':'予定'),new Date($('bookAt').value).getTime(),Date.now()):store.remember(page,item)
  $('bookItem').value=''
  return message
 })
 $('bookItem').onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)$('bookSave').click()}
 for(const [id,value] of Object.entries({listenLimit:'9',followSilence:'15',followLimit:'0'})){
  const el=$(id),key=(standalone?'local.':'linked.')+id
  el.value=Array.from(el.options).some(o=>o.value===prefs[key])?prefs[key]:value
  el.onchange=()=>{try{prefs[key]=el.value}catch{}}
 }
 for(const id of settings){
  const el=$(id)
  if(standalone&&id==='hubCloud'){el.checked=false;continue}
  const key=standalone&&id==='hubFollow'?'localFollow':id
  el.checked=prefs[key]==='yes'||(prefs[key]===undefined&&['hubWake','hubFollow','hubSpeak','voiceCues','voiceEdge'].includes(key))
  el.onchange=()=>{
   if(id==='hubCloud'&&!el.checked){stopTurn();cancelProbe()}
   if(id==='hubWake'){
    if(el.checked&&!readyStream)prepareMic()
    window.syncAssistantWake()
   }
   if(id==='hubFollow')$('followOptions').hidden=!el.checked
   try{prefs[key]=el.checked?'yes':'no'}catch{label('bookStatus','設定はこの画面を閉じるまで有効です。')}
   updateSettings()
  }
 }
 $('followOptions').hidden=!$('hubFollow').checked
 function switchMode(hub){
  if(!hub)restoreWake=!!(readyStream||opening)
  stopTurn();endDemo()
  body.classList.toggle('hubHome',hub)
  $('callHome').scrollTop=0
  if(hub){showTools(false);if(wakeOK()&&restoreWake)prepareMic();paint()}
 }
 $('hubTalk').onclick=()=>switchMode(false)
 $('backHome').onclick=()=>switchMode(true)
 $('hubKeySetup').onclick=()=>{$('hubBook').close();switchMode(false);if(!standalone)$('talkToggle').click()}
 $('eraseWake').onclick=()=>{
  try{delete prefs.wakeVoice;$('eraseWake').hidden=true}
  catch{label('bookStatus','旧版の登録データを削除できませんでした。')}
 }
 $('hubMic').onclick=()=>{
  if(speakingReply()&&canListen()&&!hardwareMuted){
   const deadline=sessionDeadline,remaining=turnsLeft
   stopTurn();clearReplyText()
   if(deadline){sessionDeadline=deadline;turnsLeft=remaining}
   attach(true,!!deadline)
   return
  }
  if(job||listen){endListen();return}
  if(hardwareMuted){roomLine('本体上部のボタンでマイクをオンにしてね。');return}
  if(!canListen()){openBook('settings');return}
  attach(true)
 }
 $('stopReply').onclick=()=>endListen()
 $('hubSend').onclick=()=>{
  const q=$('hubText').value
  if(!q.trim()||job)return
  $('hubText').value='';run(q,null)
 }
 $('hubText').onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)$('hubSend').click()}
 $('devices').addEventListener('click',()=>{if(enabled())stopTurn()},true)
 document.addEventListener('visibilitychange',()=>{if(document.hidden&&enabled())stopTurn()})
 window.addEventListener('pagehide',stopTurn)
 const ring=$('hubRing')
 function dismiss(snooze){
  if(!alertItem)return
  try{
   store.commit(s=>{
    const a=s.alerts.shift()
    if(snooze){a.at=Date.now()+300000;s.alerts.push(a);s.alerts.sort((a,b)=>a.at-b.at)}
   })
  }catch(e){label('alarmText',e.message);return}
  clearInterval(ringTimer);alertItem=null;ring.close();paint()
  if($('hubBook').open&&page==='alerts')showRows()
 }
 $('ringStop').onclick=()=>dismiss(false)
 $('snooze').onclick=()=>dismiss(true)
 ring.oncancel=e=>{e.preventDefault();dismiss(false)}
 function alarms(){
  if(document.hidden||alertItem)return
  const first=store.state.alerts[0]
  if(!first||first.at>Date.now())return
  muse?.hangup()
  if(enabled())stopTurn()
  alertItem=first
  label('alarmText',store.when(first.at)+'　'+first.label)
  ring.showModal()
  livePose.play({expression:'smile',gesture:'bounce'})
  let n=0
  const chime=()=>{
   if(++n>12){clearInterval(ringTimer);return}
   if(document.hidden||liveTalk()||(!sound&&first.kind==='reminder')||(inQuiet()&&first.kind==='reminder'))return
   tone(784);tone(988,.23);tone(1175,.46)
  }
  chime();ringTimer=setInterval(chime,2400)
 }
 // COMPANION
 window.hubReturnToRoom=()=>{
  if(auto()&&journal.next(Date.now(),Number($('daily').value)))return true
  if(!visible()||job||listen||inQuiet()||!$('hubReturn').checked)return false
  roomLine('おかえり！ '+store.local('今日の予定',{plans:data?.plan||[]}),9500)
  livePose.play({expression:'smile',gesture:'lean',next_gesture:'wink'})
  return true
 }
 body.classList.add('hubHome')
 function tickHub(){
  alarms()
  if(!enabled()){if(node)detach();return}
  pickUpWake()
  if(sessionDeadline&&Date.now()>=sessionDeadline&&(job||listen)){endListen('会話時間の上限です');return}
  if(body.classList.contains('toolsOpen')&&visible()&&!job&&!listen&&!$('hubText').value&&Date.now()-lastTouch>30000)showTools(false)
  dailyTick()
  if(!visible()||job||(listen?!canListen():!wakeOK())||stream&&stream!==readyStream){
   if(node)detach()
  }else if(listen){
   if(Date.now()>=listen.until&&!listen.detector.active)endListen()
  }else if(wakeOK()&&!node&&readyStream&&!openingWake)attach(false)
  else if(node&&!wakeOK())detach()
  paint()
 }
 setInterval(tickHub,500);paint()
})()
