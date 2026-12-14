// Only pre-authored gestures are exposed to the conversation. A response
// may contain both an arguments.done event and the same call in output.
function newAct(){
 return {requests:new Map(),started:false,finished:false,pose:null}
}
function automatic(c){
 return c?.avatar&&c.motionStyle&&c.motionStyle!=='manual'
}
// Keep several neutral variations in rotation across replies. A specific
// request always wins, including a deliberate "none".
function variation(c,key,choices){
 const i=c[key]||0
 c[key]=(i+1)%choices.length
 return choices[i]
}
function entrance(c,line){
 const choose=(expression,gesture)=>({expression,gesture})
 if(/ごめん|すみません|心配|大丈夫[？?]|つらい|辛かった|残念/.test(line))return choose('worried','nod')
 if(/ありがとう|おはよう|おかえり|こんにちは|よろしく/.test(line))return choose('smile','bow')
 if(/えへへ|ふふっ|あはは|うふふ/.test(line))return choose('shy','giggle')
 if(/やった[！!]|うれしい[！!]|嬉しい[！!]|おめでとう/.test(line))return choose('smile',variation(c,'joy',['cheer','bounce','wink_right']))
 if(/びっくり|ええっ|ほんとに[？?]|まさか[！!]/.test(line))return choose('surprised','recoil')
 if(/うーん|どうしよう|そうだなあ|どうかな/.test(line))return choose('thinking','up')
 if(/[？?]/.test(line))return choose('neutral',variation(c,'ask',['tilt','lean','listen']))
 return choose('neutral',variation(c,'opening',['lean','nod','tilt','listen','nod']))
}
function startAct(act,c,line=''){
 if(!act||act.started)return
 act.started=true
 if(act.pose)livePose.play(act.pose)
 else if(automatic(c))livePose.play(entrance(c,line),c.motionStyle==='calm'?.42:.85)
}
// Driven by the existing analyser. No extra audio capture or inference.
function animateTurn(c,amp,speaking,now){
 if(!automatic(c))return
 const calm=c.motionStyle==='calm'
 const r=c.rhythm??={energy:0,side:1,beat:0,listen:0,gesture:0,thinking:false}
 if(c.heard){
  if(now-c.heard>300&&now>=r.listen&&!livePose.busy()){
   const gesture=variation(c,'listening',['listen','nod','tilt','nod','lean'])
   livePose.play({expression:'neutral',gesture},calm?.35:.64)
   r.listen=now+(calm?7100:3700)+(c.listening%3)*420
  }
  return
 }
 if(!speaking){
  r.energy*=.8
  if(c.think&&now-c.think>1100&&!r.thinking&&!livePose.busy()){
   livePose.play({expression:'thinking',gesture:'none'},calm?.34:.62)
   r.thinking=true
  }
  return
 }
 if(!c.act?.started)return
 const onset=amp>.12&&amp>r.energy*1.27+.035
 r.energy+=(amp-r.energy)*.15
 if(onset&&now>=r.beat){
  livePose.pulse((.32+amp*.65)*(calm?.48:1),r.side)
  r.side*=-1
  r.beat=now+(calm?1150:540)
 }
 if(!r.gesture)r.gesture=now+(calm?6300:3100)
 if(now>=r.gesture&&amp>.055&&!livePose.busy()){
  const gesture=variation(c,'phrasing',['nod','tilt','lean','nod','up','listen'])
  livePose.play({expression:'neutral',gesture},calm?.35:.64)
  r.gesture=now+(calm?6900:3050)+(c.phrasing%3)*370
 }
}
function rememberMove(c,item){
 if(!c.avatar||!c.act||item.name!=='move_live2d'||c.act.finished)return
 const id=item.call_id
 if(typeof id!=='string'||!id||id.length>256||c.act.requests.size>=16)return
 let args=null
 if(typeof item.arguments==='string'&&item.arguments.length<=8192){
  try{args=JSON.parse(item.arguments)}catch{}
 }
 const valid=livePose.valid(args)&&(c.iro?
  typeof args.reply==='string'&&Array.from(args.reply).length<=800&&(!args.reply.trim()||/[\p{L}\p{N}]/u.test(args.reply)):
  typeof args.silent==='boolean')
 c.act.requests.set(id,valid?args:null)
}
function sendCueEvent(c,event){
 if(c!==call||c.channel.readyState!=='open')return false
 try{c.channel.send(JSON.stringify(event));return true}catch{return false}
}
function handleMove(c,e){
 if(!c.avatar||!c.act)return false
 const act=c.act
 if(e.type==='response.function_call_arguments.done'||e.type==='response.output_item.done'){
  rememberMove(c,e.item||e)
  return false
 }
 if(e.type!=='response.done')return false
 if(act.finished)return true
 const response=e.response
 for(const item of response.output||[])if(item.type==='function_call')rememberMove(c,item)
 if(!act.requests.size)return false
 act.finished=true
 if(response.status&&response.status!=='completed'){clearProgress(c);return true}
 const hasMessage=c.text||c.audioHeard||response.output?.some(x=>x.content?.some(p=>p.text||p.transcript||p.type==='audio'||p.type==='output_audio'))
 let selected=null,token
 for(const [id,args] of act.requests){
  const use=!!args&&!selected&&!act.followup
  if(use){selected=args;token=id}
  const output=JSON.stringify({accepted:use,spoken_by_app:!!(use&&c.iro&&!hasMessage&&args.reply.trim())})
  if(!sendCueEvent(c,{type:'conversation.item.create',item:{type:'function_call_output',call_id:id,output}})){
   clearProgress(c);return true
  }
 }
 act.requests.clear()
 if(selected){
  act.pose={gesture:selected.gesture,expression:selected.expression}
  if(selected.next_gesture)act.pose.next_gesture=selected.next_gesture
  if(act.started)livePose.play(act.pose)
 }
 // Plain text/audio already present always wins, and is never repeated.
 if(hasMessage)return false
 if(selected&&c.iro&&selected.reply.trim()){
  // One inference. Only the spoken field reaches captions and Irodori.
  speakText(c,selected.reply.trim(),true)
  return true
 }
 if(selected&&(c.iro||selected.silent)){
  startAct(act);clearProgress(c);c.think=0;c.last=Date.now()
  return true
 }
 // Native audio normally needs a continuation after a tool-only turn.
 // Disable all tools for this one reply. A late continuation after a
 // barge-in is identified by its metadata and cannot revive that pose.
 if(act.followup){clearProgress(c);return true}
 const key=token||'retry-'+c.response
 c.followup={key,act}
 const responseRequest={tool_choice:'none',metadata:{kohaku_move:key}}
 if(!sendCueEvent(c,{type:'response.create',response:responseRequest})){
  c.followup=null;clearProgress(c)
 }
 return true
}
