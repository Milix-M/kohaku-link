// Journal entries never contain media or executable actions.
function companionJournal(storage){
 const key='kohakuJournal1'
 let db={entries:[],tombstones:[],feeling:'穏やか',since:0,rest:0,days:[],last:0}
 try{Object.assign(db,JSON.parse(storage[key]||'{}'))}catch{}
 const save=()=>{storage[key]=JSON.stringify(db)}
 const feelings=['穏やか','わくわく','気になる','寄り添う','ほっとした']
 const kinds=['出来事','好み','目標','日課','人間関係']
 const max=160,day=86400000
 const sensitive=s=>/(?:秘密|内緒|記録しない|忘れて|覚えない|保存しない|パスワード|暗証|口座|カード番号|住所|電話番号|病名|診断|通院|投薬|年収|給与|離婚|性的|API.?キー|https?:|@|sk-|\d{6})/i.test(s)
 const clean=(v,n)=>typeof v==='string'?v.replace(/[\u0000-\u001f]/g,' ').trim().slice(0,n):''
 function localDay(t){const d=new Date(t);return [d.getFullYear(),d.getMonth()+1,d.getDate()].join('-')}
 function future(now,offset=1,hour=18){
  const d=new Date(now);d.setDate(d.getDate()+offset);d.setHours(hour,0,0,0);return +d
 }
 function remove(id){
  if(!db.entries.some(x=>x.id===id))return
  db.entries=db.entries.filter(x=>x.id!==id)
  db.tombstones=[id,...db.tombstones].slice(0,600);save()
 }
 function put(item,now=Date.now()){
  const note=clean(item.note,100),question=clean(item.question,84)
  if(!note||sensitive(note+question))return null
  const old=db.entries.find(e=>e.note===note)
  if(old)return old
  const entry={id:crypto.randomUUID(),kind:kinds.includes(item.kind)?item.kind:kinds[0],note,question,at:now,due:question?item.due||future(now):0,updated:now,asked:0}
  if(db.entries.length>=max)remove(db.entries.at(-1).id)
  db.entries.unshift(entry);save();return entry
 }
 function guess(line,now){
  if(/[?？]|かな$|かも|例えば|たとえば|もしも|あるとしたら/.test(line))return null
  const t=line.normalize('NFKC').replace(/[、。!\s]/g,'')
  const m=t.match(/(明日|あした|明後日|今日).{0,20}?(面接|プレゼン|発表会|試合|テスト|試験|ライブ|旅行|出張|打ち合わせ|イベント|引っ越し)(?:がある|なんだ|だよ|に行く|があって|です|だ|をする|に出る|$)/)
  if(m){
   const offset=m[1]==='明後日'?2:m[1]==='今日'?0:1
   const dt=future(now,offset)
   return {kind:'出来事',note:localDay(dt)+'に'+m[2]+'の予定',question:m[2]+'、どうだった？',due:dt>now+3600000?dt:future(now,1,10)}
  }
  const like=t.match(/^(?:私は|僕は|俺は)?(.{1,25})(が大好き|が好き)(?:だよ|なんだ|です|なんです|だ)?$/)
  if(like)return {kind:'好み',note:like[1]+like[2]}
 }
 function learn(line,answer={},now=Date.now()){
  if(sensitive(line)||/覚えなくて|覚えないで|記憶しないで|仮の話/.test(line))return null
  if(feelings.includes(answer.mood)){db.feeling=answer.mood;db.since=now;save()}
  const match=guess(line,now)
  if(match)return put(match,now)
  if(!answer.memory||!kinds.includes(answer.kind)||answer.action&&answer.action!=='none')return null
  const when=answer.revisit||''
  const at=/^\d{4}-\d\d-\d\dT\d\d:\d\d$/.test(when)?Date.parse(when):0
  const due=at>=now+3600000&&at<now+60*day?at:0
  return put({kind:answer.kind,note:answer.memory,question:due?answer.question:'',due},now)
 }
 function mood(now=Date.now()){
  const hour=new Date(now).getHours()
  if(now-db.since<6*3600000)return db.feeling
  return hour<7||hour>=23?'眠そう':db.entries.some(x=>x.due&&x.due<now&&!x.asked)?'気になる':'穏やか'
 }
 function context(line,now=Date.now()){
  const pairs=new Set()
  for(let i=0;i<line.length-1;i++)pairs.add(line.slice(i,i+2))
  const score=e=>{
   let n=Math.max(0,1-(now-e.at)/(14*day))
   if(e.asked&&now-e.asked<3600000)n+=20
   for(const p of pairs)if(e.note.includes(p))n+=2
   return n
  }
  return {mood:mood(now),journal:db.entries.map(e=>[score(e),e]).sort((a,b)=>b[0]-a[0]).slice(0,6).map(([,e])=>({date:localDay(e.at),note:e.note,asked:e.asked?e.question:''}))}
 }
 function next(now,limit){
  const hour=new Date(now).getHours()
  if(!limit||hour<8||hour>=22||now<db.rest||now-db.last<10800000||db.days.filter(x=>x===localDay(now)).length>=limit)return null
  return db.entries.filter(x=>x.due&&x.question&&!x.asked&&x.due<=now&&now-x.due<7*day).sort((a,b)=>a.due-b.due)[0]||null
 }
 function asked(e,now){
  e.asked=e.updated=db.last=now
  db.days=[...db.days.slice(-6),localDay(now)]
  db.feeling='気になる';db.since=now;save()
 }
 function merge(remote){
  if(!Array.isArray(remote.entries)||!Array.isArray(remote.tombstones))throw Error('invalid')
  const validID=s=>typeof s==='string'&&/^[a-f0-9-]{36}$/.test(s)
  const tombstones=[...new Set([...db.tombstones,...remote.tombstones.filter(validID)])].slice(0,600)
  const entries=new Map()
  for(const e of [...db.entries,...remote.entries]){
   if(!e||!validID(e.id)||tombstones.includes(e.id)||!kinds.includes(e.kind)||!e.note||['updated','due','at','asked'].some(k=>!Number.isSafeInteger(e[k]))||entries.get(e.id)?.updated>=e.updated)continue
   entries.set(e.id,{id:e.id,note:clean(e.note,100),question:clean(e.question,84),kind:e.kind,at:e.at,due:e.due,asked:e.asked,updated:e.updated})
  }
  return {entries:[...entries.values()].sort((a,b)=>b.at-a.at).slice(0,max),tombstones}
 }
 return {db,save,learn,mood,context,put,guess,remove,next,asked,merge,future,sensitive,clean}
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
