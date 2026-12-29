// No microphone or external services. Run with node voice-session.test.js.
const assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm')
const read=file=>fs.readFileSync(file,'utf8')
const talk=read('talk.js'),hub=read('hub.js'),els={},ducks=[],cues=[]
const $=name=>els[name]??={}
let now=52_000,quiet=false
const m=vm.createContext({
 $,Date:{now:()=>now},document:{hidden:false},sound:true,inQuiet:()=>quiet,
 window:{echoDuck:active=>ducks.push(active)},voiceTone:freq=>cues.push(freq)
})
vm.runInContext(talk.slice(talk.indexOf('let lastSignal'),talk.indexOf('function voiceTone'))+
 talk.slice(talk.indexOf('function voiceCue'),talk.indexOf('const liveTalk='))+
 hub.slice(hub.indexOf('let turnsLeft'),hub.indexOf('function note('))+
 ';this.log=captionLog;this.count=()=>[turnsLeft,sessionDeadline];this.left=det=>{listen=det;return silenceLeft()}',m)
for(const [duration,limit] of [[60,3_600_000],[30,1_800_000],[0,1_800_000],[90,1_800_000]]){
 assert.equal(m.sessionDuration(duration),limit)
 const call={duration:limit,started:now,last:now+limit-5}
 assert.equal(m.remainingCall(now+limit-1,call,7000),1)
 assert.equal(m.remainingCall(now+limit,call,7000),0)
 call.last=now
 assert.equal(m.remainingCall(now+7000,call,7000),0)
}
$('hubFollow').checked=true
$('followLimit').value='60';m.followCount()
assert.deepEqual(Array.from(m.count()),[Infinity,now+3_600_000])
$('followLimit').value='0';m.followCount()
assert.deepEqual(Array.from(m.count()),[5,0])
const waiting={until:now+7000,detector:{active:false}}
assert.equal(m.left(waiting),7)
now+=6001
assert.equal(m.left(waiting),1)
waiting.detector.active=true
assert.equal(m.left(waiting),0)
$('voiceCues').checked=true
for(const kind of ['ready','sent','end'])m.voiceCue(kind)
quiet=true;m.voiceCue('ready')
assert.deepEqual(cues,[700,980,580,410])
$('voiceEdge').checked=true
for(const state of ['listening','thinking','speaking','muted','']){
 m.signalVoice(state);assert.equal($('voiceFrame').className,state)
}
assert.deepEqual(ducks,[true,false])
m.recordCaption('user','','u1')
m.recordCaption('assistant','おはよう','a1')
m.recordCaption('user','やあ','u1')
assert.equal(m.log[0].text,'やあ')
assert.equal(m.log[1].text,'おはよう')
for(let i=0;i<110;i++)m.recordCaption('assistant',String(i))
assert.equal(m.log.length,100)
assert.equal(m.log[0].text,'10')
console.log('Voice duration, silence, cues, frame, audio focus and in-memory captions OK')
