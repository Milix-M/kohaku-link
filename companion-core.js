// A durable, device-local journal. Keep v1 data intact for rollback.
// Only user-authored or reviewed notes can be treated as confirmed facts.
function companionJournal(storage,initialNotes=[]){
 const key='kohakuJournal2',day=86400000
 const kinds=['メモ','出来事','好み','日課','人間関係','気持ち','ふたり','目標','続き']
 const tones=['いつものこはく','ゆっくり寄り添う','要点を短く']
 const feelings=['穏やか','わくわく','気になる','寄り添う','ほっとした']
 const sensitive=s=>/(?:秘密|内緒|忘れて|覚えない|覚えなくて|残さない|残さなくて|オフレコ|(?:保存|記録|記憶)(?:は|を|に)?(?:しない|しなくて|不要)|パスワード|暗証|口座|カード番号|住所|電話番号|病名|診断|通院|投薬|年収|給与|離婚|性的|API.?キー|https?:|@|sk-|\d{6}|\d{2,4}[-ー]\d{2,4}[-ー]\d{4})/i.test(String(s).normalize('NFKC'))
 const clean=(v,n)=>typeof v==='string'?v.replace(/[\u0000-\u001f]/g,' ').trim().slice(0,n):''
 const normalize=s=>s.normalize('NFKC').toLowerCase().replace(/[\s、。！？!?・「」『』…,.]/g,'')
 function localDay(t){const d=new Date(t);return [d.getFullYear(),d.getMonth()+1,d.getDate()].join('-')}
 function future(now,offset=1,hour=18){
  const d=new Date(now);d.setDate(d.getDate()+offset);d.setHours(hour,0,0,0);return +d
 }
 const empty=()=>({version:2,profile:{name:'',tone:tones[0],wish:''},entries:[],feeling:'穏やか',since:0,rest:0,days:[],last:0})
 const db=empty()
 let previous='',onChange=()=>{},fault=''
 function parse(text){
  const v=JSON.parse(text)
  if(v?.version!==2||!v.profile||!Array.isArray(v.entries)||!Array.isArray(v.days))throw Error('読み込めない手帳です。')
  const validString=(value,limit)=>typeof value==='string'&&value.length<=limit
  const date=t=>Number.isSafeInteger(t)&&t>=0&&t<=8640000000000000
  if(!validString(v.profile.name,16)||!validString(v.profile.wish,100)||!tones.includes(v.profile.tone)||
    !feelings.includes(v.feeling)||![v.last,v.since,v.rest].every(date)||!v.days.every(x=>validString(x,10))||
    Object.keys(v).some(k=>!Object.hasOwn(empty(),k)))throw Error('手帳の形式を確認できませんでした。')
  const ids=new Set()
  for(const e of v.entries){
   if(typeof e?.id!=='string'||ids.has(e.id)||!kinds.includes(e.kind)||typeof e.note!=='string'||!e.note||
      ![e.at,e.updated,e.due,e.asked].every(date)||!validString(e.question,84)||!validString(e.topic,36)||
      !validString(e.quote,160)||!validString(e.id,80)||!validString(e.note,180)||
      !['自分','会話','引き継ぎ','候補'].includes(e.source))throw Error('記録を確認できないため、読み込みを中止しました。')
   ids.add(e.id)
  }
  return v
 }
 function save(){
  try{
   if(fault)throw Error(fault)
   if((storage[key]||'')!==previous)throw Error('別の画面で手帳が更新されました。開き直してください。')
   const text=JSON.stringify(db)
   if(text===previous)return
   storage[key]=text;previous=text
  }catch(e){
   Object.assign(db,previous?parse(previous):empty())
   throw Error(fault||(/別の画面/.test(e.message)?e.message:'手帳を保存できませんでした。端末の空き容量を確認してください。'))
  }
  onChange()
 }
 try{
  if(storage[key]){
   Object.assign(db,parse(storage[key]));previous=storage[key]
  }else{
   const v=JSON.parse(storage.kohakuJournal1||'{}')
   db.entries=(v.entries||[]).map(e=>({...e,source:'引き継ぎ',topic:'',quote:''}))
   for(const k of ['feeling','since','rest','days','last'])if(v[k]!==undefined)db[k]=v[k]
   for(const [i,note] of initialNotes.entries())if(typeof note==='string'&&note.trim()&&note.length<=180&&!db.entries.some(e=>e.note===note)){
    const at=Date.now()-i
    db.entries.push({id:crypto.randomUUID(),note,at,updated:at,kind:'メモ',source:'自分',legacy:true,topic:'',quote:'',question:'',due:0,asked:0})
   }
   parse(JSON.stringify(db));save()
  }
 }catch{fault='手帳の読み込みに失敗しました。既存データの上書きを停止しています。'}
 const usable=e=>!e.closed&&e.source!=='候補'
 const visible=(e,access={})=>usable(e)&&(e.source==='自分'?access.notes!==false:access.diary!==false)
 function remove(id){
  db.entries=db.entries.filter(e=>e.id!==id)
  for(const e of db.entries)if(e.replaces===id)delete e.replaces
  save()
 }
 function put(item,now=Date.now()){
  const note=clean(item.note,180),question=clean(item.question,84),topic=clean(item.topic,36)
  if(!note||sensitive(note+question+topic+(item.quote||'')))return null
  const source=item.source||'自分'
  const old=db.entries.find(e=>!e.closed&&normalize(e.note)===normalize(note))
  if(old){
   if(source==='自分'&&old.source!=='自分'){old.source='自分';old.updated=now;delete old.replaces;save()}
   return old
  }
  const entry={id:crypto.randomUUID(),kind:kinds.includes(item.kind)?item.kind:'メモ',note,topic,source,
   quote:clean(item.quote,160),question,at:now,due:question?item.due||future(now):0,updated:now,asked:0}
  if(item.replaces)entry.replaces=item.replaces
  db.entries.unshift(entry);save();return entry
 }
 function accept(e){
  if(e.replaces){
   const old=db.entries.find(x=>x.id===e.replaces)
   if(old){old.closed=true;old.updated=Date.now()}
   delete e.replaces
  }
  e.source='自分';e.updated=Date.now();save()
 }
 function guess(line,now){
  if(/[?？]|かな$|かも|例えば|たとえば|もしも|あるとしたら|仮の話|としたら|という例/.test(line))return null
  const t=line.normalize('NFKC').replace(/[、。!\s]/g,'')
  const m=t.match(/(明日|あした|明後日|今日).{0,20}?(面接|プレゼン|発表会|試合|テスト|試験|ライブ|旅行|出張|打ち合わせ|イベント|引っ越し)(?:がある|なんだ|だよ|に行く|があって|です|だ|をする|に出る|$)/)
  if(m){
   const dt=future(now,m[1]==='明後日'?2:m[1]==='今日'?0:1)
   return {kind:'出来事',topic:m[2],note:localDay(dt)+'に'+m[2]+'の予定',question:m[2]+'、どうだった？',due:dt>now+3600000?dt:future(now,1,10)}
  }
  const like=t.match(/^(?:私は|僕は|俺は)?(.{1,25})(が大好き|が好き)(?:だよ|なんだ|です|なんです|だ)?$/)
  if(like)return {kind:'好み',note:like[1]+like[2]}
  if(/(?:が目標|を目指してる|を目指している|になりたい|を作りたい|を始めたい)(?:んだ|です)?$/.test(t))return {kind:'目標',note:line}
  if(/^(?:今日|きょう|昨日).{1,50}(?:嬉しかった|楽しかった|緊張した|くやしかった|悔しかった|悲しかった|疲れた)$/.test(t))return {kind:'気持ち',note:line}
  if(/^毎(?:朝|日|週|晩).{1,50}(?:している|してる|する|してます|てる)$/.test(t))return {kind:'日課',note:line}
 }
 function learn(line,answer={},now=Date.now(),references=[]){
  if(sensitive(line)||/仮の話|例えば|たとえば|と仮定|あるとしたら|もしも|という例/.test(line))return null
  if(feelings.includes(answer.mood)){db.feeling=answer.mood;db.since=now;save()}
  if(answer.action&&answer.action!=='none')return null
  const match=guess(line,now)
  const replace=references.find(e=>e.id===answer.replaces&&usable(e))
  if(match&&!answer.replaces&&answer.basis!=='要確認'&&!(answer.basis===''&&!answer.memory)){
   return put({...match,topic:match.topic||answer.topic,quote:line,source:'会話'},now)
  }
  if(!answer.memory||!kinds.includes(answer.kind))return null
  const when=answer.revisit||''
  const at=/^\d{4}-\d\d-\d\dT\d\d:\d\d$/.test(when)?Date.parse(when):0
  const due=at>=now+3600000&&at<now+60*day?at:0
  const quote=clean(answer.quote,160)
  const grounded=quote.length>=3&&line.includes(quote)&&answer.basis==='明言'&&!/[?？]|かな[。！]?$|かも/.test(line)
  // No model output changes an existing record without explicit review.
  const source=!grounded||replace||answer.replaces?'候補':'会話'
  return put({kind:answer.kind,note:answer.memory,topic:answer.topic,quote:grounded?quote:line,source,
    replaces:replace?.id,question:due?answer.question:'',due},now)
 }
 function mood(now=Date.now()){
  const hour=new Date(now).getHours()
  if(now-db.since<6*3600000)return db.feeling
  return hour<7||hour>=23?'眠そう':db.entries.some(x=>usable(x)&&x.due&&x.due<now&&!x.asked)?'気になる':'穏やか'
 }
 function rank(line,now=Date.now(),access={}){
  const q=normalize(line),pairs=new Set()
  const follow=/続き|つづき|この前|あの話|さっき|前回|あれから|その件/.test(q)
  // One-kanji nouns such as 湖, 猫 and 夢 can change particles every turn.
  const nouns=[...new Set(q.match(/(?<![一-龥々])[一-龥々](?=[はがをにとでのも]|$)/g)||[])].filter(c=>!'私僕俺何今話前昨'.includes(c))
  const offset=/おととい|一昨日/.test(q)?2:/昨日|きのう/.test(q)?1:0
  const target=offset?localDay(future(now,-offset)):null
  for(let i=0;i<q.length-1;i++){
   const pair=q.slice(i,i+2)
   if(!/^(です|する|たよ|思う|どう|だよ|って|から|った|して|たい|だっ|ある|だね|こと|教え|は何|えて|てる|こは|はく|いる|なに|した|だと|だよ|そう|んだ)$/.test(pair))pairs.add(pair)
  }
  const rows=[]
  for(const e of db.entries){
   if(!visible(e,access)||sensitive(e.note+e.topic+e.question))continue
   const text=normalize(e.note),tag=normalize(e.topic||'')
   const combined=text+' '+tag
   let overlap=0
   for(const pair of pairs)if(combined.includes(pair))overlap++
   const direct=tag.length>=2&&q.includes(tag)||q.length>=2&&combined.includes(q)
   const recent=now-e.updated<36*3600000
   const same=target&&localDay(e.at)===target
   const asked=e.asked&&now-e.asked<3600000
   let weight=overlap*3+(nouns.some(c=>combined.includes(c))?4:0)+(direct?12:0)+(asked?24:0)+(same?16:0)+(e.pinned?5:0)
   if(follow&&(!target||same))weight+=(e.kind==='続き'?9:0)+(recent?5:0)
   if(/好き|好み/.test(q)&&e.kind==='好み'||/目標/.test(q)&&e.kind==='目標')weight+=6
   if(!weight)continue
   rows.push({e,weight:weight+1/(1+Math.max(0,now-e.updated)/day)})
  }
  return rows.sort((a,b)=>b.weight-a.weight||b.e.updated-a.e.updated).map(x=>x.e)
 }
 function context(line,now=Date.now(),access={}){
  const refs=rank(line,now,access).slice(0,6)
  return {mood:mood(now),journal:refs.map(e=>({id:e.id,date:localDay(e.at),category:e.kind,
   topic:e.topic||'',note:e.note,source:e.source,asked:e.asked?e.question:''}))}
 }
 function next(now,limit,access={},offerContinuation=false){
  const hour=new Date(now).getHours()
  if(!limit||hour<8||hour>=22||now<db.rest||now-db.last<10800000||db.days.filter(x=>x===localDay(now)).length>=limit)return null
  const allowed=x=>visible(x,access)&&!x.asked&&!sensitive(x.note+x.topic+x.question)
  const due=db.entries.filter(x=>x.due&&x.question&&x.due<=now&&now-x.due<7*day&&allowed(x)).sort((a,b)=>a.due-b.due)[0]
  if(due||!offerContinuation)return due||null
  // Only one invitation per unfinished thread. Keep the subject private
  // until the person explicitly asks for the continuation.
  return db.entries.find(x=>x.kind==='続き'&&!x.question&&x.due<=now&&x.at<now&&now-x.at<7*day&&
   localDay(x.at)!==localDay(now)&&allowed(x))||null
 }
 function asked(e,now){
  e.asked=e.updated=db.last=now
  db.days=[...db.days.slice(-6),localDay(now)]
  db.feeling='気になる';db.since=now;save()
 }
 return {db,save,learn,mood,context,put,guess,remove,next,asked,future,sensitive,clean,kinds,tones,rank,accept,localDay,visible,
  get fault(){return fault},changed(fn){onChange=fn},serialize:()=>previous,parse,
  wipe(){Object.assign(db,empty());save()},
  restore(text){const v=parse(text);Object.assign(db,v);save()}}
}
function waveDetector(){
 let last=0,x=0,dir=0,count=0,sleep=0
 return (time,pos)=>{
  if(time<sleep)return false
  if(!last||time-last>900){x=pos;dir=0;count=0;last=time;return false}
  if(Math.abs(pos-x)<.28)return false
  const sign=Math.sign(pos-x)
  if(sign!==dir)count++
  dir=sign;last=time;x=pos
  if(count<4)return false
  count=0;last=0;sleep=time+15000;return true
 }
}
