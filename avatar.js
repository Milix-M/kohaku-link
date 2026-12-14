// The avatar has its own clock. A new cue eases from the current pose.
// The mouth aperture always belongs to the audio analyser.
const livePose=(()=>{
 const faces={neutral:'いつもの顔',smile:'にっこり',shy:'照れ',surprised:'びっくり',worried:'心配',thinking:'考え中',proud:'どや顔',pout:'むすっ',sleepy:'眠そう'}
 const groups=[
  ['基本',{none:'そのまま',nod:'うなずく',shake:'首を振る',tilt:'首をかしげる',bow:'おじぎ',wink:'ウィンク'}],
  ['元気',{jump:'ジャンプ',giggle:'くすくす',sway:'ゆらゆら',bounce:'ノリノリ',wink_right:'逆ウィンク',cheer:'決めポーズ'}],
  ['反応',{lean:'ぐっと寄る',listen:'聞き耳',recoil:'びくっ',double_take:'二度見',sulk:'そっぽ向く',doze:'うとうと'}],
  ['視線',{left:'左を見る',right:'右を見る',up:'見上げる',down:'うつむく',scan:'きょろきょろ',peek:'ひょっこり'}]
 ]
 const moves=Object.assign({},...groups.map(g=>g[1]))
 const known=(map,key)=>typeof key==='string'&&Object.prototype.hasOwnProperty.call(map,key)
 const valid=p=>p&&known(faces,p.expression)&&known(moves,p.gesture)&&
  (p.next_gesture===undefined||known(moves,p.next_gesture))
 let current=null,previous=null,accent=null,zoom=0
 const scales=new WeakMap()
 const clock=()=>performance.now()/1000
 function stop(){
  if(current)previous={cue:current,end:clock()}
  current=null;accent=null
 }
 function play(p,weight=1){
  if(!valid(p))return false
  stop()
  current={expression:p.expression,gesture:p.gesture,start:clock(),weight}
  if(p.next_gesture&&p.next_gesture!=='none'){
   current.next=p.next_gesture
   current.change=current.start+(['nod','wink','wink_right','recoil','shake'].includes(p.gesture)?1.45:2.25)
  }
  return true
 }
 function busy(){return !!current&&(!!current.next||clock()-current.start<2.68)}
 function pulse(strength,side){accent={at:clock(),strength,side}}
 function pose(v,model,action,t,fade){
  const a=t-action.start
  if(a<0||a>3.25)return
  const env=(start,rise,hold,end)=>range(start,rise,a)*range(end,hold,a)*fade
  const w=env(0,.32,2.21,3.18)
  const blend=(key,value,amount=w)=>{v[key]+=amount*(value-v[key])}
  const eyes=(x,y,f=w)=>{blend('EyeBallX',x,f);blend('EyeBallY',y,f)}
  const smile=(f)=>{blend('EyeLSmile',1,f);blend('EyeRSmile',1,f)}
  const close=(f)=>{v.EyeLOpen*=1-f;v.EyeROpen*=1-f}
  const brows=(left,right=left)=>{blend('BrowLY',left);blend('BrowRY',right)}
  const turn=(x,y,z,f=w)=>{
   blend('AngleX',x+.16*v.AngleX,f);blend('AngleY',y+.16*v.AngleY,f);blend('AngleZ',z+.16*v.AngleZ,f)
   blend('BodyAngleX',x*.28,f);blend('BodyAngleY',y*.28,f);blend('BodyAngleZ',z*.35,f)
  }
  switch(action.expression){
   case 'smile':
    blend('MouthForm',1);smile(w);brows(.37);blend('Cheek',.6)
    if(!['wink','wink_right','left','right','up','down','scan','double_take'].includes(action.gesture))close(env(.15,.38,.83,1.18))
    break
   case 'shy':
    blend('Cheek',1);blend('MouthForm',.72);brows(-.24,-.13)
    eyes(-.56,-.49,env(.1,.27,1.12,1.81));turn(-9,-11,-9);close(.23*w)
    break
   case 'surprised':
    brows(.98);blend('MouthForm',-.36);turn(0,13,3,env(0,.16,.54,1.19))
    model.y-=env(0,.15,.19,.64)*27
    break
   case 'worried':
    brows(-.62,-.47);blend('MouthForm',-.82);close(.17*w);turn(4,-9,8)
    break
   case 'proud':
    brows(.56,-.15);turn(-11,14,-8);blend('MouthForm',.92);close(.31*w)
    eyes(.3,-.32);blend('Cheek',.36)
    break
   case 'pout':
    brows(-.72,-.66);turn(-6,-6,6);blend('MouthForm',-.98);blend('Cheek',.86)
    close(.17*w);eyes(.36,.2)
    break
   case 'sleepy':
    brows(-.44,-.49);close(.58*w);blend('MouthForm',.08);eyes(-.23,-.34);turn(-3,-10,-7)
    break
   case 'thinking':
    brows(.62,-.26);eyes(.68,.67,env(.04,.26,1.38,2.05));turn(10,9,13)
    blend('MouthForm',-.2)
    break
  }
  const u=env(0,.26,1.44,2.11)
  switch(action.gesture){
   case 'nod':{
    const dip=env(.01,.29,.32,.58)+.72*env(.51,.77,.81,1.14)
    v.AngleY-=21*dip;v.BodyAngleY-=3.7*dip;model.y+=21*dip
    break
   }
   case 'shake':{
    const shift=Math.sin(2*Math.PI*(a-.04)/.78)*env(0,.17,1.17,1.65)
    v.AngleX+=24*shift;v.BodyAngleX+=4*shift;v.HairFront-=.3*shift
    break
   }
   case 'tilt':turn(-7,3,-23,env(0,.49,1.38,2.33));break
   case 'left':
   case 'right':{
    const side=action.gesture==='left'?-1:1
    eyes(.91*side,0,env(0,.15,1.39,1.7))
    turn(25*side,2,4*side,env(.05,.47,1.51,2.16))
    model.x+=33*side*u
    break
   }
   case 'bow':{
    const b=env(.02,.58,1.11,1.94)
    close(env(.11,.42,1.12,1.55));smile(b);turn(0,-29,0,b)
    model.y+=78*b;v.HairFront+=.38*b
    break
   }
   case 'wink':
   case 'wink_right':{
    const k=env(.12,.34,1.03,1.37)
    const d=action.gesture==='wink'?1:-1
    const side=d>0?'L':'R'
    v['Eye'+side+'Open']*=1-k;blend(d>0?'EyeROpen':'EyeLOpen',.98,k)
    blend('Eye'+side+'Smile',1,k);blend('Cheek',.96,u)
    blend('Brow'+side+'Y',.54,u);turn(-8*d,4,-15*d,u);model.x-=28*d*u
    break
   }
   case 'jump':{
    const hop=(from,to)=>{const p=sat((a-from)/(to-from));return p*(1-p)*4}
    const lift=hop(.19,.80)+.61*hop(.94,1.42)
    const land=env(0,.14,.19,.30)+env(.69,.82,.9,1.03)+.62*env(1.32,1.44,1.49,1.79)
    model.y+=32*land-87*lift;v.AngleY+=13*lift-9*land;v.BodyAngleY-=6*land
    v.HairBack+=.7*(land-lift);v.HairSide+=.65*(lift-land)
    break
   }
   case 'giggle':{
    const laugh=env(.06,.28,1.41,1.95)
    const bounce=(.5-.5*Math.cos(15*a))**2*laugh
    close(laugh);smile(laugh);blend('MouthForm',1,laugh);blend('Cheek',.84,laugh)
    turn(7,-12+7*bounce,11,laugh)
    model.y+=19*laugh-23*bounce
    v.BodyAngleY+=4*bounce;v.HairFront+=.43*bounce
    break
   }
   case 'sway':{
    const f=env(0,.38,2.29,2.95)
    const lead=Math.sin(5*a),trail=Math.sin(5*a-.54)
    turn(9*lead,3*Math.cos(10*a),-19*lead,f)
    model.x+=88*trail*f;model.y+=17*Math.cos(10*a-.66)*f
    v.BodyAngleZ+=4*f*(lead-trail)
    v.HairSide-=.69*f*Math.cos(5*a-.54)
    break
   }
   case 'bounce':{
    // Three progressively smaller bobs, each led by the upper body.
    const b=env(0,.13,1.61,2.12)*(1-a*.27)
    const beat=Math.sin(10*a)*b
    model.y+=42*beat
    v.BodyAngleY-=7*beat;v.AngleY-=17*Math.sin(10*a-.55)*b
    v.AngleZ+=8*Math.sin(5*a)*b;v.HairBack+=.62*Math.cos(10*a)*b
    break
   }
   case 'cheer':{
    const wind=env(0,.27,.31,.55)
    const up=env(.29,.52,1.11,1.83)
    turn(9*wind-13*up,21*up-19*wind,21*up-9*wind,Math.max(wind,up))
    model.y+=48*wind-43*up;model.x+=59*up-18*wind
    v.BodyAngleZ+=3*up;v.HairFront-=.6*env(.3,.45,.51,.94)
    blend('BrowLY',.92,up);blend('BrowRY',.72,up)
    break
   }
   case 'lean':{
    const approach=env(.04,.65,1.67,2.55)
    zoom+=.145*approach
    eyes(0,-.05,u);turn(-6,-6,9,env(.14,.78,1.43,2.46))
    model.x-=35*approach;model.y+=18*env(.64,1.06,1.22,1.77)
    v.HairSide+=.38*env(.12,.54,.69,1.28)
    break
   }
   case 'listen':{
    const f=env(0,.46,1.52,2.24)
    zoom+=.064*f
    turn(13,-4,19,f);eyes(-.29,.18,f)
    model.x+=72*f;v.BodyAngleX+=3*f;blend('BrowRY',.69,f)
    v.AngleY-=7*env(.79,1.06,1.1,1.35)
    break
   }
   case 'recoil':{
    const shock=env(0,.15,.32,.75)
    const recover=env(.44,.78,.85,1.49)
    zoom-=.09*shock
    model.x+=39*shock-14*recover;model.y-=34*shock-14*recover
    v.AngleY+=22*shock-10*recover;v.BodyAngleY+=7*shock-4*recover
    v.AngleZ-=13*shock-6*recover;v.HairFront-=.62*env(.05,.26,.33,.74)
    eyes(0,0,u);close(env(.58,.64,.69,.8))
    break
   }
   case 'double_take':{
    const glance=env(.03,.19,.38,.67)+env(.75,.9,1.64,2.13)
    const turnHead=env(.09,.33,.42,.7)+env(.8,1.05,1.72,2.42)
    const second=env(.77,.94,1.52,2.13)
    eyes(.93,.11,glance);turn(24,5,10,turnHead)
    blend('BrowLY',.97,second);blend('BrowRY',.91,second)
    model.x+=49*turnHead;model.y-=18*second;zoom+=.06*second
    break
   }
   case 'sulk':{
    const f=env(.1,.43,1.72,2.36)
    eyes(-.94,.32,env(0,.22,1.37,1.71));turn(-27,7,12,f)
    model.x-=67*f;v.BodyAngleX-=2*f
    close(env(.14,.27,.8,1.07));blend('MouthForm',-.79,f)
    break
   }
   case 'doze':{
    const drop=env(.03,1.27,1.49,1.74)
    const startle=env(1.51,1.77,1.83,2.21)
    close(env(0,.81,1.5,1.64));turn(6,-27,17,drop)
    v.AngleY+=17*startle;v.BodyAngleY+=5*startle
    model.y+=71*drop-24*startle;model.x+=31*drop
    v.HairFront+=.53*drop-.48*startle
    blend('BrowLY',.89,startle);blend('BrowRY',.89,startle)
    break
   }
   case 'up':
   case 'down':{
    const d=action.gesture==='up'?1:-1
    eyes(.14,.86*d,env(.01,.19,1.24,1.68))
    turn(5,24*d,3,env(.12,.56,1.38,2.07))
    model.y-=22*d*u;v.HairFront-=.31*d*u
    break
   }
   case 'scan':{
    const l=env(.03,.17,.71,1.05),r=env(.71,.95,1.69,1.96)
    eyes(.95*(r-l),.09,env(0,.11,1.95,2.22))
    const side=env(.86,1.26,1.74,2.27)-env(.1,.49,.79,1.23)
    v.AngleX+=20*side;v.BodyAngleX+=4*side;model.x+=46*side
    break
   }
   case 'peek':{
    const hide=env(0,.48,.61,.93)
    const appear=env(.38,.91,1.67,2.52)
    model.y+=145*hide-19*appear;model.x+=114*appear
    zoom+=.058*appear
    turn(-15,7,25,appear);eyes(-.58,.31,appear)
    close(env(.09,.27,.55,.72));v.HairBack-=.55*env(.57,.93,1,1.38)
    break
   }
  }
 }
 function mix(v,model,t){
  zoom=0
  if(current?.next&&t>=current.change){
   const first=current
   previous={cue:first,end:first.change}
   current={expression:first.expression,gesture:first.next,start:first.change,weight:first.weight}
  }
  if(previous){
   const f=range(previous.end+.26,previous.end,t)
   if(f>0)pose(v,model,previous.cue,t,f*previous.cue.weight)
   else previous=null
  }
  if(current){
   if(t-current.start>3.25)current=null
   else pose(v,model,current,t,current.weight)
  }
  // Accent the stress of a phrase, with the head following the eyebrows
  // and the hair following the head. Never drive the mouth from motion.
  if(accent){
   const a=t-accent.at
   if(a>.62)accent=null
   else{
    const weight=accent.strength
    const brow=range(0,.1,a)*range(.37,.1,a)*weight
    const lift=range(0,.16,a)*range(.48,.16,a)*weight
    const lag=range(.07,.24,a)*range(.62,.24,a)*weight
    v.BrowLY+=.26*brow;v.BrowRY+=.23*brow
    v.AngleY+=5*lift-2*lag;v.AngleZ+=accent.side*3*lift
    v.BodyAngleY+=1.6*lag;v.HairFront+=.28*(lag-lift)
    model.y-=11*lift
   }
  }
  // Scale from the original model transform every frame, not cumulatively.
  if(model.scale){
   if(!scales.has(model))scales.set(model,model.scale.x)
   const z=Math.max(-.10,Math.min(.16,zoom))
   const scale=scales.get(model)*(1+z)
   if(model.scale.x!==scale)model.scale.set(scale)
   model.x+=(model.x-512)*z
   model.y+=(model.y-124)*z
  }
 }
 return {faces,moves,groups,valid,play,stop,mix,pulse,busy}
})()
