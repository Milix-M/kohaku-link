class RoomMic extends AudioWorkletProcessor {
 constructor(){
  super()
  this.generation=0
  this.port.onmessage=e=>{this.generation=e.data;this.pos=this.area=this.time=0;this.frame=new Float32Array(320)}
 }
 process(inputs){
  const a=inputs[0]?.[0]
  if(!this.generation||!a)return true
  const interval=sampleRate/16000
  for(let i=0;i<a.length;i++){
   let remaining=1
   while(remaining>0){
    const part=Math.min(interval-this.time,remaining)
    this.area+=a[i]*part;this.time+=part;remaining-=part
    if(this.time>=interval-1e-7){
     this.frame[this.pos++]=this.area/interval
     this.time=this.area=0
     if(this.pos===320){
      this.port.postMessage({id:this.generation,samples:this.frame},[this.frame.buffer])
      this.frame=new Float32Array(320);this.pos=0
     }
    }
   }
  }
  return true
 }
}
registerProcessor('room-mic',RoomMic)

// Keep the first utterance while signaling completes. No audio leaves this node before 'ready'.
// Queue speech at its original rate. Shorten only silence to catch up with the live input.
class FirstPhrase extends AudioWorkletProcessor{
 constructor(){
  super()
  this.ring=new Float32Array(Math.floor(sampleRate*8))
  this.size=0;this.head=0;this.lastSound=0;this.ready=false;this.muted=false
  this.port.onmessage=e=>{
   if(e.data==='ready'){this.ready=true;return}
   this.muted=e.data==='mute'
   this.size=0;this.lastSound=0;this.head=0;this.ring.fill(0)
  }
 }
 process(inputs,outputs){
  const data=inputs[0]?.[0],out=outputs[0][0]
  if(!data||this.muted)return true
  const n=data.length,L=this.ring.length
  if(this.ready&&this.size===0){out.set(data);return true}
  let power=0
  for(let i=0;i<n;i++)power+=data[i]*data[i]
  const speech=power>n*.000049
  if(!this.ready){
   if(this.size+n>L){
    this.head=(this.head+n)%L;this.size-=n;this.lastSound=Math.max(0,this.lastSound-n)
   }
   for(let i=0;i<n;i++)this.ring[(this.head+this.size+i)%L]=data[i]
   this.size+=n
   if(speech)this.lastSound=this.size
   if(!this.lastSound&&this.size>sampleRate*.22){this.head=(this.head+n)%L;this.size-=n}
   return true
  }
  if(!this.lastSound){this.size=0;out.set(data);this.ring.fill(0);return true}
  for(let i=0;i<n;i++){
   const k=(this.head+i)%L
   out[i]=this.ring[k];this.ring[k]=0
  }
  this.size-=n;this.lastSound-=n;this.head=(this.head+n)%L
  if(speech||this.size-this.lastSound<sampleRate*.19){
   for(let i=0;i<n;i++)this.ring[(this.head+this.size+i)%L]=data[i]
   this.size+=n
   if(speech)this.lastSound=this.size
  }
  if(this.lastSound<=0){this.size=0;this.ring.fill(0)}
  return true
 }
}
registerProcessor('first-phrase',FirstPhrase)
