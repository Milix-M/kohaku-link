// Optional device-direct features. The native bridge owns credentials, API routes
// and hardware confirmation. No model output is ever sent to the command parser.
;(()=>{
 if(!window.EchoNet)return
 const bridge=window.EchoNet,jobs=new Map(),byId=id=>document.getElementById(id)
 let seq=Math.floor(Math.random()*1e8)+1,revision=0,config={},report=null,request=null,loading=null
 let timer=0,failed=false,nextTry=0,streak=0,dialog=null,settingsTab='ai',week=null
 const aborted=()=>new DOMException('中止','AbortError')
 function call(action,payload={},signal){
  return new Promise((resolve,reject)=>{
   if(signal?.aborted)return reject(aborted())
   const id=seq++
   function stop(err){
    if(!jobs.has(id))return
    bridge.cancel(id)
    finish({error:err})
   }
   function abort(){stop(aborted())}
   function finish({error,value}){
    clearTimeout(t)
    signal?.removeEventListener('abort',abort)
    jobs.delete(id)
    if(error)reject(typeof error==='string'?Error(error):error)
    else resolve(value)
   }
   const t=setTimeout(()=>stop(Error(action==='switch'?'家電の状態を確認してね。':'通信がタイムアウトしました。')),action==='switch'?64000:50000)
   jobs.set(id,finish)
   signal?.addEventListener('abort',abort,{once:true})
   if(!bridge.request(id,action,JSON.stringify(payload)))finish({error:'画面に戻ってからもう一度試してね。'})
  })
 }
 function result(id,reply){jobs.get(id)?.(reply)}
 function abortAll(){
  for(const [id,finish] of jobs){
   bridge.cancel(id);finish({error:aborted()})
  }
  clearTimeout(timer)
  request=loading=null
 }
 const clean=value=>value.normalize('NFKC').replace(/[\s、。,.!?！？]/g,'')
 function deviceCommand(line){
  const m=clean(line).match(/^(?:部屋の|お部屋の)?(エアコン|照明|電気|ライト)を?(つけて|付けて|点けて|入れて|オン(?:にして)?|けして|消して|切って|止めて|オフ(?:にして)?)(?:ください|下さい|ね)?$/)
  if(!m)return null
  return {device:m[1]==='エアコン'?'ac':'light',on:/^(つ|付|点|入|オン)/.test(m[2])}
 }
 function weatherCommand(line){
  const m=clean(line).match(/^(今|現在|今日|明日|あした|明後日|あさって|週間|今週|一週間|1週間)?の?(?:お?天気(?:予報)?|予報|降水確率|最高気温|最低気温)(?:は|を?教えて|は?どう|は?どんな感じ)?$/)
  if(!m)return null
  return /週間|今週/.test(m[1])?'week':/^(今|現在)$/.test(m[1])?'current':/明後日|あさって/.test(m[1])?2:/明日|あした/.test(m[1])?1:0
 }
 const label=code=>code===0?'快晴':code===1?'晴れ':code===2?'晴れ時々曇り':code===3?'曇り':
  code<=48?'霧':code<=57?'霧雨':code<=67?'雨':code<=77?'雪':code<=82?'にわか雨':code<=86?'雪':'雷雨'
 const ymd=(delta=0)=>new Date(Date.now()+9*3600000+delta*86400000).toISOString().slice(0,10)
 const time=t=>new Date(t+9*3600000).toISOString().slice(11,16)
 const dayName=day=>'日月火水木金土'[new Date(day.date+'T00:00:00Z').getUTCDay()]
 const stale=()=>failed||!report||Date.now()-report.time>3600000||report.days[0]?.date!==ymd()
 function weatherReply(which){
  if(!report||Date.now()-report.time>86400000)return '天気予報を取得できていないよ。'
  const pre=stale()?time(report.time)+'更新の予報だよ。':''
  if(which==='current')return stale()?pre+report.name+'は更新時に'+report.temp+'度だったよ。':
   report.name+'は今、'+label(report.code)+'、'+report.temp+'度だよ。'
  if(which==='week')return pre+report.name+'の週間予報だよ。'+report.days.filter(d=>d.date>=ymd()).map(d=>dayName(d)+'曜は'+label(d.code)).join('、')+'。'
  const day=report.days.find(d=>d.date===ymd(which))
  if(!day)return '新しい予報を取得できていないよ。'
  return pre+['今日','明日','明後日'][which]+'の'+report.name+'は'+label(day.code)+'。最高'+day.high+'度、最低'+day.low+'度'+(day.rain==null?'':'、降水確率は'+day.rain+'パーセント')+'だよ。'
 }
 async function spoken(action,payload,signal){
  try{return await call(action,payload,signal)}
  catch(e){if(e.name==='AbortError')throw e;return e.message}
 }
 async function local(line,signal){
  const device=deviceCommand(line)
  if(device){
   if(!config.switchEnabled)return 'SwitchBot はオフだよ。'
   return spoken('switch',device,signal)
  }
  const which=weatherCommand(line)
  if(which===null||!config.weatherEnabled)return null
  if(!report)await refresh()
  if(signal?.aborted)throw aborted()
  return weatherReply(which)
 }
 function enabled(){return !!config.aiEnabled&&config.canChat===true}
 async function answer(line,signal){
  if(!enabled())return null
  return spoken('answer',{line},signal)
 }
 function icon(code){
  const sun='<circle cx="12" cy="12" r="4.5"/><path d="M12 1v3m0 16v3M1 12h3m16 0h3M4 4l2 2m12 12 2 2M4 20l2-2M18 6l2-2"/>'
  const cloud='<path d="M6 16a4 4 0 0 1 0-8 6 6 0 0 1 11.6 1.4A3.3 3.3 0 1 1 18 16Z"/>'
  const drops=code<45?'':code<49?'<path d="M5 20h14"/>':code>=95?'<path d="M12 14l-2 5h4l-2 4"/>':
   code>=71&&code<80||code===85||code===86?'<path d="M7 19v2m5-2v2m5-2v2"/>':'<path d="M8 19l-1 3m6-3-1 3m6-3-1 3"/>'
  return '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" role="img" aria-label="'+label(code)+'" class="'+(code<2?'ewSun':code<45?'ewCloud':'ewRain')+'">'+(code<2?sun:cloud+drops)+'</svg>'
 }
 function draw(){
  const dial=byId('dial')
  if(!dial)return
  if(!week){
   week=document.createElement('div');week.id='echoWeek'
   dial.insertBefore(week,byId('upcoming'))
  }
  const show=config.weatherEnabled&&report&&Date.now()-report.time<86400000
  week.hidden=!show
  dial.classList.toggle('echoForecast',!!show)
  if(!show){week.textContent='';return}
  week.innerHTML='<div class="ewHead"><strong></strong><span></span></div><div class="ewDays"></div>'
  week.querySelector('strong').textContent=report.name+'　'+report.temp+'° '+label(report.code)
  week.querySelector('.ewHead span').textContent=(stale()?'保存分　':'')+time(report.time)+' 更新'
  const days=week.querySelector('.ewDays')
  for(const day of report.days){
   const cell=document.createElement('div')
   cell.innerHTML='<span></span>'+icon(day.code)+'<b></b><small></small>'
   cell.firstChild.textContent=day.date===ymd()?'今日':dayName(day)
   cell.querySelector('b').textContent=day.high+'°'
   cell.querySelector('small').textContent=day.low+'°'
   days.appendChild(cell)
  }
 }
 function schedule(){
  clearTimeout(timer)
  if(config.weatherEnabled&&!document.hidden)timer=setTimeout(refresh,Math.max(2000,Math.min(nextTry-Date.now(),1800000)))
 }
 function showNote(text){
  if(dialog?.open&&settingsTab==='weather')byId('eoHint').textContent=text
 }
 async function refresh(force=false){
  if(!config.weatherEnabled||document.hidden)return
  if(request)return request
  if(!force&&Date.now()<nextTry){schedule();return}
  const epoch=revision
  showNote('予報を更新中…')
  request=call('forecast').then(value=>{
   if(epoch!==revision||value.city!==config.city)return
   report=value;streak=0;failed=false;nextTry=Date.now()+1800000
   showNote(value.name+'　'+time(value.time)+' 更新')
  }).catch(e=>{
   if(epoch!==revision||e.name==='AbortError')return
   failed=true;nextTry=Date.now()+Math.min(1800000,30000*2**streak++)
   showNote(e.message)
  }).finally(()=>{
   if(epoch===revision){request=null;draw();schedule()}
  })
  return request
 }
 function reconnect(){
  if(failed&&config.weatherEnabled){nextTry=0;refresh()}
 }
 function applyConfig(data){
  config=data
  revision++;request=null
  report=data.forecast||null
  nextTry=!report||stale()?0:report.time+1800000
  draw();clearTimeout(timer)
  if(config.weatherEnabled)refresh()
 }
 function reload(){
  if(loading)return loading
  const epoch=revision
  const pending=call('status').then(data=>{
   if(epoch===revision)applyConfig(data)
  }).catch(e=>{
   if(dialog?.open&&e.name!=='AbortError')byId('eoHint').textContent=e.message
  }).finally(()=>{if(loading===pending)loading=null})
  return loading=pending
 }
 function settings(){
  if(!dialog){
   dialog=document.createElement('dialog')
   dialog.id='echoOnline';dialog.setAttribute('aria-labelledby','eoTitle')
   dialog.innerHTML=`
    <header><h2 id="eoTitle">オンライン設定</h2><button type="button" id="eoClose" aria-label="閉じる">×</button></header>
    <nav>
     <button data-view="ai">AI 会話</button>
     <button data-view="weather">週間天気</button>
     <button data-view="switch">SwitchBot</button>
    </nav>
    <div id="eoContent">
     <section data-tab="ai">
      <label class="eoToggle"><input type="checkbox" id="eo_aiEnabled">単体モードで自由会話</label>
      <label>API キー<input type="password" id="eo_aiKey" autocomplete="off" maxlength="1024" spellcheck="false"></label>
      <label>モデル<input type="text" id="eo_aiModel" autocomplete="off" autocapitalize="none" maxlength="100" spellcheck="false"></label>
      <p>端末で処理できない発話と直近4往復の文字を OpenAI に送ります。API 利用料がかかります。</p>
      <button type="button" id="eoForget">会話の記憶を消去</button>
     </section>
     <section data-tab="weather">
      <label class="eoToggle"><input type="checkbox" id="eo_weatherEnabled">待受に7日分の予報を表示</label>
      <label>地域<input id="eo_city" type="text" autocomplete="off" maxlength="70" placeholder="例　大阪市、Sendai"></label>
      <p>市区町村名で検索します。予報は Open-Meteo、地名は GeoNames を利用しています。</p>
      <button type="button" id="eoUpdate">今すぐ更新</button>
     </section>
     <section data-tab="switch">
      <label class="eoToggle"><input type="checkbox" id="eo_switchEnabled">家電の音声操作</label>
      <label>トークン<input type="password" id="eo_switchToken" autocomplete="off" maxlength="1024" spellcheck="false"></label>
      <label>シークレット<input type="password" id="eo_switchSecret" autocomplete="off" maxlength="1024" spellcheck="false"></label>
      <div class="eoDevice"><label>照明<input id="eo_lightId" autocomplete="off" autocapitalize="none" maxlength="80" placeholder="デバイスID"></label>
       <label>エアコン<input id="eo_acId" autocomplete="off" autocapitalize="none" maxlength="80" placeholder="デバイスID"></label></div>
      <button type="button" id="eoFind">登録機器から選ぶ</button>
      <div id="eoDevices"></div>
     </section>
    </div>
    <footer><button id="eoErase" type="button">登録を削除</button><span role="status" id="eoHint"></span><button id="eoSave" type="button">保存</button></footer>`
   document.body.appendChild(dialog)
   for(const btn of dialog.querySelectorAll('[data-view]'))btn.onclick=()=>selectTab(btn.dataset.view)
   byId('eoClose').onclick=()=>dialog.close()
   dialog.addEventListener('close',()=>{wipe();byId('eoDevices').textContent=''})
   byId('eoForget').onclick=async()=>{
    try{await call('forget');hint('直近の会話を消去しました。')}catch(e){hint(e.message)}
   }
   byId('eoSave').onclick=()=>save()
   byId('eoUpdate').onclick=()=>save('update')
   byId('eoFind').onclick=()=>save('devices')
   byId('eoErase').onclick=()=>{
    if(byId('eoErase').dataset.armed==='yes')save('clear')
    else{byId('eoErase').dataset.armed='yes';byId('eoErase').textContent='削除する'}
   }
  }
  fill()
  selectTab(settingsTab)
  if(!dialog.open)dialog.showModal()
 }
 const hint=text=>{byId('eoHint').textContent=text}
 function wipe(){
  for(const field of dialog.querySelectorAll('input[type=password]'))field.value=''
 }
 function fill(){
  wipe()
  for(const id of ['aiEnabled','weatherEnabled','switchEnabled'])byId('eo_'+id).checked=!!config[id]
  for(const id of ['aiModel','city','lightId','acId'])byId('eo_'+id).value=config[id]||''
  for(const id of ['aiKey','switchToken','switchSecret'])byId('eo_'+id).placeholder=(id==='aiKey'?config.hasAi:config.hasSwitch)?'登録済み':'未登録'
 }
 function selectTab(tab){
  settingsTab=tab
  for(const btn of dialog.querySelectorAll('[data-view]'))btn.setAttribute('aria-pressed',String(btn.dataset.view===tab))
  for(const section of dialog.querySelectorAll('[data-tab]'))section.hidden=section.dataset.tab!==tab
  byId('eoContent').scrollTop=0
  byId('eoErase').hidden=tab==='weather'||!(tab==='ai'?config.hasAi:config.hasSwitch)
  byId('eoErase').textContent='登録を削除';byId('eoErase').dataset.armed='no'
  hint(tab==='weather'&&report?report.name+'　'+time(report.time)+' 更新':'')
 }
 async function save(mode){
  const patch={}
  if(mode==='clear')patch[settingsTab==='ai'?'clearAi':'clearSwitch']=true
  else{
   for(const input of dialog.querySelectorAll('section:not([hidden]) input[id^=eo_]'))patch[input.id.slice(3)]=input.type==='checkbox'?input.checked:input.value.trim()
   if(mode==='update')patch.weatherEnabled=true
  }
  const tab=settingsTab
  const buttons=dialog.querySelectorAll('button:not(#eoClose),input')
  buttons.forEach(btn=>btn.disabled=true)
  hint('保存中…')
  try{
   const saved=await call('save',patch)
   applyConfig(saved)
   if(!dialog.open)return
   // Other tabs can contain unsaved edits. Clear only the submitted fields.
   for(const field of dialog.querySelectorAll('section:not([hidden]) input[type=password]')){
    field.value='';field.placeholder=(tab==='ai'?config.hasAi:config.hasSwitch)?'登録済み':'未登録'
   }
   for(const id of ['aiModel','lightId','acId','aiEnabled','weatherEnabled','switchEnabled']){
    const el=byId('eo_'+id)
    if(!el.closest('section').hidden){
     if(el.type==='checkbox')el.checked=!!saved[id]
     else el.value=saved[id]||''
    }
   }
   byId('eoDevices').textContent=''
   selectTab(tab)
   hint(mode==='clear'?'削除しました。':'保存しました。')
   if(mode==='update')await refresh(true)
   if(mode==='devices'){
    hint('登録機器を確認中…')
    const list=await call('devices')
    if(!dialog.open)return
    for(const item of list){
     const btn=document.createElement('button')
     btn.type='button';btn.textContent=(item.device==='ac'?'エアコン':'照明')+'　'+item.name
     btn.onclick=()=>{byId('eo_'+item.device+'Id').value=item.id;hint('「保存」で機器を登録します。')}
     byId('eoDevices').appendChild(btn)
    }
    hint(list.length?'操作する機器を選んでください。':'対応する機器が見つかりません。')
    byId('eoContent').scrollTop=byId('eoContent').scrollHeight
   }
  }catch(e){if(e.name!=='AbortError')hint(e.message)}
  finally{buttons.forEach(btn=>btn.disabled=false)}
 }
 function pause(){revision++;abortAll();if(dialog?.open)wipe()}
 window.echoOnline={result,reload,local,answer,settings,reconnect,pause,
  enabled,clearHistory:()=>call('forget').catch(()=>{})}
 window.addEventListener('online',reconnect)
 document.addEventListener('visibilitychange',()=>{
  if(document.hidden)pause()
  else reload()
 })
 window.addEventListener('pagehide',abortAll)
})()
