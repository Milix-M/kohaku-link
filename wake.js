// 16 kHz mono. Compute a compact sequence of cepstral features after a short utterance.
// Compare the enrollment clips with a slope-limited dynamic time warp.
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
  const lo=Math.max(0,rms.findIndex(x=>x>=th)-2),hi=Math.min(rms.length,rms.findLastIndex(x=>x>=th)+4)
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
 function distance(a,b){
  const n=a.length,m=b.length
  if(Math.min(n,m)<.60*Math.max(n,m)||!m||!n)return 9
  const d=ar(n+1,()=>new Float32Array(m+1).fill(99))
  d[0][0]=0
  for(let i=1;i<=n;i++)for(let j=1;j<=m;j++){
   if(Math.abs(i/n-j/m)>.26)continue
   let cost=0
   for(let k=0;k<=D;k++)cost+=(a[i-1][k]-b[j-1][k])**2
   d[i][j]=Math.min(d[i-1][j-1],d[i-1][j]+.09,d[i][j-1]+.09)+cost
  }
  return d[n][m]*2/(n+m)
 }
 return {extract,distance}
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
   if(this.quiet>=(this.chat?46:24)||(this.chat&&this.audio.length>=1250)){
    const ready=this.loud>=7&&!this.long
    const a=ready?combine(this.audio.slice(0,this.audio.length-Math.max(0,this.quiet-6))):null
    this.reset()
    if(a)this.done(a)
   }
  }
  return level
 }
}
