// Shared by Android and desktop. Search and daily review are local, including
// when AI service is unavailable. Only selected records leave this layer.
function personalMemory(journal,store,prefs){
 const {db,visible,localDay,future,sensitive,clean}=journal
 const allows=k=>prefs[k]!=='no'
 const paused=()=>prefs.memoryPaused==='yes'
 const auto=()=>!paused()&&prefs.autoDiary==='yes'
 const access=()=>({notes:!paused()&&allows('useNotes'),diary:auto()})
 const history=()=>!paused()&&allows('useRecent')
 const profile=()=>paused()||!allows('useProfile')?{}:db.profile
 // A reply may echo a source even if the user's own words didn't name it.
 // Never replay a turn under a narrower set of permissions.
 const scope=()=>[access().notes,auto(),allows('useProfile'),prefs.useSchedule==='yes'].map(Number).join('')
 const dayText=t=>new Date(t).toLocaleDateString('ja-JP',{month:'long',day:'numeric'})
 const short=(s,n=64)=>Array.from(s).length>n?Array.from(s).slice(0,n).join('')+'…':s
 const recent=(a,b)=>b.updated-a.updated
 let trace=[],lastFocus='',focusUntil=0,reason='',cached
 function records(){
  const permission=access()
  return db.entries.filter(e=>visible(e,permission)&&!sensitive(e.note+e.topic+e.question)).sort(recent)
 }
 function clearFocus(){trace=[];lastFocus='';focusUntil=0;reason='';cached=null}
 function focus(entries,why,now){
  trace=entries.map(e=>e.id);reason=why
  if(entries.length){lastFocus=entries[0].id;focusUntil=now+600000}
 }
 function sources(){
  const a=access()
  return trace.map(id=>db.entries.find(e=>e.id===id&&visible(e,a))).filter(Boolean)
 }
 function mark(e,now=Date.now()){focus([e],'話の続き',now)}
 function overview(now=Date.now()){
  const today=localDay(now),yesterday=localDay(future(now,-1))
  const identity=[today,auto(),access().notes,db.entries.length,db.entries[0]?.updated,db.last].join('/')
  if(cached?.identity===identity)return cached
  const all=records()
  const on=d=>all.filter(e=>!e.legacy&&localDay(e.at)===d)
  const threads=[...all.filter(e=>e.kind==='続き'),...all.filter(e=>e.kind==='目標')]
  const pins=all.filter(e=>e.pinned)
  const days=new Map()
  for(const e of all){
   if(e.legacy)continue
   const key=localDay(e.at)
   if(!days.has(key))days.set(key,[])
   days.get(key).push(e)
  }
  return cached={identity,days,pending:db.entries.filter(e=>e.source==='候補').length,today:on(today),yesterday:on(yesterday),threads,pins,all}
 }
 function week(now=Date.now(),offset=0){
  const {days}=overview(now)
  const monday=-((new Date(now).getDay()+6)%7)+7*offset
  return Array.from({length:7},(_,i)=>{
   const at=future(now,monday+i,0),key=localDay(at)
   return {at,key,rows:days.get(key)||[]}
  })
 }
 function digest(when,now=Date.now()){
  const v=overview(now)
  const weekly=when==='今週'||when==='先週'
  const items=weekly?week(now,when==='先週'?-1:0).filter(d=>d.rows.length):[]
  const entries=weekly?items.map(d=>d.rows[0]):when==='今日'?v.today:when==='昨日'?v.yesterday:
    when==='続き'?v.threads:v.days.get(localDay(future(now,when==='一昨日'?-2:-parseInt(when,10))))||[]
  if(!entries.length){
   focus([],'',now)
   return when==='続き'?'今は持ち越している話はないよ。':when+'の手帳には、まだ記録がないよ。'
  }
  const chosen=weekly?entries.slice(-3):entries.slice(0,3)
  if(weekly){
   focus([...chosen].reverse(),'一週間の振り返り',now)
   return when+'は'+items.length+'日分の記録があるよ。'+chosen.map(e=>dayText(e.at)+'は「'+short(e.note,32)+'」').join('、')+'だね。'
  }
  focus(chosen,'手帳の振り返り',now)
  return (when==='続き'?'前の続きは':when+'の手帳には')+chosen.map(e=>'「'+short(e.note,40)+'」').join('、')+(when==='続き'?'が残っているよ。':'とあるよ。')
 }
 function next(now=Date.now()){
  const v=overview(now)
  const due=auto()&&db.rest<=now?v.all.find(e=>e.question&&!e.asked&&e.due<=now&&e.due>now-7*86400000):null
  return due||v.threads[0]||v.yesterday[0]||v.pins[0]||null
 }
 const canonical=s=>s.normalize('NFKC').toLowerCase().replace(/\s/g,'')
 function about(topic){
  const term=canonical(topic)
  return term?records().filter(e=>canonical(e.note+' '+e.topic).includes(term)):[]
 }
 function remember(note,kind='メモ',now=Date.now(),topic=''){
  if(paused())return '今は記憶をお休み中だよ。手帳で再開してね。'
  note=clean(note,181)
  if(!note||note.length>180||sensitive(note+topic))return '個人情報や秘密を含めず、短く教えてね。'
  const e=journal.put({note,kind,topic},now)
  if(!e)return 'この内容は手帳に残せなかったよ。'
  if(kind!=='メモ'&&(e.kind!==kind||topic&&topic!==e.topic)){
   e.kind=kind;if(topic)e.topic=topic;e.updated=now;journal.save()
  }
  clearFocus();mark(e,now)
  return kind==='続き'?'うん、次はそこから始めよう。':'うん、覚えたよ。'
 }
 function describe(entries,why,now){
  const chosen=entries.slice(0,2)
  focus(chosen,why,now)
  if(!chosen.length)return 'その話は、今使える記憶に見つからなかったよ。'
  return chosen.map(e=>(e.legacy?'以前':dayText(e.at))+'の手帳に「'+short(e.note)+'」とあるよ。').join('')
 }
 function local(raw,now=Date.now()){
  const q=raw.normalize('NFKC').trim().replace(/^(?:ね[えぇー][、, ]*)?こはく[、, ]*/,'').replace(/[。?!、\s]+$/,'')
  const t=q.replace(/[、,\s]/g,'')
  let m
  if(/^(?:記憶|思い出)(?:を|の)?(?:止めて|停止して|お休み|オフにして)$/.test(t)){
   prefs.memoryPaused='yes';clearFocus();return '記憶の利用と会話の記録を止めたよ。再開は手帳からできるよ。'
  }
  if(/^(?:どうして|なんで|なぜ)(?:それを?)?(?:知ってるの?|覚えてるの?|分かったの?)$|^(?:今の|その)?記憶の出典(?:は)?$/.test(t)){
   const src=sources()
   return src.length?reason+'で参照したのは、'+src.slice(0,2).map(e=>(e.legacy?'前の記録':dayText(e.at))+'の「'+e.note+'」').join('と')+'だよ。':'さっきの返事で参照した手帳の記録はないよ。'
  }
  // Voice-friendly project journal. Adding progress never silently closes a goal.
  if(!/[?？]$/.test(raw.trim())&&(m=q.match(/^(.{1,30}?)の(目標|進捗|次の一歩)(?:は[、, ]*|[、,: ]+)(.+)$/))&&!/^(?:どう|何|なに|どんな|どこ|覚えて|決まっ|ある|あった)/.test(m[3])){
   const kind=({'目標':'目標','進捗':'出来事','次の一歩':'続き'})[m[2]]
   return remember(m[3],kind,now,m[1])
  }
  if(m=t.match(/^(.{1,30}?)の(振り返り|ふりかえり|これまで|目標|進捗|次の一歩|続き|つづき)(?:は|を教えて|から|を聞かせて)?$/)){
   const topic=m[1]
   if(!/^(昨日|きのう|前回|この前|さっき|前|話|あの話|今週|今日|きょう)$/.test(topic)){
    if(m[2]==='目標'&&/^(私|僕|俺)$/.test(topic))return describe(records().filter(e=>e.kind==='目標'),'目標',now)
    const rows=about(topic)
    if(m[2]==='目標')return describe(rows.filter(e=>e.kind==='目標'),'目標',now)
    const nextStep=rows.find(e=>e.kind==='続き')
    if(/続き|つづき|次の一歩/.test(m[2]))return describe(nextStep?[nextStep]:rows.slice(0,1),'話の続き',now)
    const progress=rows.filter(e=>e.kind!=='続き').slice(0,2)
    if(!rows.length)return describe(rows,'手帳の検索',now)
    focus([nextStep,...progress].filter(Boolean),'話題の振り返り',now)
    const past=progress.reverse().map(e=>(e.legacy?'前に':dayText(e.at)+'に')+'「'+e.note+'」').join('、')
    return topic+'のことだね。'+(past?past+'って残したよ。':'')+(nextStep?'次の一歩は「'+nextStep.note+'」だね。':'')
   }
  }
  if(/^(?:今日|きょう)(?:は)?(?:何から始めよう|何からやろう|何しよう|どうしよう)$/.test(t)){
   const e=overview(now).threads[0]
   const schedule=!paused()&&prefs.useSchedule==='yes'
   const plan=schedule&&store.state.alerts.find(a=>a.kind!=='timer'&&a.at>now&&localDay(a.at)===localDay(now)&&!sensitive(a.label))
   const todo=schedule&&store.state.todos.find(x=>!sensitive(x))
   const intro=plan?store.when(plan.at).split(' ').pop()+'から「'+plan.label+'」だよ。':''
   if(e){
    mark(e,now)
    return intro+(e.topic?e.topic+'のこと、':'')+'「'+e.note+'」から少し進めてみる？'
   }
   if(todo||plan)return intro+(todo?'まず「'+todo+'」からはどう？':'')
  }
  if(/^(?:覚えていること|覚えてること|記憶|メモ)(?:は|を教えて|を見せて)?$/.test(t))return describe(records(),'記憶の一覧',now)
  if(m=t.match(/^(今日|きょう|昨日|きのう|一昨日|おととい|[1-9]\d?日前|今週|先週)(?:は|の|を|に)?(?:話したこと|どんな話を?した|何を?話した|振り返り|ふりかえり|振り返って|まとめて)(?:っけ|を教えて|の)?$/))return digest(({きょう:'今日',きのう:'昨日',おととい:'一昨日'})[m[1]]||m[1],now)
  if(/^(?:昨日|きのう)の(?:話|続き)(?:を教えて|は|から|を聞かせて)?$/.test(t))return digest('昨日',now)
  if(/^(?:前回の|この前の|さっきの|前の|話の|あの話の)?(?:続き|つづき)(?:は|から|を教えて|を聞かせて|を話そう|をお願い)?$|^どこまで(?:やった|話した)(?:っけ)?$/.test(t)){
   const e=next(now)||records()[0]
   if(!e)return 'まだ続きがないみたい。「次はここから」と残しておけるよ。'
   const question=e.question&&!e.asked&&e.due<=now&&now-e.due<7*86400000?e.question:''
   if(question)journal.asked(e,now)
   mark(e,now)
   return (e.legacy?'前に':localDay(e.at)===localDay(now)?'今日':localDay(e.at)===localDay(future(now,-1))?'昨日':dayText(e.at)+'に')+'「'+short(e.note)+'」って残したね。'+question
  }
  if(/^(?:私|僕|俺)の(?:目標|やりたいこと)(?:は|を教えて)?$/.test(t))return describe(records().filter(e=>e.kind==='目標'),'目標',now)
  if(/^(?:私|僕|俺)の(?:名前|呼び方)(?:は|覚えてる)?$/.test(t))return profile().name?profile().name+'って呼んでるよ。':'まだ呼び方を聞いていないみたい。'
  if(m=t.match(/^(.{1,45}?)(?:のこと|の話|について|って|を)?(?:何か)?覚えて(?:る|いる)(?:ことは)?$/)){
   if(/^(?:昨日|きのう|今日|きょう|一昨日|おととい)(?:の話|のこと)?$/.test(m[1]))return digest(/一昨日|おととい/.test(t)?'一昨日':/昨日|きのう/.test(t)?'昨日':'今日',now)
   const term=m[1].replace(/^(?:私の|僕の|俺の)/,'')
   return describe(about(term),'手帳の検索',now)
  }
  if(/^(?:さっきの話|今の話|いまの話|今のこと|それ|さっきのこと)(?:を|は)?(?:覚えて(?:おいて)?|メモして|続きに残して|次回に持ち越して)$/.test(t)){
   if(paused())return '記憶をお休み中だよ。'
   const turn=history()&&store.state.history.at(-1)
   if(!turn||turn.scope!==scope()||!turn.time||now-turn.time>600000||now<turn.time)
    return 'どの話を残せばいいか、「次はここから」の後に教えてね。'
   return remember(turn.user,/続き|次回/.test(t)?'続き':'メモ',now)
  }
  if(m=q.match(/^(?:覚えて|メモして|メモ)[、,: ]+(.+)$/)||q.match(/^(.+?)(?:って|と|を)?覚えて(?:おいて)?$/)||
   q.match(/^(?:次はここから|続きに残して|次回のために)[、,: ]*(.+)$/)||q.match(/^(.+?)(?:を|って)?(?:続きに残して|次回に持ち越して)$/)){
   if(paused())return '今は記憶をお休み中だよ。手帳で再開してね。'
   return remember(m[1],/続きに残して|次はここから|次回/.test(q)?'続き':'メモ',now)
  }
  if(m=q.match(/^(?:これからは)?(?:(?:私|僕|俺)(?:のことを?|を))?([^。、!?]{1,16}?)(?:って|と)呼んで(?:ね|ほしい)?$/)){
   if(paused()||!allows('useProfile'))return '今は呼び方の利用をお休みしているよ。'
   if(sensitive(q))return '秘密を含まない呼び方にしてね。'
   if(store.state.history.length)store.commit(s=>s.history=[])
   db.profile.name=m[1];journal.save();return 'うん、'+m[1]+'って呼ぶね。'
  }
  if(/^(?:おはよう|おはようございます|ただいま|おやすみ|おやすみなさい)$/.test(t)){
   const name=profile().name,night=t.startsWith('おやすみ')
   const greet=(night?'おやすみ':t==='ただいま'?'おかえり':'おはよう')+(name?'、'+name:'')+'。'
   const v=overview(now),e=night?v.today[0]:next(now)
   if(!e&&!night&&t!=='ただいま'&&!name)return null
   if(e){
    mark(e,now)
    if(night)return greet+'今日は「'+e.note+'」の話をしたね。ゆっくり休んでね。'
    if(e.question&&e.due<=now&&now-e.due<7*86400000&&!e.asked&&db.rest<=now){
     journal.asked(e,now)
     return greet+e.question
    }
    if(e.kind==='続き')return greet+'この前の「'+short(e.note)+'」、ここから始められるよ。'
    if(e.kind==='目標')return greet+'「'+short(e.note)+'」、今日の一歩を一緒に考える？'
    if(e.kind==='気持ち')return greet+'昨日の話、また聞いてほしくなったら呼んでね。'
    return greet+'「'+short(e.note)+'」のこと、また話そうね。'
   }
   return greet+(night?'ゆっくり休んでね。':t==='ただいま'?'今日もお疲れさま。':'今日もよろしくね。')
  }
  return null
 }
 function prepare(line,now=Date.now(),live=false){
  if(paused()||(!live&&sensitive(line))||(live&&prefs.useLive!=='yes')){trace=[];return {facts:'',references:[]}}
  const a=access(),all=records()
  const refs=[],add=e=>{if(e&&!refs.includes(e)&&refs.length<6)refs.push(e)}
  if(!live){
   const ranked=journal.rank(line,now,a)
   const focused=now<focusUntil?all.find(e=>e.id===lastFocus):null
   if(focused&&/それ|そこ|これ|あれ|さっき|続き|その|どうだった|そうだね/.test(line))add(focused)
   ranked.forEach(add)
   add(focused)
   // Bring the project's most recent progress along with an older goal.
   const topic=refs.find(e=>e.topic)?.topic
   if(topic)for(const e of all.filter(e=>e.topic===topic).slice(0,3))add(e)
  }
  for(const e of all)if(e.pinned)add(e)
  // Keep a narrow slice of current goals and explicitly supplied notes for open-ended conversation.
  for(const e of all.filter(e=>['続き','目標'].includes(e.kind)).slice(0,2))add(e)
  for(const e of all.filter(e=>e.source==='自分').slice(0,2))add(e)
  const {name,tone,wish}=profile()
  const data={profile:{name,tone,wish},journal:refs.map(e=>({id:e.id,date:e.legacy?'以前':localDay(e.at),kind:e.kind,
    topic:e.topic,note:e.note,source:e.source,asked:e.asked&&now-e.asked<3600000?e.question:''}))}
  if(auto())data.mood=journal.mood(now)
  if(history()&&!live)data.recent=store.state.history.filter(e=>
    e.scope===scope()&&!sensitive(e.user+e.reply)).slice(-4).map(({user,reply})=>({user,reply}))
  if(prefs.useSchedule==='yes'){
   data.plans=store.state.alerts.filter(e=>e.kind!=='timer'&&e.at>=now&&e.at<now+7*86400000&&!sensitive(e.label))
    .slice(0,5).map(e=>({when:store.when(e.at),what:clean(e.label,80)}))
   data.tasks=store.state.todos.filter(e=>!sensitive(e)).slice(0,5).map(x=>clean(x,80))
  }
  const size=()=>new TextEncoder().encode(JSON.stringify(data)).length
  while(size()>14000&&data.recent?.length)data.recent.shift()
  while(size()>14000&&refs.length){refs.pop();data.journal.pop()}
  trace=refs.map(e=>e.id);reason=live?'通話の開始時':'AI への相談'
  return {facts:JSON.stringify(data),references:refs}
 }
 return {scope,week,about,invalidate(){cached=null},local,prepare,overview,profile,history,paused,access,auto,next,remember,records,clearFocus,mark,sources,reason:()=>reason}
}
