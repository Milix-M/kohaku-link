// Synthetic 16 kHz mono fixtures. No microphone, network or saved profile.
const assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm')
const wakeWeights=JSON.parse(fs.readFileSync('wake-weights.json'))
const {keyword,Endpoint}=vm.runInNewContext(
 fs.readFileSync('wake.js','utf8')+';({keyword,Endpoint})',{wakeWeights,atob,Math})
function sample(name){
 const data=fs.readFileSync('tests/wake/'+name+'.ulaw')
 return Float32Array.from(data,byte=>{
  const b=255-byte
  const value=(((b&15)*8+132)<<((b>>4)&7))-132
  return (b&128?-value:value)/32768
 })
}
function detections(samples){
 let hits=0
 const detector=new Endpoint(false,audio=>{if(keyword.matches(audio,'normal'))hits++})
 const padded=new Float32Array(samples.length+17600)
 padded.set(samples,4800)
 for(let i=0;i+320<=padded.length;i+=320)detector.feed(padded.subarray(i,i+320))
 return hits
}
for(const name of ['wakea','quickb'])assert.equal(detections(sample(name)),1,name)
for(const name of ['otherb','shorta'])assert.equal(detections(sample(name)),0,name)
assert.equal(detections(new Float32Array(16000)),0)
assert.equal(detections(Float32Array.from({length:16000},(_,i)=>.2*Math.sin(i*.4))),0)
assert.equal(detections(new Float32Array(60000).fill(.1)),0)
for(const [preset,threshold] of [['normal',1],['careful',6],['sensitive',-1],[2.25,2.25],[-20,-3],[99,9],[NaN,1]]){
 assert.equal(keyword.threshold(preset),threshold)
}
for(const name of ['wakea','quickb','otherb','shorta']){
 const audio=sample(name),score=keyword.score(audio)
 for(const cutoff of [-3,-1,1,2.25,6,9])assert.equal(keyword.matches(audio,cutoff),score>=cutoff)
}
console.log('Built-in wake detection, two voices, different name, partial phrase, silence, tone and long input OK')
