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
  return cached={identity,pending:db.entries.filter(e=>e.source==='候補').length,today:on(today),yesterday:on(yesterday),threads,pins,all}
 }
 function digest(when,now=Date.now()){
  const v=overview(now)
  const entries=when==='今日'?v.today:when==='昨日'?v.yesterday:when==='今週'?
   v.all.filter(e=>!e.legacy&&e.at>=future(now,-((new Date(now).getDay()+6)%7),0)):v.threads
  if(!entries.length)focus([],'',now)
  if(!entries.length)return when==='続き'?'今は持ち越している話はないよ。':when+'の手帳には、まだ記録がないよ。'
  const chosen=entries.slice(0,3)
  focus(chosen,'手帳の振り返り',now)
  return (when==='続き'?'前の続きは':when+'の手帳には')+chosen.map(e=>'「'+e.note+'」').join('、')+(when==='続き'?'が残っているよ。':'とあるよ。')
 }
 function next(now=Date.now()){
  const v=overview(now)
  const due=auto()?v.all.find(e=>e.question&&!e.asked&&e.due<=now&&e.due>now-7*86400000):null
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
  return chosen.map(e=>(e.legacy?'以前':dayText(e.at))+'の手帳に「'+e.note+'」とあるよ。').join('')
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
  if(m=q.match(/^(.{1,30}?)の(目標|進捗|次の一歩)(?:は[、, ]*|[、,: ]+)(.+)$/)){
   const kind=({'目標':'目標','進捗':'出来事','次の一歩':'続き'})[m[2]]
   return remember(m[3],kind,now,m[1])
  }
  if(m=t.match(/^(.{1,30}?)の(振り返り|ふりかえり|これまで|進捗|次の一歩|続き|つづき)(?:は|を教えて|から|を聞かせて)?$/)){
   const topic=m[1]
   if(!/^(昨日|きのう|前回|この前|さっき|前|話|あの話|今週|今日|きょう)$/.test(topic)){
    const rows=about(topic)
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
  if(/^(?:今日|きょう|昨日|きのう|今週)(?:は|の|を)?(?:話したこと|どんな話を?した|何を?話した|振り返り|ふりかえり|振り返って|まとめて)(?:っけ|を教えて|の)?$/.test(t))return digest(/^今週/.test(t)?'今週':/^(昨日|きのう)/.test(t)?'昨日':'今日',now)
  if(/^(?:昨日|きのう)の(?:話|続き)(?:を教えて|は|から|を聞かせて)?$/.test(t))return digest('昨日',now)
  if(/^(?:前回の|この前の|さっきの|前の|話の|あの話の)?(?:続き|つづき)(?:は|から|を教えて|を聞かせて|を話そう|をお願い)?$|^どこまで(?:やった|話した)(?:っけ)?$/.test(t)){
   const e=next(now)||records()[0]
   if(!e)return 'まだ続きがないみたい。「次はここから」と残しておけるよ。'
   mark(e,now)
   return (e.legacy?'前に':dayText(e.at)+'に')+'「'+e.note+'」って残したね。'+(e.question&&!e.asked&&e.due<=now?e.question:'')
  }
  if(/^(?:私|僕|俺)の(?:目標|やりたいこと)(?:は|を教えて)?$/.test(t))return describe(records().filter(e=>e.kind==='目標'),'目標',now)
  if(/^(?:私|僕|俺)の(?:名前|呼び方)(?:は|覚えてる)?$/.test(t))return profile().name?profile().name+'って呼んでるよ。':'まだ呼び方を聞いていないみたい。'
  if(m=q.match(/^(.{2,45}?)(?:のこと|の話|について|って|を)?(?:何か)?覚えて(?:る|いる)(?:ことは)?$/)){
   const term=m[1].replace(/^(?:私の|僕の|俺の)/,'')
   return describe(about(term),'手帳の検索',now)
  }
  if(m=q.match(/^(?:覚えて|メモして|メモ)[、,: ]+(.+)$/)||q.match(/^(.+?)(?:って|と|を)?覚えて(?:おいて)?$/)||
   q.match(/^(?:次はここから|続きに残して|次回のために)[、,: ]*(.+)$/)||q.match(/^(.+?)(?:を|って)?(?:続きに残して|次回に持ち越して)$/)){
   if(paused())return '今は記憶をお休み中だよ。手帳で再開してね。'
   return remember(m[1],/続きに残して|次はここから|次回/.test(q)?'続き':'メモ',now)
  }
  if(m=q.match(/^(?:私を|僕を|俺を|これからは)?([^。、!?]{1,16}?)(?:って|と)呼んで(?:ね|ほしい)?$/)){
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
    if(e.question&&e.due<=now&&!e.asked){
     journal.asked(e,now)
     return greet+e.question
    }
    return greet+'「'+e.note+'」の続き、いつでも話せるよ。'
   }
   return greet+(night?'ゆっくり休んでね。':t==='ただいま'?'今日もお疲れさま。':'今日もよろしくね。')
  }
  return null
 }
 function prepare(line,now=Date.now(),live=false){
  if(paused()||(!live&&sensitive(line))||(live&&prefs.useLive!=='yes')){trace=[];return {facts:'',references:[]}}
  const a=access(),all=records()
  const refs=[],add=e=>{if(e&&!refs.includes(e)&&refs.length<6)refs.push(e)}
  if(!live)journal.rank(line,now,a).forEach(add)
  if(!live&&now<focusUntil)add(all.find(e=>e.id===lastFocus))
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
 return {scope,about,invalidate(){cached=null},local,prepare,overview,profile,history,paused,access,auto,next,remember,records,clearFocus,mark,sources,reason:()=>reason}
}
