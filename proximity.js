// Offline upright-face detection, using the MIT-licensed pico v6 facefinder.
// See licenses/pico-LICENSE.txt and THIRD_PARTY.md for the model and layout.
function makeFaceScanner(model){
 const data=new DataView(model.buffer,model.byteOffset,model.byteLength)
 const count=data.getInt32(12,true),scale=data.getInt32(16,true)
 if(data.getInt32(0,true)!==6||data.getInt32(8,true)!==6||data.getInt32(20,true)!==16||
    24+448*count!==model.length||!count||!scale)throw Error('facefinder format')
 const bytes=new Int8Array(model.buffer,model.byteOffset,model.length)
 // Each tree has 63 pixel-pair tests, 64 signed tolerances, 64 leaves and a rejection threshold.
 function score(gray,width,pos,size){
  let sum=0,limit=0
  for(let base=24;base<bytes.length;base+=448){
   let node=1
   for(let depth=0;depth<6;depth++){
    const t=base+4*(node-1)
    const a=pos+((bytes[t]*size)>>8)*width+((bytes[t+1]*size)>>8)
    const b=pos+((bytes[t+2]*size)>>8)*width+((bytes[t+3]*size)>>8)
    node=2*node+(gray[a]-gray[b]<=bytes[base+252+node])
   }
   sum+=data.getInt16(base+316+2*(node-64),true)
   limit=data.getInt32(base+444,true)
   if(sum<=limit)return 0
  }
  return (sum-limit)/scale
 }
 return (gray,width,height)=>{
  const hits=[]
  // A face must span roughly one eighth of the long edge, independent of orientation.
  const longest=Math.max(width,height)
  if(Math.min(width,height)<20)return hits
  for(let size=Math.round(longest/8);size<=Math.min(width,height);size=Math.ceil(size*1.15)){
   const half=Math.ceil(size/2),step=Math.max(2,Math.round(size*.09))
   for(let y=half;y<=height-half;y+=step){
    for(let x=half;x<=width-half;x+=step){
     const q=score(gray,width,y*width+x,size)
     if(q>0)hits.push({x,y,size,q})
    }
   }
  }
  return hits
 }
}

// Require agreement between overlapping windows. Return only relative positions.
function nearbyFaces(hits,width,height){
 const faces=[]
 for(const hit of hits.sort((a,b)=>b.q-a.q)){
  if(hit.q<2||faces.length>=6)break
  const {x,y,size}=hit
  const close=b=>Math.abs(x-b.x)<size*.28&&Math.abs(y-b.y)<size*.28
  if(faces.some(close))continue
  let total=0
  for(const b of hits)if(close(b))total+=b.q
  if(total>=10)faces.push(hit)
 }
 return faces.map(({x,y,size})=>({x:x/width,y:y/height,w:size/width,h:size/height}))
}

function faceWorker(){
 let scan
 self.onmessage=({data})=>{
  if(data.model){
   scan=makeFaceScanner(Uint8Array.from(atob(data.model),c=>c.charCodeAt(0)))
   return
  }
  const {gray,width,height,at}=data
  // Recover contrast in dim rooms, with limited gain to avoid magnifying sensor noise.
  let total=0
  for(let i=0;i<gray.length;i++)total+=gray[i]
  const gain=Math.min(3,88*gray.length/Math.max(1,total))
  if(gain>1)for(let i=0;i<gray.length;i++)gray[i]=Math.min(255,gray[i]*gain)
  self.postMessage({at,faces:nearbyFaces(scan(gray,width,height),width,height)})
 }
}

// Only movement in the same part of the frame as a nearby face counts.
// The tracker retains change times, never a face image or an identity.
function approachTracker(w,h){
 const moved=new Float64Array(w*h)
 let lastMotion=-Infinity,previous=[],lastSeen=-Infinity
 function motion(gray,prev,delta,now){
  // Remove whole-frame exposure changes without losing a large, fast arrival.
  const threshold=13+Math.abs(delta)*.3
  let count=0
  for(let i=0;i<gray.length;i++){
   if(Math.abs(gray[i]-prev[i]-delta)>threshold){moved[i]=now;count++}
  }
  if(count>=20)lastMotion=now
  return now-lastMotion<1600
 }
 function confirm(faces,at){
  const nearby=faces.filter(f=>{
   const left=Math.max(0,Math.floor(w*(f.x-f.w/2))),right=Math.min(w,Math.ceil(w*(f.x+f.w/2)))
   const top=Math.max(0,Math.floor(h*(f.y-f.h/2))),bottom=Math.min(h,Math.ceil(h*(f.y+f.h/2)))
   let count=0
   for(let y=top;y<bottom;y++)for(let x=left;x<right;x++){
    const t=moved[y*w+x]
    if(t>0&&t<=at&&at-t<1600)count++
   }
   return count>=Math.max(8,(right-left)*(bottom-top)*.07)
  })
  if(!nearby.length)return false
  const matched=at>lastSeen&&at-lastSeen<1400&&nearby.some(f=>previous.some(p=>
   Math.abs(f.x-p.x)<f.w*.75&&Math.abs(f.y-p.y)<f.h*.75))
  previous=nearby;lastSeen=at
  return matched
 }
 return {motion,confirm}
}

// Use the existing camera. Start the worker only on movement during quiet hours.
// Keep one frame in flight so a slow device cannot build up a queue of images.
function watchApproach(w,h,model){
 const tracker=approachTracker(w,h)
 let worker,ctx,busy=false,next=0,timeout
 function clear(){
  clearTimeout(timeout)
  bodyRoom.classList.remove('nearby')
  worker?.terminate();worker=null
 }
 function start(){
  const source=[makeFaceScanner.toString(),nearbyFaces.toString(),'('+faceWorker.toString()+')()']
  const url=URL.createObjectURL(new Blob([source.join('\n')],{type:'text/javascript'}))
  try{worker=new Worker(url)}finally{URL.revokeObjectURL(url)}
  worker.onerror=()=>{clear();next=Infinity}
  worker.onmessage=({data:{faces,at}})=>{
   busy=false
   if(!worker||document.hidden||!inQuiet()||performance.now()-at>1400||!tracker.confirm(faces,at))return
   bodyRoom.classList.add('nearby')
   clearTimeout(timeout)
   timeout=setTimeout(()=>bodyRoom.classList.remove('nearby'),15000)
   next=at+4000
  }
  worker.postMessage({model})
  ctx=document.createElement('canvas').getContext('2d',{willReadFrequently:true})
 }
 function update(video,gray,prev,delta,now){
  if(!tracker.motion(gray,prev,delta,now)||busy||now<next||!video.videoWidth||!video.videoHeight)return
  try{
   if(!worker)start()
   const scale=160/Math.max(video.videoWidth,video.videoHeight)
   const width=Math.round(video.videoWidth*scale),height=Math.round(video.videoHeight*scale)
   if(ctx.canvas.width!==width||ctx.canvas.height!==height){ctx.canvas.width=width;ctx.canvas.height=height}
   ctx.drawImage(video,0,0,width,height)
   const pixels=ctx.getImageData(0,0,width,height).data
   ctx.clearRect(0,0,width,height)
   const mono=new Uint8Array(width*height)
   for(let i=0;i<mono.length;i++)mono[i]=(pixels[4*i]+2*pixels[4*i+1]+pixels[4*i+2])>>2
   worker.postMessage({gray:mono,width,height,at:now},[mono.buffer])
   busy=true;next=now+380
  }catch{clear();next=Infinity}
 }
 return {update,clear}
}
