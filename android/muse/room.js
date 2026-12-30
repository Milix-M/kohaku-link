// Inserted inside the home assistant, after the camera, turn and wake handlers.
if(standalone&&window.KohakuMuse){
 muse=window.kohakuMuse=(()=>{
  const bridge=window.KohakuMuse
  const panel=$('musePanel'),token=$('museToken'),bar=$('museLive'),card=$('museCard')
  const pending=new Map()
  let seq=0,state={},active=null,expireCard=0,confirmUntil=0
  const send=(verb,data={},signal,id=++seq)=>new Promise((resolve,reject)=>{
   const abort=()=>{bridge.cancel(id);finish({error:'中止'})}
   const finish=result=>{
    clearTimeout(timer);pending.delete(id)
    signal?.removeEventListener('abort',abort)
    if(result.error)reject(Error(result.error))
    else resolve(result.text)
   }
   const timer=setTimeout(abort,verb==='call'?3700000:98000)
   pending.set(id,finish)
   if(signal?.aborted){abort();return}
   signal?.addEventListener('abort',abort,{once:true})
   try{bridge.action(id,verb,JSON.stringify(data))}catch{finish({error:'Muse の接続を確認してください'})}
  })
  addEventListener('muse-reply',e=>pending.get(e.detail.id)?.(e.detail))
  function paintLink(data){
   state=data
   $('museOpen').hidden=!data.available
   $('museOpen').classList.toggle('online',!!data.connected)
   $('museOpen').title=data.connected?'Muse に接続中':'Muse の設定'
   body.classList.toggle('musePhotos',!!(state.paired&&state.available))
   label('museStatus',data.status||(data.paired?'接続を確認中':data.token?'登録の準備ができました':'未接続'))
   $('museSetup').hidden=!!data.paired
   $('museInitial').hidden=!!(data.pairing||data.token)
   $('museWaiting').hidden=!data.pairing
   $('museHelp').hidden=!!data.pairing
   $('museForget').hidden=!!(data.paired||data.pairing||!data.token)
   $('musePair').hidden=!data.token&&!data.pairing&&!token.value
   label('musePair',data.pairing?'受付を終了':'ペアリング開始')
   label('museName',data.name||'')
   $('museAccount').hidden=!data.paired
   if(data.paired||data.token)token.value=''
   $('museProvider').value=data.provider
   $('museOfflineChoice').hidden=!!(data.paired||data.provider==='default')
   $('museOffline').value=data.provider==='openai'?'openai':'local'
   $('museVoice').value=data.voice?'yes':'no'
   $('museVoice').disabled=data.provider!=='muse'
   $('museRemote').checked=!!data.remote
   $('museAgenda').checked=!!data.agenda
   $('museNotify').checked=!!data.notify
   $('museTalk').disabled=$('musePhoto').disabled=$('museNext').disabled=!data.connected
   label('museThread','こはくの会話　'+(data.session||1))
   if(data.paired&&data.provider==='muse')$('hubText').placeholder='Muse に聞く'
   else $('hubText').placeholder='例　3分のタイマー'
  }
  addEventListener('muse-state',e=>{
   paintLink(e.detail)
   if(state.pairing&&!panel.open&&!document.querySelector('dialog[open]'))open()
  })
  function refreshLink(){paintLink(JSON.parse(bridge.state()))}
  const warn=error=>label('museError',error.message||'設定を確認してください')
  const change=(action,values)=>{label('museError','');return send(action,values).catch(warn)}
  function open(){
   if(panel.open||active)return
   if(job||listen){note('会話を終えてから開いてね');return}
   confirmUntil=0;label('museError','');label('museRemove','連携を解除');label('museForget','登録情報を消去')
   refreshLink()
   panel.showModal()
  }
  $('museOpen').onclick=open
  $('museClose').onclick=()=>panel.close()
  panel.onclose=()=>{
   token.value=''
   if(state.pairing)change('cancelPair')
  }
  token.oninput=()=>{$('musePair').hidden=!token.value.trim()&&!state.token}
  $('musePhone').onclick=()=>{panel.close();window.openMusePhone()}
  $('musePair').onclick=async()=>{
   const input=token.value.trim()
   token.value='';token.blur()
   $('musePair').disabled=true
   await change(state.pairing?'cancelPair':'pair',{token:input})
   $('musePair').disabled=false
  }
  $('museReconnect').onclick=()=>change('reconnect')
  $('museNew').onclick=()=>change('new')
  $('museForget').onclick=$('museRemove').onclick=e=>{
   if(Date.now()>confirmUntil){
    confirmUntil=Date.now()+7000
    label(e.target.id,'もう一度押して解除')
    setTimeout(()=>{if(Date.now()>=confirmUntil){label('museForget','登録情報を消去');label('museRemove','連携を解除')}},7100)
    return
   }
   confirmUntil=0
   card.hidden=true
   change('unpair')
  }
  for(const name of ['museProvider','museOffline','museVoice','museRemote','museNotify','museAgenda']){
   $(name).onchange=async()=>{
    await change('options',{provider:$(state.paired?'museProvider':'museOffline').value,voice:$('museVoice').value==='yes',
     remote:$('museRemote').checked,notify:$('museNotify').checked,agenda:$('museAgenda').checked})
    if(state.provider==='openai'&&!window.echoOnline?.enabled())label('museError','「端末・連携設定」で OpenAI のキーを登録し、AI 会話をオンにしてください。')
   }
  }
  $('museLimit').value=prefs.museMinutes||'5'
  $('museLimit').onchange=()=>{try{prefs.museMinutes=$('museLimit').value}catch{}}
  function askNext(){
   if(!state.connected){note('Muse の接続を確認してください');return}
   if(hardwareMuted){note('マイクはオフです');return}
   panel.close();showTools(false);attach(true,false,true)
  }
  $('museNext').onclick=askNext
  $('musePhoto').onclick=()=>{panel.close();photo($('hubText').value)}
  const api={
   store,status:()=>JSON.parse(EchoDevice.status()),volume:value=>EchoDevice.volumePercent(value),
   brightness:async value=>{
    if(!api.status().write)throw Error()
    const result=await window.echoCommand('画面の明るさを'+value+'パーセントにして')
    if(!result?.includes('したよ'))throw Error()
    return api.status().brightness
   },
   weather:line=>window.echoOnline.local(line),
   plans:()=>data?.plan||[],
   show:(text,announce)=>{
    if(!state.notify)throw Error()
    const read=announce&&visible()&&!job&&!listen&&!inQuiet()&&sound&&$('hubSpeak').checked&&!window.voiceBusy
    label('museNote',text);card.hidden=false
    clearTimeout(expireCard);expireCard=setTimeout(()=>{card.hidden=true},60000)
    if(read)announceText(text)
    return {displayed:true,speechRequested:!!read}
   }
  }
  async function announceText(text){
   detach()
   const work=job={controller:new AbortController(),muse:true,pose:pose(text)}
   window.voiceBusy=true
   try{await say(work,text)}catch{}
   finally{if(work===job)stopTurn(true)}
  }
  $('museDismiss').onclick=()=>{card.hidden=true}
  addEventListener('muse-invoke',async e=>{
   const {name,args,id}=e.detail
   try{
    if(document.hidden||paused||!state.available||!state.connected)throw Error()
    const result=await runMuseSkill(name,args,api)
    bridge.complete(id,true,JSON.stringify(result))
   }catch{bridge.complete(id,false,'{}')}
  })
  function pose(line){
   if($('aiMotion').checked&&$('motionStyle').value!=='manual')return musePose(line)
  }
  function route(line,voice,picture,once){
   if(!state.available)return null
   return museRoute(state,line,voice,picture,once)
  }
  function phaseText(text,signal='listening'){
   if(!active)return
   label('musePhase',text)
   signalVoice(signal)
  }
  async function speakCall(c,text,epoch){
   if(c!==active||epoch!==c.epoch)return
   recordCaption('assistant',text)
   const move=pose(text)
   if(!(sound&&$('hubSpeak').checked)){
    replyLine(text,15000)
    if(move)livePose.play(move)
    bridge.played(c.id)
    phaseText('聞いているよ')
    return
   }
   phaseText('声を準備中','thinking')
   c.speaking=true
   let lastShown=''
   try{
    const parts=museSentences(text)
    await standalone.speakParts(parts,c.speech.signal,(part,idx)=>{
     if(c!==active||c.epoch!==epoch)return
     lastShown=part
     replyLine(part,0)
     if(idx===0&&move)livePose.play(move)
     phaseText('話しています','speaking')
     window.voiceCall=true
    })
    if(c===active&&c.epoch===epoch&&lastShown)replyLine(lastShown,8000)
   }catch{if(c===active&&c.epoch===epoch)replyLine(text,20000)}
   finally{
    if(c===active&&c.epoch===epoch){
     c.speaking=false;window.voiceCall=false;window.voiceBusy=true;bridge.played(c.id)
     phaseText('聞いているよ')
    }
   }
  }
  addEventListener('muse-call',e=>{
   const c=active,{id,event,text}=e.detail
   if(!c||id!==c.id)return
   switch(event){
    case 'ready':voiceCue('ready');phaseText('聞いているよ');break
    case 'count':if(!c.speaking)phaseText(text==='0'?'聞いているよ':'あと '+text+' 秒');break
    case 'thinking':if(!c.speaking)phaseText('考えています','thinking');break
    case 'caption':if(!c.speaking&&!(sound&&$('hubSpeak').checked))replyLine(text,9000);break
    case 'say':{
     const epoch=c.epoch
     c.queue=c.queue.then(()=>speakCall(c,text,epoch)).catch(()=>{})
     break
    }
   }
  })
  function hangup(message='通話を終了しました'){
   const c=active
   if(!c)return
   active=null;c.abort.abort();c.speech.abort()
   bar.hidden=true
   body.classList.remove('museCalling','callActive')
   window.voiceBusy=window.voiceCall=window.speakingNow=false;window.voiceJaw=0
   signalVoice('');livePose.stop()
   voiceCue('end');note(message,5000)
   ignoreUntil=performance.now()+750
   if(!paused&&!document.hidden&&c.restore&&!hardwareMuted)prepareMic()
  }
  async function startCall(){
   if(active||job||listen||document.hidden||paused)return
   if(!state.connected||hardwareMuted){note(hardwareMuted?'マイクはオフです':'Muse の接続を確認してください');return}
   panel.close();showTools(false);unlock();clearReplyText()
   const c=active={id:++seq,restore:!!(readyStream||opening||micArmed),abort:new AbortController(),
    speech:new AbortController(),epoch:0,queue:Promise.resolve(),speaking:false}
   detach();stopReady();releaseMic();wakePending=0
   window.voiceBusy=true
   body.classList.add('museCalling','callActive')
   bar.hidden=false;phaseText('接続中…','thinking')
   let message
   try{
    await send('call',{minutes:Number($('museLimit').value)},c.abort.signal,c.id)
    await c.queue
   }catch(e){message=e.message}
   finally{if(active===c)hangup(message)}
  }
  $('museTalk').onclick=startCall
  $('museEnd').onclick=()=>hangup()
  $('museBarge').onclick=()=>{
   const c=active
   if(!c)return
   c.epoch++;c.speech.abort();c.speech=new AbortController();c.speaking=false
   bridge.interrupt(c.id);clearReplyText();phaseText('聞いているよ')
  }
  function pause(){
   token.value=''
   if(panel.open)panel.close()
   if($('photoAsk').open)$('photoAsk').close()
   card.hidden=true;hangup()
   for(const finish of [...pending.values()])finish({error:'中止'})
  }
  addEventListener('pagehide',pause)
  addEventListener('echo-resumed',refreshLink)
  refreshLink()
  return {open,pause,live:()=>!!active,startCall,hangup,askNext,pose,route,
   primary:()=>state.provider==='muse',
   audio:()=>state.available&&state.provider==='muse'&&state.voice,
   photos:()=>state.available&&state.paired,openAI:()=>state.provider==='default'||state.provider==='openai',
   sentences:museSentences,
   ask:(route,media,signal)=>send(route.kind,{text:route.text,media:media||''},signal)
  }
 })()
}
