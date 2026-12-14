// Location stays in memory. Only rounded coordinates are sent to Open-Meteo.
const roomWeather=(()=>{
 const note=$('weatherNote'),city=$('city')
 let mode=prefs.weatherMode||'auto',place=prefs.weatherCity||prefs.city||''
 let report=null,active,updated=0,denied=false
 const halfHour=1800000
 const rounded=x=>Math.round(x*100)/100
 const label=c=>c===0?'快晴':c===1?'晴れ':c===2?'晴れ時々曇り':c===3?'曇り':
  c<=48?'霧':c<=57?'霧雨':c<=67?'雨':c<=77?'雪':c<=82?'にわか雨':c<=86?'雪':'雷雨'
 const cloud='M9 23C1 23 1 12 8 12C11 3 23 5 24 14C31 14 32 23 24 23Z'
 const icon=c=>c<2?'M16 8a8 8 0 1 0 .1 0M16 1v3m0 24v3M1 16h3m24 0h3M5 5l2 2m18 18 2 2M5 27l2-2M25 7l2-2':
  cloud+(c>=95?'M17 19l-4 6h5l-4 6':c>=51?'M11 26l-2 4m8-4-2 4m8-4-2 4':'')
 function locate(){
  return new Promise((resolve,reject)=>{
   if(!navigator.geolocation||denied)return reject(Error('位置情報を利用できません。'))
   navigator.geolocation.getCurrentPosition(({coords})=>resolve({name:'現在地',latitude:coords.latitude,longitude:coords.longitude}),
    err=>{denied=err.code===1;reject(Error(denied?'位置情報が許可されていません。':'現在地を取得できませんでした。'))},
    {enableHighAccuracy:false,timeout:12000,maximumAge:600000})
  })
 }
 async function request(base,params,signal){
  const res=await fetch(base+'?'+new URLSearchParams(params),{signal,referrerPolicy:'no-referrer',credentials:'omit'})
  if(!res.ok)throw Error('weather')
  return res.json()
 }
 async function find(name,signal){
  const {results}=await request('https://geocoding-api.open-meteo.com/v1/search',{language:'ja',count:1,name},signal)
  if(!results?.length)throw Error('city')
  return results[0]
 }
 function parse(raw,name){
  const cur=raw.current,d=raw.daily
  if(!Number.isFinite(cur?.temperature_2m)||!Number.isFinite(cur.weather_code))throw Error('weather')
  const days=[0,1,2].map(i=>{
   const lo=d.temperature_2m_min[i],hi=d.temperature_2m_max[i],code=d.weather_code[i],rain=d.precipitation_probability_max?.[i]
   if(![lo,hi,code].every(Number.isFinite))throw Error('weather')
   return {lo:Math.round(lo),hi:Math.round(hi),label:label(code),rain:Number.isFinite(rain)?Math.round(rain):null}
  })
  return {name,days,code:cur.weather_code,temp:Math.round(cur.temperature_2m)}
 }
 function display(value){
  report=value
  $('conditions').hidden=$('outlook').hidden=!value
  if(!value)return
  const {temp,code,days:[today,tomorrow]}=value
  $('climate').setAttribute('d',icon(code))
  $('meteo').textContent=temp+'°  '+label(code)
  $('todayRange').textContent='↑ '+today.hi+'°　↓ '+today.lo+'°'
  $('outlook').textContent='明日　'+tomorrow.label+'　'+tomorrow.hi+'° / '+tomorrow.lo+'°'+(tomorrow.rain===null?'':'　降水 '+tomorrow.rain+'%')
 }
 async function refresh(next=mode,name=place,manual=false){
  active?.abort()
  const controller=active=new AbortController(),signal=controller.signal
  const timer=setTimeout(()=>controller.abort(),25000)
  function remember(){
   mode=next;place=name
   try{prefs.weatherMode=mode;prefs.weatherCity=place}catch{}
  }
  try{
   if(next==='off'){
    remember();display(null);note.textContent='天気をオフにしました。';return
   }
   note.textContent=next==='auto'?'現在地を確認しています…':'地域を確認しています…'
   let point,backup=false
   if(next==='auto'){
    try{point=await locate()}
    catch(e){
     if(active!==controller)return
     if(!name||manual){note.textContent=e.message+' 市区町村を入力することもできます。';display(null);return}
     point=await find(name,signal);backup=true
    }
   }else point=await find(name,signal)
   if(active!==controller)return
   const {latitude,longitude}=point
   if(![latitude,longitude].every(Number.isFinite))throw Error('city')
   const raw=await request('https://api.open-meteo.com/v1/forecast',{
    latitude:rounded(latitude),longitude:rounded(longitude),timezone:'auto',forecast_days:3,
    current:'temperature_2m,weather_code',
    daily:'weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max'
   },signal)
   if(active!==controller)return
   const value=parse(raw,point.name)
   if(manual)remember()
   updated=Date.now();display(value)
   const reason=backup?'現在地が不明のため、指定地域を表示中。':''
   note.textContent=reason+value.name+' の予報　'+stamp().slice(-5)+' 更新'
   if(next==='city'||backup)$('meteo').textContent=point.name+'　'+$('meteo').textContent
  }catch(e){
   if(active!==controller)return
   if(!manual||Date.now()-updated>halfHour)display(null)
   note.textContent=e.message==='city'?'地域が見つかりません。市区町村名を確認してください。':'天気を取得できませんでした。通信を確認してください。'
  }finally{clearTimeout(timer);if(active===controller)active=null}
 }
 function summary(){
  if(!report)return {}
  const {name,temp,code,days}=report
  const forecasts=days.map((d,i)=>['今日','明日','明後日'][i]+'の'+name+'の予報は'+d.label+'、最高'+d.hi+'℃、最低'+d.lo+'℃'+(d.rain===null?'':'、降水確率は'+d.rain+'%')+'だよ。')
  return {weather:name+'は今、'+label(code)+'で'+temp+'℃',forecasts}
 }
 city.value=place
 $('chooseCity').onsubmit=e=>{
  e.preventDefault()
  if(!city.value.trim()){note.textContent='市区町村を入力してください。';return}
  refresh('city',city.value.trim(),true)
 }
 $('locate').onclick=()=>{denied=false;refresh('auto',place,true)}
 $('weatherOff').onclick=()=>refresh('off')
 function update(){
  if(document.hidden||active||mode==='off')return
  if(Date.now()-updated>=halfHour)refresh()
 }
 document.addEventListener('visibilitychange',update)
 setInterval(update,60000)
 if(mode==='off')note.textContent='天気はオフです。'
 else update()
 return {summary}
})()
