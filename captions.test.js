const assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm')
const elements={captionMode:{},subtitle:{hidden:true,textContent:''}}
const s=fs.readFileSync('talk.js','utf8')
const source=s.slice(s.indexOf('// Cue times'),s.indexOf('function updateCall(c)'))
const mock={startAct(){},prefs:{},$:id=>elements[id],captionTimer:0,clearTimeout,phase:'live',context:{state:'running',currentTime:0},call:{iro:{cues:[]}},react:()=>'nod',roomLine(t){elements.subtitle.textContent=t;elements.subtitle.hidden=false}}
vm.createContext(mock);vm.runInContext(source,mock)
const sub=elements.subtitle, tick=t=>{mock.context.currentTime=t;mock.updateSubtitles(mock.call,0)}
assert.equal(elements.captionMode.value,'ready')
const a={start:2,end:5,caption:'first'},b={start:5,end:8,caption:'second'}
const r=mock.call.iro;r.cues.push(a,b)
tick(2.1);assert.ok(sub.hidden)
a.complete=true;tick(2.4);assert.equal(sub.textContent,'first')
b.complete=true;tick(4.99);assert.equal(sub.textContent,'first')
tick(5.03);assert.equal(sub.textContent,'second')
mock.clearReplyText()
elements.captionMode.value='start'
r.cues.push({start:8,end:12,caption:'third'})
tick(7.8);assert.ok(sub.hidden)
tick(8.1);assert.equal(sub.textContent,'third')
mock.clearReplyText();mock.call={pendingTranscript:'voice'}
tick(10);assert.ok(sub.hidden)
mock.updateSubtitles(mock.call,0.05)
assert.equal(sub.textContent,'voice')
mock.clearReplyText();elements.captionMode.value='early';mock.call={pendingTranscript:'early'};tick(12)
assert.equal(sub.textContent,'early')
console.log('caption modes, streaming, queued playback and remote audio OK')
