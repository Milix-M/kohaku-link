const assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm')
const read=name=>fs.readFileSync(name,'utf8')
const app=read('talk.js')
const events=app.slice(app.indexOf('function onEvent(c,e)'),app.indexOf('function updateCall(c)'))
const cut=app.slice(app.indexOf('function cutReply(c)'),app.indexOf('async function beginCall()'))
const messages=[],lines=[],labels=[],acts=[],failures=[]
let time=0
const elements={captionMode:{},subtitle:{hidden:true,textContent:''},cutCall:{},inputCaptions:{checked:false}}
const mock={
 performance:{now:()=>time*1000},range:(a,b,x)=>Math.min(1,Math.max(0,(x-a)/(b-a))),
 sat:x=>Math.min(1,Math.max(0,x)),prefs:{},$:id=>elements[id],phase:'live',
 captionTimer:0,clearTimeout,context:{state:'running',currentTime:0},call:null,recordCaption(){},
 react:()=> 'jump',perform:name=>acts.push(name),roomLine:t=>labels.push(t),
 clearProgress(c){c.turn=null},resetReader(r){if(r)r.cues=[]},beginProgress(c,stage){c.turn={stage}},aiProgress(){},
 fail:t=>failures.push(t),waitAgain:()=>acts.push('end'),mode:'direct',
 speakText(c,t){lines.push(t);c.text=t;c.iro.cues.push({act:c.act,start:1,end:5,complete:false,caption:t})}
}
vm.createContext(mock)
vm.runInContext([read('avatar.js'),'globalThis.pose=livePose',read('avatar-call.js'),cut,events,app.slice(app.indexOf('function localEvent(c,e)'),app.indexOf('let keyState='))].join('\n'),mock)
const pose=mock.pose
function frame(t,m={x:0,y:0}){
 const v={EyeLOpen:1,EyeROpen:1,MouthOpenY:.432}
 for(const key of 'MouthForm EyeBallX EyeBallY EyeLSmile EyeRSmile BrowLY BrowRY AngleX AngleY AngleZ BodyAngleX BodyAngleY BodyAngleZ HairFront HairBack HairSide Cheek'.split(' '))v[key]=0
 pose.mix(v,m,t)
 assert.equal(v.MouthOpenY,.432)
 assert.ok(Object.values({x:m.x,y:m.y,...v}).every(Number.isFinite))
 return v
}
for(const gesture of Object.keys(pose.moves))for(const expression of Object.keys(pose.faces)){
 time+=5;assert.ok(pose.play({expression,gesture}))
 for(let i=0;i<85;i++)frame(time+i/24)
 assert.equal(frame(time+4).Cheek,0)
}
for(const bad of ['__proto__','constructor',34,null,{toString:null}])assert.ok(!pose.valid({expression:'smile',gesture:bad}))
time+=5
const send=(type,fields={})=>mock.onEvent(mock.call,{type,...fields})
function start(local,enabled=true){
 const c=mock.call={avatar:enabled,player:{},blocked:new Set(),channel:{readyState:'open',send:data=>messages.push(JSON.parse(data))}}
 if(local)c.iro={pending:'',cues:[]}
 messages.length=lines.length=labels.length=acts.length=0
 send('response.created',{response:{id:'r'}})
 return c
}
function invoke(args,opts={}){
 const item={type:'function_call',name:'move_live2d',call_id:'abc',arguments:JSON.stringify(args)}
 send('response.function_call_arguments.done',{...item,type:'response.function_call_arguments.done',response_id:'r'})
 if(opts.cancel)send('input_audio_buffer.speech_started')
 const output=opts.empty?[]:[item]
 const done={response:{id:'r',status:'completed',output}}
 send('response.done',done)
 if(opts.duplicate)send('response.done',done)
}
const move={expression:'shy',gesture:'wink'}
let c=start(true)
invoke({...move,reply:'もちろん。'},{duplicate:true})
assert.deepEqual(lines,['もちろん。'])
assert.equal(messages.length,1)
assert.equal(messages[0].item.type,'function_call_output')
assert.equal(messages[0].item.call_id,'abc')
mock.context.currentTime=.96;mock.updateSubtitles(c,0);assert.equal(frame(time+.7).Cheek,0)
mock.context.currentTime=1.03;mock.updateSubtitles(c,.1)
assert.equal(frame(time+.7).EyeLOpen,0);assert.ok(frame(time+.7).EyeROpen>.9)
assert.equal(labels.length,0)
c.iro.cues[0].complete=true;mock.updateSubtitles(c,0)
assert.deepEqual(labels,['もちろん。']);assert.equal(acts.length,0)
time+=.7;send('input_audio_buffer.speech_started');assert.equal(frame(time+.3).Cheek,0)
time+=4;c=start(true);invoke({...move,reply:''},{empty:true})
assert.equal(frame(time+.75).EyeLOpen,0);assert.equal(lines.length,0);assert.equal(c.turn,null)
time+=4;c=start(true);invoke({...move,reply:'読まないで'},{cancel:true})
assert.equal(messages.length,0);assert.equal(lines.length,0);assert.equal(frame(time+.75).Cheek,0)
c=start(true);invoke({expression:'__proto__',gesture:'wink',reply:'bad'})
assert.equal(lines.length,0);assert.equal(JSON.parse(messages[0].item.output).accepted,false)
assert.equal(messages[1].response.tool_choice,'none')
c=start(false);invoke({...move,silent:false})
assert.equal(messages.length,2);assert.equal(messages[1].type,'response.create')
const metadata=messages[1].response.metadata
send('response.created',{response:{id:'s',metadata}})
mock.updateSubtitles(c,0);assert.equal(frame(time+.7).Cheek,0)
mock.updateSubtitles(c,.1);assert.equal(frame(time+.7).EyeLOpen,0)
time+=4;c=start(false);invoke({...move,silent:true});assert.equal(messages.length,1)
assert.equal(frame(time+.7).EyeLOpen,0)
time+=4;c=start(false);invoke({...move,silent:false});send('input_audio_buffer.speech_started');send('input_audio_buffer.speech_stopped')
send('response.created',{response:{id:'stale',metadata}});assert.ok(c.blocked.has('stale'))
assert.equal(frame(time+.7).Cheek,0)
c=start(true,false)
send('response.output_text.done',{response_id:'r',text:'普通の返事'})
assert.deepEqual(lines,['普通の返事']);assert.equal(messages.length,0)
send('response.function_call_arguments.done',{name:'end_conversation',response_id:'r'})
assert.deepEqual(acts,['wave','end'])
assert.deepEqual(failures,[])
assert.equal(Object.keys(pose.moves).length,24)
assert.equal(Object.keys(pose.faces).length,9)
assert.equal(pose.groups.length,4)
for(const bad of ['constructor','jump()',42,[],null])assert.ok(!pose.valid({...move,next_gesture:bad}))
time+=5;c=start(true)
invoke({expression:'proud',gesture:'nod',next_gesture:'wink_right',reply:''})
assert.ok(frame(time+.31).AngleY<0)
assert.equal(frame(time+2.17).EyeROpen,0)
assert.ok(frame(time+2.17).EyeLOpen>.9)
time+=5;c=start(true)
invoke({expression:'proud',gesture:'lean',next_gesture:'wink_right',reply:''})
const model={x:-298,y:124,scale:{x:2,set(n){this.x=n}}}
for(let i=0;i<30;i++){
 model.x=-298;model.y=124;frame(time+1,model)
 assert.ok(Math.abs(model.scale.x-2.29)<.0001)
}
time+=1;send('input_audio_buffer.speech_started')
frame(time+.4,model);assert.equal(model.scale.x,2)
assert.equal(frame(time+2).EyeROpen,1)
const moves=[],pulses=[]
const play=pose.play,pulse=pose.pulse
pose.play=(p,w)=>{moves.push([p.gesture,w]);return play(p,w)}
pose.pulse=(...args)=>{pulses.push(args);pulse(...args)}
function tick(dt,amp=0){
 time+=dt
 mock.animateTurn(c,amp,amp>0,time*1000)
 return frame(time)
}
time+=5;c=start(true);c.motionStyle='vtuber';c.heard=time*1000
tick(.1);assert.equal(moves.length,0)
tick(.3);tick(4.4)
assert.deepEqual(moves.map(x=>x[0]),['listen','nod'])
c.heard=0;c.think=time*1000;tick(3.2)
assert.equal(moves.at(-1)[0],'none')
mock.startAct(c.act,c,'ありがとう！')
mock.startAct(c.act,c,'やった！')
assert.equal(moves.at(-1)[0],'bow')
tick(.1,.44);tick(.05,.90)
assert.equal(pulses.length,1)
tick(.65,.97);assert.equal(pulses.length,2)
assert.ok(pulses[0][1]===-pulses[1][1])
tick(3,.53);assert.equal(moves.at(-1)[0],'nod')
tick(4,.5);assert.equal(moves.at(-1)[0],'tilt')
time+=5;c=start(true);c.motionStyle='calm';mock.startAct(c.act,c,'あはは')
assert.deepEqual(moves.at(-1),['giggle',.42])
const n=moves.length;tick(.1,.4);tick(4,.5);assert.equal(moves.length,n)
for(const style of ['vtuber','manual']){
 time+=5;c=start(true,style==='manual');c.motionStyle=style
 mock.startAct(c.act,c,'あはは');tick(1,.8);tick(4,.5)
 assert.equal(moves.length,n)
}
console.log('All 216 combinations, lips, timing, duplicate calls, interruption, native audio and opt-out OK')
