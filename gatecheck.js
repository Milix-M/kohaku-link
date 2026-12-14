const fs=require('fs'),assert=require('assert')
global.sampleRate=48000;global.AudioWorkletProcessor=class {constructor(){this.port={}}}
let Gate
global.registerProcessor=(name,implementation)=>{if(name==='first-phrase')Gate=implementation}
eval(fs.readFileSync('mic.js','utf8'))
const g=new Gate()
let original=[],sent=[]
function play(volume,ticks){
 for(let i=0;i<ticks;i++){
  const a=Float32Array.from({length:128},(_,j)=>volume*Math.sin(.13*j))
  const out=new Float32Array(128)
  g.process([[a]],[[out]])
  if(volume>0)original.push(...a)
  if(out.some(x=>x!==0))sent.push(...out)
 }
}
play(0,550);play(.09,235);play(0,250)
assert(!sent.length);g.port.onmessage({data:'ready'})
play(0,400);play(.11,230)
assert.deepStrictEqual(original,sent)
assert(g.size===0)
sent=[];g.port.onmessage({data:'mute'});play(.18,30)
assert(!sent.length)
g.port.onmessage({data:'open'});play(.2,1)
assert(sent.length===128)
console.log('gate: no leak; saved utterance sample-perfect; live passed; mute ok')
