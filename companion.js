 const journal=companionJournal(prefs), diary=$('diary')
 const wave=waveDetector()
 let activeTopic=null,lastActivity=0,lastTouch=0,idleAt=Date.now()+39000,lastWave=0
 let researchTask=null,reports=[],pendingReport=false,section='days'
 try{reports=JSON.parse(prefs.kohakuReports||'[]')}catch{}
 const auto=()=>$('autoDiary').checked
 const friendly=()=>visible()&&!job&&!listen&&!speaking&&!preparing&&!busy&&!listening&&!demo&&!window.voiceBusy&&!$('hubText').value&&!$('hubText').matches(':focus')
 const notice=t=>label('diaryStatus',t)
 const el=(tag,t)=>{const n=document.createElement(tag);n.textContent=t;return n}
 const button=(parent,name,fn)=>{
  const b=el('button',name);b.onclick=fn;parent.append(b);return b
 }
 const gestures={
  '眠そう':['sleepy','doze'],'穏やか':['neutral','tilt'],'わくわく':['smile','sway'],
  '気になる':['thinking','up'],'寄り添う':['neutral','listen'],'ほっとした':['smile','nod']
 }
 const canMove=()=>$('aiMotion').checked&&$('motionStyle').value!=='manual'&&$('playful').checked
 const nextIdle=()=>{idleAt=Date.now()+($('motionStyle').value==='calm'?95000:42000)+Math.random()*25000}
 function detail(t){return new Date(t).toLocaleString('ja-JP',{month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit',hour12:false})}
 function hideTopic(){activeTopic=null;$('afterTalk').hidden=true}
 function activity(){
  lastTouch=lastActivity=Date.now()
  nextIdle()
 }
 document.addEventListener('pointerdown',activity,true)
 document.addEventListener('keydown',activity,true)
 window.hubMotion=x=>{
  const now=Date.now()
  if(!enabled())return
  lastActivity=now
  if($('waveBack').checked&&wave(now,x)&&friendly()&&canMove()&&!livePose.busy()&&!inQuiet()){
   lastWave=now;livePose.play({expression:'smile',gesture:'wink_right',next_gesture:'nod'},.85)
   nextIdle()
  }
 }
 function learnFrom(line,answer){
  if(!auto())return null
  const entry=journal.learn(line,answer)
  if(entry)note('手帳に残したよ ・ '+entry.kind)
  return entry
 }
 function paintDiary(){
  label('moodButton',journal.mood())
  $('resultChip').hidden=!pendingReport&&!researchTask
  label('resultChip',researchTask?'調べものをしています…　›':'調べものが終わったよ　›')
 }
 async function speakFirst(entry,preview=false){
  if(!friendly())return
  detach();stop()
  const now=Date.now()
  const work=job={controller:new AbortController(),state:preview?'声かけの試聴':'話の続き',first:true,
   pose:{expression:'smile',gesture:'lean',next_gesture:'tilt'}}
  window.voiceBusy=true
  try{
   if(!preview){
    journal.asked(entry,now)
    activeTopic=entry;$('afterTalk').hidden=false
   }
   const text=entry.question
   if(preview||$('readFirst').checked)await say(work,text)
   else{
    roomLine(text,14000)
    if(canMove())livePose.play(work.pose)
   }
  }finally{
   if(job===work){
    stopTurn(true)
    if(!preview)note(wakeOK()&&cloudOK()?'「ねぇ、こはく」で返事してね':'話しかける',10000)
   }
  }
 }
 function dailyTick(){
  const now=Date.now()
  paintDiary()
  if(activeTopic&&now-activeTopic.asked>45000&&!job)hideTopic()
  if(!friendly()||now-lastTouch<3800||now-lastWave<4000||inQuiet()||!$('subtitle').hidden)return
  if(auto()&&now-lastActivity<75000){
   const topic=journal.next(now,Number($('daily').value))
   if(topic){speakFirst(topic);return}
  }
  if(now>=idleAt&&canMove()&&!livePose.busy()){
   nextIdle()
   const [expression,gesture]=gestures[journal.mood()]||gestures['穏やか']
   livePose.play({expression,gesture:Math.random()<.32?'scan':gesture},$('motionStyle').value==='calm'?.38:.64)
  }
 }
 function deferDay(item){
  item.updated=Date.now();item.asked=0;item.due=journal.future(item.updated,1,17);journal.save()
 }
 function finishTopic(later){
  const item=activeTopic
  if(!item)return
  if(job?.first)stopTurn()
  if(later)deferDay(item)
  hideTopic();roomLine(later?'わかった、また明日ね。':'うん。この話はここまでにするね。',4200)
 }
 $('laterDay').onclick=()=>finishTopic(true)
 $('endDay').onclick=()=>finishTopic(false)
 for(const id of ['autoDiary','readFirst','playful','waveBack']){
  const input=$(id)
  input.checked=prefs[id]==='yes'||(id==='playful'&&prefs[id]===undefined)
  input.onchange=()=>{
   prefs[id]=input.checked?'yes':'no'
   if(id==='autoDiary'&&!input.checked){hideTopic();notice('自動記録と参照、声かけを停止しました。')}
   if(id==='readFirst'&&input.checked)notice('周囲に聞こえる場合があります。近くに人がいるときはご注意ください。')
   modes()
  }
 }
 function modes(){
  $('daily').disabled=!auto()
  $('readFirst').disabled=!auto()||$('daily').value==='0'
  label('restDay',journal.db.rest>Date.now()?'声かけを再開':'今日はおやすみ')
 }
 $('daily').value=['0','1','2'].includes(prefs.daily)?prefs.daily:'0'
 $('daily').onchange=()=>{prefs.daily=$('daily').value;modes()}
 $('restDay').onclick=()=>{
  journal.db.rest=journal.db.rest>Date.now()?0:journal.future(Date.now(),1,8)
  journal.save();modes()
 }
 $('wipeDay').onclick=()=>{
  if(!confirm('手帳の思い出をすべて消しますか？ 同期先には次回の同期で反映されます。通常の記憶と会話履歴は「記憶」から消せます。'))return
  for(const e of [...journal.db.entries])journal.remove(e.id)
  journal.db.since=0;journal.save();hideTopic();notice('思い出を消去しました。')
 }
 function memories(){
  const list=$('memories'),rows=journal.db.entries
  list.replaceChildren()
  label('journalTitle',auto()?'こはくは今、'+journal.mood()+'。':'話の続きを、また明日。')
  label('journalSubtitle',auto()?'思い出 '+rows.length+'件 ・ '+($('daily').value==='0'?'自発的な声かけはオフ':'声かけは1日'+$('daily').value+'回まで'):'「記憶の設定」で会話からの自動記録と、声をかける頻度を選べます。')
  if(!rows.length)list.append(el('p','「明日、面接なんだ」と話すと、翌日にこはくが結果を聞けるようになります。デモは保存されません。'))
  for(const e of rows){
   const article=el('article','')
   article.append(el('small',e.kind+'　'+detail(e.at)),el('strong',e.note))
   if(e.question){
    const when=e.asked?'声かけ済み':e.due<Date.now()-604800000?'期限終了':detail(e.due)+' 以降'
    article.append(el('p',when+'　「'+e.question+'」'))
   }
   button(article,'編集',()=>{
    const memo=el('input',''),q=el('input',''),at=el('input','')
    memo.value=e.note;memo.maxLength=100;memo.placeholder='思い出'
    q.value=e.question;q.maxLength=84;q.placeholder='次回聞くこと（空欄で解除）'
    at.type='datetime-local';at.value=stamp(new Date(e.due>Date.now()?e.due:journal.future(Date.now())))
    article.replaceChildren(memo,q,at)
    button(article,'保存',()=>{
     if(!memo.value.trim()||journal.sensitive(memo.value+q.value))return notice('個人情報や秘密を含まない短い内容にしてください。')
     const due=Date.parse(at.value)
     if(q.value.trim()&&!(due>Date.now()))return notice('今より後の時刻を指定してください。')
     Object.assign(e,{note:memo.value.trim(),question:q.value.trim(),due:q.value.trim()?due:0,asked:0,updated:Date.now()})
     journal.save();memories()
    })
    button(article,'取消',memories)
   })
   if(e.question&&!e.asked)button(article,'この話は聞かない',()=>{
    Object.assign(e,{question:'',due:0,updated:Date.now()});journal.save();memories()
   })
   button(article,'削除',()=>{
    if(!confirm('この思い出を削除しますか？ 会話履歴は「記憶」で別に削除できます。'))return
    journal.remove(e.id);hideTopic();memories()
   })
   list.append(article)
  }
 }
 function openDiary(tab='days'){
  if(job?.first)stopTurn()
  if(job){note('返事が終わるか、停止してから開いてね。');return}
  detach();hideTopic()
  if($('hubBook').open)$('hubBook').close()
  if(!diary.open)diary.showModal()
  section=tab;diary.scrollTop=0;notice('')
  for(const b of diary.querySelectorAll('[data-section]')){
   $(b.dataset.section).hidden=b.dataset.section!==tab
   b.setAttribute('aria-pressed',String(b.dataset.section===tab))
  }
  if(tab==='days')memories()
  if(tab==='prefs')modes()
  if(tab==='work'){pendingReport=false;renderReports()}
 }
 for(const b of diary.querySelectorAll('[data-section]'))b.onclick=()=>openDiary(b.dataset.section)
 $('openPrefs').onclick=()=>openDiary('prefs')
 $('openDays').onclick=$('moodButton').onclick=()=>openDiary()
 $('closeDiary').onclick=()=>diary.close()
 $('demoDay').onclick=()=>{
  diary.close();unlock()
  speakFirst({question:'昨日話してた面接、どうだった？ よかったら聞かせて。'},true)
 }
 $('research').onclick=$('resultChip').onclick=()=>openDiary('work')
 function renderReports(){
  const list=$('findings')
  list.replaceChildren()
  $('researchStop').hidden=!researchTask
  $('researchStart').disabled=!!researchTask
  $('researchTopic').disabled=!!researchTask
  label('researchStart',researchTask?'調査中…':'調査を依頼する')
  for(const report of reports){
   const a=el('article','')
   a.append(el('small',detail(report.when)),el('strong',report.topic),el('p',report.text))
   for(const link of report.links||[]){
    if(!/^https:\/\//.test(link.URL))continue
    const u=el('a',link.Title||link.URL)
    u.href=link.URL;u.target='_blank';u.rel='noreferrer noopener'
    if(typeof Kohaku==='undefined')a.append(u)
    else a.append(el('p',(link.Title||'出典')+'\n'+link.URL))
   }
   button(a,'削除',()=>{reports=reports.filter(x=>x!==report);prefs.kohakuReports=JSON.stringify(reports);renderReports()})
   list.append(a)
  }
 }
 $('researchStop').onclick=()=>researchTask?.abort()
 $('researchStart').onclick=async()=>{
  const topic=$('researchTopic').value.trim()
  if(!cloudOK())return notice('常駐設定で AI 会話を有効にしてください。')
  if(topic.length<2||journal.sensitive(topic))return notice('個人情報などを含まない調査内容を指定してください。')
  if(researchTask)return
  researchTask=new AbortController()
  const signal=researchTask.signal
  let id
  renderReports();notice('手帳を閉じてもこはくが調べます。')
  try{
   id=await apiPost('register',{saved:true},signal)
   const result=JSON.parse(await apiPost('explore',{id,line:topic},signal))
   if(!result.text||!result.links?.length)throw Error()
   reports=[{topic,when:Date.now(),text:result.text,links:result.links},...reports].slice(0,8)
   prefs.kohakuReports=JSON.stringify(reports)
   $('researchTopic').value=''
   pendingReport=!(diary.open&&section==='work')
   if(!pendingReport)notice('調査が終わりました。出典も確認してね。')
   else if(friendly()&&!inQuiet()){roomLine('調べものが終わったよ。手帳に置いておくね。');if(canMove())livePose.play({expression:'proud',gesture:'nod'})}
  }catch{
   const msg=signal.aborted?'調査を停止しました。':'調査できませんでした。検索対応の API キーと接続先を確認してください。'
   if(diary.open)notice(msg);else note(msg,15000)
  }finally{
   if(id)forget(id)
   researchTask=null;renderReports();paintDiary()
  }
 }
 $('hubCloud').addEventListener('change',()=>{if(!cloudOK())researchTask?.abort()})
 function snap(){
  const v=inputDevices.cam.video,canvas=$('stillPhoto')
  canvas.width=0;canvas.height=0
  $('sendPhoto').disabled=true
  if(!v?.videoWidth||v.readyState<2)return label('photoWarning','カメラをオンにして、撮り直してください。')
  const scale=Math.min(1,640/Math.max(v.videoWidth,v.videoHeight))
  canvas.width=Math.round(v.videoWidth*scale);canvas.height=Math.round(v.videoHeight*scale)
  canvas.getContext('2d').drawImage(v,0,0,canvas.width,canvas.height)
  label('photoWarning',cloudOK()?'':'常駐設定から AI 会話を有効にしてください。')
  $('sendPhoto').disabled=!cloudOK()
 }
 function photo(text){
  if(job||!visible())return
  detach();$('photoText').value=text
  $('photoAsk').showModal();snap()
 }
 $('cameraAsk').onclick=()=>photo($('hubText').value)
 $('cancelPhoto').onclick=()=>$('photoAsk').close()
 $('photoAsk').onclose=()=>{$('stillPhoto').width=0;$('photoText').value=''}
 $('retakePhoto').onclick=snap
 $('sendPhoto').onclick=()=>{
  const picture=$('stillPhoto').toDataURL('image/jpeg',.82).split(',')[1]
  const line=$('photoText').value.trim()||'これは何かな？'
  $('photoAsk').close()
  if(picture&&cloudOK()){$('hubText').value='';run(line,null,picture)}
 }
 // The server sees a capability and ciphertext, never the AES key.
 const keyField=$('shareKey')
 const asHex=bytes=>Array.from(bytes,x=>x.toString(16).padStart(2,'0')).join('')
 function asBase64(bytes){
  let text=''
  for(let i=0;i<bytes.length;i+=8192)text+=String.fromCharCode(...bytes.subarray(i,i+8192))
  return btoa(text)
 }
 $('newKey').onclick=()=>{
  keyField.value=asHex(crypto.getRandomValues(new Uint8Array(16)))
  keyField.type='text';keyField.select();label('seeKey','隠す')
  notice('閉じる前にコードを控え、同期を押してください。')
 }
 $('seeKey').onclick=()=>{
  keyField.type=keyField.type==='password'?'text':'password'
  label('seeKey',keyField.type==='password'?'表示':'隠す')
 }
 diary.addEventListener('close',()=>{
  keyField.value='';keyField.type='password';label('seeKey','表示')
  $('shareDiary').open=false;activity()
 })
 $('syncNow').onclick=async()=>{
  const code=keyField.value.trim().toLowerCase()
  if(!/^[a-f0-9]{32}$/.test(code))return notice('共有コードは32文字です。')
  $('syncNow').disabled=true
  try{
   const secret=Uint8Array.from(code.match(/../g),x=>parseInt(x,16))
   const box=asHex(new Uint8Array(await crypto.subtle.digest('SHA-256',secret)))
   const key=await crypto.subtle.importKey('raw',secret,'AES-GCM',false,['encrypt','decrypt'])
   const remote=JSON.parse(await apiPost('journal',{box}))
   if(!Number.isSafeInteger(remote.Revision))throw Error()
   let snap={entries:[],tombstones:[]}
   if(remote.Blob){
    const b=Uint8Array.from(atob(remote.Blob),c=>c.charCodeAt(0))
    const json=await crypto.subtle.decrypt({name:'AES-GCM',iv:b.slice(0,12)},key,b.slice(12))
    snap=JSON.parse(new TextDecoder().decode(json))
   }
   const merged=journal.merge(snap)
   const iv=crypto.getRandomValues(new Uint8Array(12))
   const data=new TextEncoder().encode(JSON.stringify(merged))
   const enc=await crypto.subtle.encrypt({name:'AES-GCM',iv},key,data)
   const bytes=new Uint8Array(12+enc.byteLength);bytes.set(iv);bytes.set(new Uint8Array(enc),12)
   const result=JSON.parse(await apiPost('journal',{box,revision:remote.Revision,blob:asBase64(bytes)}))
   if(result.Revision!==remote.Revision+1)throw Error()
   Object.assign(journal.db,journal.merge(merged));journal.save()
   memories();notice('同期しました。思い出 '+journal.db.entries.length+'件')
  }catch{notice('同期できませんでした。接続先を確認してから、もう一度お試しください。')}
  finally{$('syncNow').disabled=false}
 }
 modes();paintDiary()
