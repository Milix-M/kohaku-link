// Pure local commands. Model output is never run through this parser.
function hubStore(storage,standalone=false){
 // Link can include facts and conversation history in a request to the server.
 const key=standalone?'kohakuLocalAssistant1':'kohakuAssistant1'
 const empty=()=>({alerts:[],facts:[],shopping:[],history:[],todos:[]})
 let state=empty()
 try{
  const old=JSON.parse(storage[key]||'{}')
  for(const k of Object.keys(state))if(Array.isArray(old[k]))state[k]=old[k]
 }catch{}
 const commit=change=>{
  const next=JSON.parse(JSON.stringify(state))
  change(next)
  try{storage[key]=JSON.stringify(next)}catch{throw Error('この端末に保存できませんでした。空き容量を確認してください。')}
  state=next
 }
 const days=['今日','明日','明後日']
 const dateKey=d=>[d.getFullYear(),d.getMonth()+1,d.getDate()].join('-')
 const when=ms=>new Date(ms).toLocaleString('ja-JP',{month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit',hour12:false})
 function duration(value){
  const p=Math.ceil(Math.max(0,value)/1000)
  return (p>=3600?Math.floor(p/3600)+'時間':'')+(p%3600>=60?Math.floor(p%3600/60)+'分':'')+(p%60||!p?p%60+'秒':'')
 }
 function add(kind,label,at,now){
  if(!label||!Number.isFinite(at)||at<=now||at-now>366*86400000)return '未来の時刻を指定してね。'
  if(state.alerts.length>=80)return '通知がいっぱいです。不要な通知を消してね。'
  if(state.alerts.some(x=>x.at===at&&x.label===label))return 'その通知は登録済みだよ。'
  commit(s=>{s.alerts.push({kind,label,at});s.alerts.sort((a,b)=>a.at-b.at)})
  if(kind==='timer')return duration(at-now)+'、スタート！'
  return when(at)+'に「'+label+'」をお知らせするね。'
 }
 function remember(k,t){
  const item=t.trim().replace(/^[、,]|[。！]$/g,'')
  if(!item||item.length>180)return '短い言葉で教えてね。'
  if(state[k].includes(item))return 'もう入っているよ。'
  if(state[k].length>=60)return 'いっぱいになったよ。不要な項目を消してね。'
  commit(s=>s[k].unshift(item))
  return k==='facts'?'覚えたよ。':item+'を追加したよ。'
 }
 function brief(day,plans,now){
  const target=new Date(now);target.setDate(target.getDate()+day)
  const entries=state.alerts.filter(x=>x.kind!=='timer').concat(plans.map(p=>({label:p.body,at:new Date(p.stamp).getTime()})))
   .filter(x=>x.at>=now&&dateKey(new Date(x.at))===dateKey(target)).sort((a,b)=>a.at-b.at)
  if(!entries.length)return days[day]+'はこのあとの予定はないよ。'
  return days[day]+'は'+entries.slice(0,4).map(x=>when(x.at).split(' ').pop()+'に'+x.label).join('、')+'。'+(entries.length>4?'ほか'+(entries.length-4)+'件だよ。':'')
 }
 function local(raw,{now=Date.now(),plans=[],weather='',forecasts=[],offline=false}={}){
  const q=raw.normalize('NFKC').trim().replace(/^(?:ね[えぇー][、, ]*)?こはく[、, ]*/,'').replace(/[。?!、\s]+$/,'')
  let t=q.replace(/[、,\s]/g,'').replace(/タイマー?を?セットして$/,'タイマー')
  const today=new Date(now)
  let m
  if(offline){
   if(/^(?:こんにちは|こんばんは|おやすみ|ただいま|ありがとう|お疲れさま)$/.test(t)){
    return ({ただいま:'おかえり！',ありがとう:'どういたしまして！',おやすみ:'おやすみ。ゆっくり休んでね。'})[t]||t+'！'
   }
   if(/^(?:今|いま|現在)?(?:は|の)?(?:何時(?:何分)?|なんじ|時間|時刻)(?:ですか|かな|を?教えて)?$/.test(t))t='何時'
   if(/^(?:今日|きょう)?(?:は|の)?(?:何日|何曜日|日付)(?:ですか|かな|を?教えて)?$/.test(t))t='何日'
   if(m=q.match(/^(.+?)(?:って|と|を)?メモして(?:おいて)?$/))return remember('facts',m[1])
   t=t.replace(/タイマー?を?設定して$/,'タイマー')
  }
  if(/^(今|いま)?(は)?(何時|時間を教えて|時刻)$/.test(t))return '今は'+today.getHours()+'時'+today.getMinutes()+'分だよ。'
  if(/^(今日は)?(何日|何曜日|日付)$/.test(t))return today.toLocaleDateString('ja-JP',{month:'long',day:'numeric',weekday:'long'})+'だよ。'
  const skyText=weather.includes('℃')?weather+'。':'今は天気を取得できていないよ。'
  if(m=t.match(/^(今日|明日|あした|明後日|あさって)?の?(?:天気(?:予報)?|予報|降水確率|最高気温|最低気温)(?:は|を?教えて|は?どう|は?どんな感じ)?$/)){
   const day=[undefined,'今日'].includes(m[1])?0:/明日$|^あした$/.test(m[1])?1:2
   return forecasts[day]||(!day?skyText:'今は天気予報を取得できていないよ。')
  }
  if(/^(今|現在)の?天気(は|を?教えて|どう)?$/.test(t))return skyText
  if(/^(おはよう|朝のまとめ|今日のまとめ|今日の予定と天気|今日の天気と予定)$/.test(t))return (t==='おはよう'?'おはよう！ ':'')+(offline?'':skyText)+brief(0,plans,now)+(state.todos.length?'やることは'+state.todos.length+'件だよ。':'')
  if(m=t.match(/^(今日|明日|明後日)?の?(?:予定|スケジュール)(?:は|を教えて|教えて)?$/))return brief(Math.max(0,days.indexOf(m[1])),plans,now)
  if(/^(?:あと何分|タイマーの?残り|タイマーは|タイマーあとどれくらい)$/.test(t)){
   const a=state.alerts.find(x=>x.kind==='timer')
   return a?'あと'+duration(a.at-now)+'だよ。':'タイマーは動いていないよ。'
  }
  if(/^(タイマー|アラーム)(を)?(キャンセル|止めて|解除|停止)(して)?$/.test(t)){
   const kind=t.startsWith('タイマー')?'timer':'alarm'
   const i=state.alerts.findIndex(x=>x.kind===kind)
   if(i<0)return '対象の通知はないよ。'
   const a=state.alerts[i];commit(s=>s.alerts.splice(i,1));return a.label+'を止めたよ。'
  }
  const numbers=t.replace(/[一二三四五六七八九十]+(?=時間|時|分|秒)/g,x=>{
   const n=d=>'一二三四五六七八九'.indexOf(d)+1
   if(!x.includes('十'))return x.length===1?n(x):x
   const [a,b]=x.split('十');return (a?n(a):1)*10+(b?n(b):0)
  })
  if((m=numbers.match(/^(?:タイマーを?)?(?:(\d+)時間)?(?:(\d+)分)?(?:(\d+)秒)?(.*)$/))&&m.slice(1,4).some(Boolean)){
   const ms=((+m[1]||0)*3600+(+m[2]||0)*60+(+m[3]||0))*1000
   if(/^(?:の|で)?(?:タイマー|計って|測って|はかって|セット|お願い|アラーム)(?:を?お願い|を?かけて|して|を?セットして)?$/.test(m[4])||(!m[4]&&numbers.startsWith('タイマー')))return add('timer','タイマー',now+ms,now)
   if(m[4].startsWith('後'))return add('reminder',clean(m[4].replace(/^後に?/,'')),now+ms,now)
  }
  if(m=numbers.match(/^(今日|明日|明後日)?(?:の)?(朝|夜|午前|午後)?(\d{1,2})(?:時(半|\d{1,2}分)?|:(\d\d))に?(.*)$/)){
   let h=+m[3],min=m[4]==='半'?30:parseInt(m[4]||m[5]||'0')
   if(h>23||min>59||m[2]&&h>12)return '時刻を確認してね。'
   if(m[2])h=h%12+(/夜|午後/.test(m[2])?12:0)
   const d=new Date(now);d.setDate(d.getDate()+Math.max(0,days.indexOf(m[1])));d.setHours(h,min,0,0)
   if(+d<=now&&!m[1])d.setDate(d.getDate()+1)
   if(/^(起こして|目覚まし|アラーム)/.test(m[6]))return add('alarm','アラーム',+d,now)
   if(/教えて|知らせて|通知|リマインド|登録|予定に入れて|思い出させて/.test(m[6]))return add('reminder',clean(m[6]),+d,now)
  }
  if(/^(?:覚えていること|覚えてること|記憶|メモ)(?:は|を教えて|を見せて)?$/.test(t))return state.facts.join('。')||'まだ覚えていることはないよ。'
  if(m=q.match(/^(?:覚えて|メモして|メモ)[、,: ]+(.+)$/)||q.match(/^(.+?)(?:って|と|を)?覚えて(?:おいて)?$/))return remember('facts',m[1])
  if(m=t.match(/^(買い物(?:リスト|メモ)|やること(?:リスト)?|タスク)(?:は|を教えて|を見せて)?$/)){
   const list=state[m[1].startsWith('買')?'shopping':'todos']
   return list.join('、')||'今は空っぽだよ。'
  }
  if(m=t.match(/^(.+?)を(買い物(?:リスト|メモ)|やること(?:リスト)?|タスク)に(?:追加|入れて|登録)(?:して)?$/)){
   return remember(m[2].startsWith('買')?'shopping':'todos',m[1])
  }
  if(m=t.match(/^(買い物(?:リスト|メモ)|やること(?:リスト)?|タスク)に(.+?)(?:を?(?:追加|登録)(?:して)?|を?入れて)?$/))return remember(m[1].startsWith('買')?'shopping':'todos',m[2])
  return null
 }
 function clean(t){
  return t.replace(/(?:の予定)?(?:を|って|と)?(?:教えて|お?知らせて|通知して|リマインドして|予定に入れて|登録して|思い出させて)$/,'')||'リマインダー'
 }
 return {get state(){return state},commit,local,add,remember,duration,when}
}
