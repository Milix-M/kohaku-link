// 16 kHz mono. Compute a compact sequence of cepstral features after a short utterance.
// A fixed, speaker-independent convolutional classifier detects ねぇ、こはく.
const keyword=(()=>{
 const N=512,B=26,D=13
 const ar=(n,f)=>Array.from({length:n},(_,i)=>f(i))
 const hann=ar(400,i=>.5-.5*Math.cos(i*2*Math.PI/399))
 const cos=ar(N,i=>Math.cos(i*2*Math.PI/N)),sin=ar(N,i=>Math.sin(i*2*Math.PI/N))
 const bins=ar(B+2,i=>Math.round((800*Math.pow(7800/800,i/(B+1))-700)*N/16000))
 const dct=ar(D,i=>ar(B,j=>Math.cos(Math.PI*(i+1)*(j+.5)/B)))
 function feature(a,s){
  const x=new Float64Array(N),y=new Float64Array(N)
  for(let i=0,j=0;i<N;i++){
   if(i<400)x[j]=hann[i]*(a[s+i]-.965*(a[s+i-1]||0))
   let k=N>>1;while(j&k){j^=k;k>>=1}j|=k
  }
  for(let n=1;n<N;n*=2)for(let i=0;i<N;i+=2*n)for(let j=i;j<i+n;j++){
   const p=(j-i)*N/(2*n),u=cos[p]*x[j+n]+sin[p]*y[j+n],v=cos[p]*y[j+n]-sin[p]*x[j+n]
   x[j+n]=x[j]-u;y[j+n]=y[j]-v;x[j]+=u;y[j]+=v
  }
  for(let i=0;i<N/2;i++)x[i]=x[i]*x[i]+y[i]*y[i]
  const band=ar(B,b=>{
   let e=0
   for(let k=bins[b];k<bins[b+2];k++)e+=x[k]*Math.min((k-bins[b])/(bins[b+1]-bins[b]),(bins[b+2]-k)/(bins[b+2]-bins[b+1]))
   return e
  })
  const floor=1e-8+Math.max(...band)*.00015
  for(let b=0;b<B;b++)band[b]=Math.log(floor+band[b])
  return dct.map(row=>row.reduce((t,c,i)=>t+c*band[i],0))
 }
 function extract(a){
  const rms=[]
  for(let s=0;s+400<=a.length;s+=240){
   let sum=0
   for(let i=s;i<s+400;i++)sum+=a[i]*a[i]
   rms.push(Math.sqrt(sum/400))
  }
  const peak=Math.max(...rms),th=Math.max(.001,peak*.055)
  let last=rms.length-1
  while(last>=0&&rms[last]<th)last--
  const lo=Math.max(0,rms.findIndex(x=>x>=th)-2),hi=Math.min(rms.length,last+4)
  if(hi-lo<18||hi-lo>150||peak<.008)return []
  const frames=ar(hi-lo,i=>feature(a,(i+lo)*240))
  const avg=ar(D,j=>frames.reduce((s,row)=>s+row[j],0)/frames.length)
  const spec=frames.map((r,i)=>{
   const v=r.map((x,j)=>(x-avg[j]*.78)*(j===0?.47:j<2?.78:1))
   const norm=Math.hypot(...v)+.001
   return [...v.map(x=>x/norm),Math.max(-1,Math.log(rms[lo+i]/peak+1e-6)/4)]
  })
  return spec.map((row,i)=>row.map((x,j)=>Math.round(1000*(x*.5+spec[Math.max(i-1,0)][j]*.25+spec[Math.min(i+1,spec.length-1)][j]*.25))/1000))
 }
 // 72 time steps, 14 features each. Only run after the local endpoint detector.
 const layers=wakeWeights.map(([scale,bias,encoded])=>{
  const bytes=atob(encoded)
  const weights=Float32Array.from(bytes,c=>(c.charCodeAt(0)<<24>>24)*scale)
  return {bias,weights}
 })
 function conv(input,width,layer,kernel,pool){
  const {bias,weights}=layer
  const steps=input.length/width,channels=bias.length
  const output=new Float32Array(steps/pool*channels)
  const stride=width*kernel,pad=width*(kernel>>1)
  for(let i=0;i<steps;i++){
   const start=i*width-pad,lo=Math.max(0,-start),hi=Math.min(stride,input.length-start)
   const offset=Math.floor(i/pool)*channels
   for(let j=0;j<channels;j++){
    let v=bias[j]
    const base=j*stride
    for(let k=lo;k<hi;k++)v+=input[start+k]*weights[base+k]
    // Max pooling over zero-initialized cells also applies ReLU.
    if(v>output[offset+j])output[offset+j]=v
   }
  }
  return output
 }
 function score(audio){
  const frames=extract(audio)
  if(frames.length<29)return -Infinity
  const input=new Float32Array(72*14)
  for(let i=0;i<72;i++){
   const t=i*(frames.length-1)/71,j=Math.min(Math.floor(t),frames.length-2)
   for(let k=0;k<14;k++)input[14*i+k]=frames[j][k]+(frames[j+1][k]-frames[j][k])*(t-j)
  }
  const first=conv(input,14,layers[0],5,2)
  const second=conv(first,24,layers[1],5,3)
  const last=conv(second,32,layers[2],3,3)
  return last.reduce((sum,x,i)=>sum+x*layers[3].weights[i],layers[3].bias[0])
 }
 // Raw classifier margins, not probabilities. Keep the old three cutoffs exact.
 function threshold(value){
  if(typeof value==='number'&&Number.isFinite(value))return Math.min(9,Math.max(-3,value))
  return value==='careful'?6:value==='sensitive'?-1:1
 }
 function matches(audio,sensitivity){return score(audio)>=threshold(sensitivity)}
 return {matches,score,threshold}
})()
function combine(frames){
 const a=new Float32Array(frames.length*320)
 frames.forEach((f,i)=>a.set(f,i*320))
 return a
}
class Endpoint {
 constructor(chat,done){
  this.chat=chat;this.done=done;this.base=.002;this.reset()
 }
 reset(){this.audio=[];this.active=false;this.loud=0;this.quiet=0;this.count=0;this.long=false}
 feed(frame){
  let power=0
  for(let i=0;i<frame.length;i++)power+=frame[i]*frame[i]
  const level=Math.sqrt(power/frame.length)
  const above=level>Math.max(this.active?.004:.007,this.base*(this.active?1.95:3.15))
  if(!this.active&& !above)this.base+=(Math.min(.04,level)-this.base)*.044
  this.audio.push(frame)
  if(!this.active){
   if(this.audio.length>12)this.audio.shift()
   this.count=above?this.count+1:Math.max(0,this.count-1)
   if(this.count>=3){this.active=true;this.loud=this.count}
  }else{
   if(above)this.loud++
   this.quiet=above?0:this.quiet+1
   if(!this.chat&&this.audio.length>145){this.long=true;this.audio.shift()}
   // A brief first syllable (ねぇ) can be followed by a longer pause.
   const endFrames=this.chat?46:this.loud<=22?32:22
   if(this.quiet>=endFrames||(this.chat&&this.audio.length>=1250)){
    const ready=this.loud>=7&&!this.long
    const a=ready?combine(this.audio.slice(0,this.audio.length-Math.max(0,this.quiet-6))):null
    this.reset()
    if(a)this.done(a)
   }
  }
  return level
 }
}
