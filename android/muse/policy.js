// Shared by typed questions and one-shot speech. Never route model output back as input.
function museRoute(state,line,voice,picture,once=false){
 if(picture)return {kind:'image',text:line}
 if(voice)return {kind:'audio',text:''}
 const m=line.trim().match(/^(?:ミューズ|みゅーず|Muse)[、,　 ]*(?:と(?:通話|電話)(?:して|する|を開始)?|に(?:電話|接続)(?:して)?)[。！？!?]*$/i)
 if(m)return {kind:'call'}
 const match=line.match(/^(?:ミューズ|みゅーず|Muse)[、,　 ]*に(?:聞いて|きいて|質問(?:して)?)[。！？!?、,:：　 ]*(.*)$/i)
 if(match)return match[1]?{kind:'text',text:match[1]}:{kind:'next'}
 if(once||state.provider==='muse')return {kind:'text',text:line}
 return null
}
function museSentences(text){
 const clean=text.replace(/[\x00-\x08\x0b-\x1f]/g,' ').replace(/https?:\/\/\S+/gi,'リンク').replace(/[\x60*_#]/g,'').trim()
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
function musePose(text){
 if(/大丈夫かな|心配|残念|ごめん|つらい|無理しない|困った/.test(text))return {expression:'worried',gesture:'tilt'}
 if(/できたよ|完了|スタート|設定し|始めた|追加した/.test(text))return {expression:'proud',gesture:'nod'}
 if(/ありがとう|おはよう|おかえり|よろしく/.test(text))return {expression:'smile',gesture:'bow'}
 if(/おめでとう|やった[！!]|嬉しい|うれしい/.test(text))return {expression:'smile',gesture:'cheer'}
 if(/すごい|びっくり|まさか/.test(text))return {expression:'surprised',gesture:'recoil'}
 if(/[？?]/.test(text))return {expression:'thinking',gesture:'tilt'}
 return {expression:'neutral',gesture:'nod'}
}
async function runMuseSkill(name,args,api){
 const int=(value,low,high)=>{
  if(!Number.isInteger(value)||value<low||value>high)throw Error()
  return value
 }
 const string=(value,n)=>{
  if(typeof value!=='string'||/[\x00-\x08\x0b-\x1f]/.test(value)||!value.trim()||value.length>n)throw Error()
  return value.trim()
 }
 switch(name){
  case 'time':{
   const now=new Date()
   return {local:now.toLocaleString('ja-JP',{hour12:false}),timezone:Intl.DateTimeFormat().resolvedOptions().timeZone}
  }
  case 'status':{
   const {brightness,volume,microphone}=api.status()
   return {brightness,volume,microphone}
  }
  case 'volume':return {percent:int(api.volume(int(args.percent,0,100)),0,100)}
  case 'brightness':return {percent:int(await api.brightness(int(args.percent,0,100)),0,100)}
  case 'timer':{
   const seconds=int(args.seconds,1,86400),now=Date.now(),before=api.store.state.alerts.length
   api.store.add('timer','タイマー',now+seconds*1000,now)
   if(api.store.state.alerts.length!==before+1)throw Error()
   return {seconds,started:true}
  }
  case 'timers':return {seconds:api.store.state.alerts.filter(a=>a.kind==='timer').map(a=>Math.max(0,Math.ceil((a.at-Date.now())/1000)))}
  case 'agenda':{
   const days={today:'今日',tomorrow:'明日',day_after_tomorrow:'明後日'}
   if(!Object.prototype.hasOwnProperty.call(days,args.day))throw Error()
   return {summary:api.store.local(days[args.day]+'の予定',{plans:api.plans(),offline:true})}
  }
  case 'shopping':{
   const item=string(args.item,80),note=api.store.remember('shopping',item)
   return {note}
  }
  case 'weather':{
   const days={today:'今日の天気',tomorrow:'明日の天気',week:'今週の天気'}
   if(!Object.prototype.hasOwnProperty.call(days,args.day))throw Error()
   const forecast=await api.weather(days[args.day])
   if(!forecast)throw Error()
   return {forecast}
  }
  case 'notify':case 'display':return api.show(string(args.text,name==='notify'?160:240),name==='notify')
  default:throw Error()
 }
}
