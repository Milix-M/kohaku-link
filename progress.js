// One active turn. Its start is the server's end-of-speech notification,
// or the response creation event for a greeting with no previous speech.
const replyBox=$('replyProgress')
function clearProgress(c){
 if(c)c.turn=null
 replyBox.hidden=true
}
function beginProgress(c,stage){
 if(c!==call)return
 c.turn={start:performance.now(),stage,first:null,voice:null,scheduled:null}
 renderProgress(c,true)
}
function aiProgress(c,stage){
 if(c.turn?.stage===stage)return
 if(!c.turn)beginProgress(c,stage)
 if(!c.turn||c.turn.voice!==null||c.turn.first!==null)return
 c.turn.stage=stage
 renderProgress(c,true)
}
function stageText(stage,step,total){
 switch(stage){
  case 'waiting':return 'AI の応答待ち'
  case 'reply':return 'AI が返事を作成中'
  case 'compose':return '返事の文章を受信中'
  case 'remote':return 'AI の音声を受信中'
  case 'request':return '音声合成をリクエスト中'
  case 'queued':return '音声合成の順番待ち'
  case 'loading':return 'Irodori を起動中'
  case 'text':return '読み方と声を準備中'
  case 'sampling':return '声を合成中　'+step+' / '+total
  case 'decode':return '波形を生成中'+(total?'　'+step+' / '+total:'')
  case 'window':return '音声を生成中　'+step+' / '+total
  case 'tail':return '続きの波形を生成中'+(total?'　'+step+' / '+total:'')
  case 'cache':return '保存済みの音声を準備中'
  case 'ready':return '再生を準備中'
  default:return 'Irodori で音声を合成中'
 }
}
function voiceProgress(r,stage,step=0,total=0){
 if(r.hubProgress){r.hubProgress(stage,step,total);return}
 if(r===demo){
  if(!r.startedPlaying)$('speedInfo').textContent=stageText(stage,step,total)
  return
 }
 const c=call
 if(!c||c.iro!==r||phase!=='live'||c.heard)return
 if(!c.turn)beginProgress(c,'reply')
 const t=c.turn
 t.voice??=performance.now()
 t.stage=stage;t.step=step;t.total=total
 if(stage==='cache'&&t.scheduled===null)t.cached=true
 renderProgress(c,true)
}
function showText(id,value){
 const el=$(id)
 if(el.textContent!==value)el.textContent=value
}
const asSeconds=ms=>(Math.max(0,ms)/1000).toFixed(1)+' 秒'
function renderProgress(c,force=false,power=0){
 const t=c.turn
 if(!t||call!==c||phase!=='live'||c.heard)return
 const now=performance.now()
 if(t.first===null){
  if(c.iro&&t.scheduled!=null&&context.state==='running'){
   const output=context.getOutputTimestamp?.()
   const playhead=output?.contextTime>0?Math.min(output.contextTime,context.currentTime):context.currentTime
   if(playhead>=t.scheduled)t.first=now
  }else if(!c.iro&&power>.006)t.first=now
  if(t.first!==null)force=true
 }
 if(!force&&t.redraw>now)return
 t.redraw=now+100
 const playing=t.first!==null
 const gap=playing&&c.iro?.processing&&!c.iro.sources.size
 const streaming=t.stage==='window'&&c.iro?.processing&&c.iro.currentCue?.rolling
 if(playing&&!gap&&!streaming&&now-t.first>6000){if(!replyBox.hidden)replyBox.hidden=true;return}
 const pos=playing&&!gap?3:t.voice!==null?2:1
 const finished=playing&&!gap
 const name=finished?(streaming?'再生中・生成 '+t.step+' / '+t.total:'声が出るまで'):stageText(t.stage,t.step,t.total)
 showText('replyStep',name)
 showText('replyTime',asSeconds((finished?t.first:now)-t.start))
 if(t.display!==pos||replyBox.hidden){
  replyBox.dataset.step=pos
  replyBox.toggleAttribute('data-finished',finished)
  $('replyPath').hidden=finished
  $('replyStats').hidden=!finished
  const stages=$('replyPath').children
  for(let i=0;i<stages.length;i++){
   stages[i].classList.toggle('done',i+1<pos)
   stages[i].classList.toggle('current',i+1===pos)
  }
  stages[1].textContent=c.iro?'音声合成':'音声受信'
  t.display=pos
 }
 if(finished){
  const breakdown=t.voice===null?'AI の応答と音声受信':'AI 応答 '+asSeconds(t.voice-t.start)+'　'+(t.cached?'再生準備 ':'声の準備 ')+asSeconds(t.first-t.voice)
  showText('replyStats',breakdown)
 }
 replyBox.hidden=false
}

// Each packet has a tag and a big-endian payload length. HTTP chunks can
// split a header or contain several packets. Only complete PCM blocks play.
async function readSpeechFrames(body,r,signal,mode='auto'){
 const pending=[]
 let start=null,left=0,lead=0,ramp=0,started=false
 function release(){
  started=true
  for(const data of pending)enqueueSound(r,data)
  pending.length=0
 }
 function buffer(data){
  if(started){enqueueSound(r,data);return}
  pending.push(data)
  if(mode==='full')return
  if(start!==null&&mode==='auto'&&left>0){
   const seconds=total/96000
   const elapsed=(performance.now()-start)/1000
   let need
   if(ramp){
    // Check the deadline of every future block, accounting for the audio
    // that will already be queued when that block is due. The last block
    // may be shorter than its upper bound (Codec::decode, 25 fps).
    const rate=elapsed/seconds*1.14
    let before=0
    need=0
    for(let i=0;i<left;i++){
     const next=Math.min(19,5+2*(ramp+i))*.04
     need=Math.max(need,.065+(before+next)*rate-before)
     before+=next
    }
   }else{
    // 1.5–1.7 sent the largest window first.
    lead||=data.length/96000
    const rate=elapsed/seconds*1.18
    need=.08+lead*(rate+Math.max(0,rate-1)*(left-1))
   }
   if(seconds<need)return
  }
  release()
 }
 const stream=body.getReader(),head=new Uint8Array(5),audio=[]
 let used=0,chunk=null,offset=0,total=0,ended=false
 const decoder=new TextDecoder()
 try{
  for(;;){
   const {value,done}=await stream.read()
   if(signal.aborted)return
   if(done)break
   let p=0
   while(p<value.length){
    if(ended)throw Error('unexpected data')
    if(used<5){
     const n=Math.min(5-used,value.length-p)
     head.set(value.subarray(p,p+n),used);p+=n;used+=n
     if(used<5)continue
     const len=new DataView(head.buffer).getUint32(1)
     if(head[0]===69&&len===0){ended=true;continue}
     if(!len||!(head[0]===83&&len<=1024||head[0]===65&&len%2===0&&len<=12000000))throw Error('bad frame')
     chunk=new Uint8Array(len);offset=0
    }
    const take=Math.min(chunk.length-offset,value.length-p)
    chunk.set(value.subarray(p,p+take),offset);offset+=take;p+=take
    if(offset!==chunk.length)continue
    if(head[0]===83){
     const s=JSON.parse(decoder.decode(chunk))
     if(s.stage==='window'||s.stage==='ramp'){
      if(!Number.isInteger(s.step)||!Number.isInteger(s.steps)||s.step<1||s.steps<s.step||s.steps>4096)throw Error('bad progress')
      ramp=s.stage==='ramp'?s.step:0
      s.stage='window'
      start??=performance.now()
      left=s.steps-s.step
      if(r.currentCue)r.currentCue.rolling=true
     }
     voiceProgress(r,s.stage,s.step,s.steps)
    }else{
     if(total+chunk.length<=1200000)audio.push(chunk)
     total+=chunk.length
     buffer(chunk)
    }
    chunk=null;used=0
   }
  }
  if(!ended||!total)throw Error('incomplete speech')
  if(pending.length)release()
  if(total>1200000)return
  if(audio.length===1)return audio[0]
  const joined=new Uint8Array(total)
  let pos=0
  for(const part of audio){joined.set(part,pos);pos+=part.length}
  return joined
 }finally{stream.releaseLock()}
}
