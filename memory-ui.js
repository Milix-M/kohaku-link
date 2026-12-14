// Inside the resident assistant. No remote content is ever parsed as markup.
const archive=memoryArchive(journal,prefs,apiPost,eraseHistory)
journal.changed(()=>{memory.invalidate();archive.schedule()})
let editing=null,maxShown=15
const options=(id,values)=>$(id).replaceChildren(...values.map(v=>new Option(v,v)))
options('memoKind',journal.kinds)
options('tone',journal.tones)
options('filterMemo',['すべて','確認待ち','大切','完了',...journal.kinds])
function renderWelcome(now,active){
 const hour=new Date(now).getHours(),name=memory.profile().name
 const salutation=hour<5?'まだ起きてる？':hour<11?'おはよう':hour<17?'こんにちは':hour<23?'こんばんは':'今日もおつかれさま'
 label('greeting',salutation+(name&&hour>=5?'、'+name:''))
 const summary=memory.overview(now)
 const pending=summary.pending
 const text=journal.fault?'手帳を確認してね':memory.paused()?'記憶はお休み中':
  pending?'確認したい記憶があるよ':summary.threads.length?'前の続き、話そうか':summary.yesterday.length?'昨日の話を振り返る':
  summary.today.length?'今日の手帳を見る':!name&&!summary.all.length?'何て呼んだらいい？':'こはくの手帳'
 label('storyText',text)
 $('storyHome').hidden=active||!$('voiceNext').hidden
 $('storyHome').classList.toggle('waiting',!!pending&&!memory.paused())
}
function story(){
 const summary=memory.overview()
 if(memory.paused()){openDiary('prefs');return}
 if(summary.pending){openDiary();$('filterMemo').value='確認待ち';memories();return}
 if(!summary.all.length&&!memory.profile().name){openDiary('prefs');$('myName').focus();return}
 openDiary(summary.threads.length||summary.today.length||summary.yesterday.length?'review':'days')
}
$('storyHome').onclick=story
$('openPersonal').onclick=()=>openDiary('prefs')
const controls=['useNotes','useProfile','useSchedule','useRecent','useLive','memoryPaused']
function refreshPrivacy(reset=true){
 for(const k of controls)$(k).checked=['useNotes','useProfile','useRecent'].includes(k)?prefs[k]!=='no':prefs[k]==='yes'
 const off=memory.paused()
 for(const k of [...controls,'autoDiary'])if(k!=='memoryPaused')$(k).disabled=off
 if(reset){
 $('myName').value=journal.db.profile.name
 $('tone').value=journal.db.profile.tone
 $('myWish').value=journal.db.profile.wish
 }
 $('recentRows').hidden=true
 $('recentRows').replaceChildren()
 $('clearRecent').disabled=$('showRecent').disabled=!store.state.history.length
 archive.render()
}
for(const id of controls)$(id).onchange=()=>{
 prefs[id]=$(id).checked?'yes':'no'
 memory.clearFocus();hideTopic();modes();refreshPrivacy(false);paint()
 notice(memory.paused()?'記憶の利用と記録を止めています。':'設定を変更しました。')
}
function safely(fn){
 try{fn()}catch(e){notice(e.message||'手帳に保存できませんでした。')}
}
$('saveProfile').onclick=()=>safely(()=>{
 const name=$('myName').value.trim(),wish=$('myWish').value.trim(),tone=$('tone').value
 if(journal.sensitive(name+wish))return notice('秘密や個人情報は入力しないでね。')
 if(name!==journal.db.profile.name||tone!==journal.db.profile.tone||wish!==journal.db.profile.wish)eraseHistory()
 journal.db.profile={name,tone,wish};journal.save();paint()
 notice((name?'「'+name+'」って呼ぶね。':'呼び方をリセットしたよ。')+(!memory.profile().tone?'今はプロフィールの利用がオフです。':''))
})
$('showRecent').onclick=()=>{
 const panel=$('recentRows')
 panel.hidden=!panel.hidden
 panel.replaceChildren()
 if(!panel.hidden)for(const item of [...store.state.history].reverse()){
  panel.append(el('strong',item.user),el('p',item.reply))
 }
}
function eraseHistory(){if(store.state.history.length)store.commit(s=>s.history=[])}
$('clearRecent').onclick=()=>safely(()=>{
 if(!confirm('最近の会話履歴を消去しますか？ 手帳の記憶は残ります。'))return
 eraseHistory();refreshPrivacy(false);notice('この端末の会話履歴を消去しました。')
})
$('wipeDay').onclick=()=>safely(()=>{
 if(!confirm('2.0 の手帳、呼び方、直近の会話をすべて消去しますか？ 自動保存中は保管先にも反映します。'))return
 eraseHistory();journal.wipe();memory.clearFocus();hideTopic();refreshPrivacy();paint()
 notice('この端末の手帳と履歴を消去しました。')
})
function resetFilter(){
 $('filterMemo').value='すべて';$('searchMemo').value='';maxShown=15
 $('editor').hidden=true;editing=null
}
function editor(entry){
 if(journal.fault)return notice(journal.fault)
 editing=entry
 $('memoKind').value=entry?.kind||'メモ'
 $('memoTag').value=entry?.topic||''
 $('memoText').value=entry?.note||''
 $('memoAsk').value=entry?.question||''
 $('memoDue').value=stamp(new Date(entry?.due>Date.now()?entry.due:journal.future(Date.now())))
 $('whenDetail').open=!!entry?.question
 $('editor').hidden=false;$('memoText').focus();$('editor').scrollIntoView({block:'nearest'})
}
$('newMemo').onclick=()=>editor(null)
$('cancelMemo').onclick=()=>{$('editor').hidden=true;editing=null}
$('saveMemo').onclick=()=>safely(()=>{
 const note=$('memoText').value.trim(),topic=$('memoTag').value.trim(),kind=$('memoKind').value
 const question=$('memoAsk').value.trim(),due=Date.parse($('memoDue').value)
 if(!note||journal.sensitive(note+question+topic))return notice('秘密や個人情報を含めず、短く教えてね。')
 if(question&&!(due>Date.now()))return notice('これからの日時を選んでね。')
 const args={note,kind,topic,question,due:question?due:0}
 if(journal.db.entries.some(e=>e!==editing&&!e.closed&&e.note===note))return notice('同じ内容がすでにあるよ。')
 if(editing){
  if(editing.replaces&&!confirm('訂正前の記録を完了にして、この内容を使いますか？'))return
  eraseHistory()
  Object.assign(editing,args,{asked:0,quote:'',legacy:false})
  journal.accept(editing)
 }else journal.put(args)
 memory.clearFocus();resetFilter();memories();paint()
 notice('手帳に残しました。')
})
for(const key of ['searchMemo','filterMemo'])$(key).oninput=()=>{maxShown=15;memories()}
function rowActions(article,e){
 const actions=el('div','');actions.className='memoryActions';article.append(actions)
 function action(title,fn){
  button(actions,title,()=>safely(()=>{
   if(fn()===false)return
   memory.clearFocus();hideTopic();memories();paint()
  }))
 }
 if(e.source==='候補')action(e.replaces?'訂正を採用':'採用する',()=>{
  if(e.replaces&&!confirm('訂正前の記録を完了にして、この内容を使いますか？'))return false
  if(e.replaces)eraseHistory()
  journal.accept(e)
 })
 else{
  if(!e.closed)action(e.pinned?'大切を解除':'大切',()=>{e.pinned=!e.pinned;journal.save()})
  action(e.closed?'再開':'完了',()=>{
   if(!e.closed)eraseHistory()
   e.closed=!e.closed;e.updated=Date.now();journal.save()
  })
 }
 button(actions,'編集',()=>editor(e))
 if(e.question&&!e.asked)action('質問をやめる',()=>{e.question='';e.due=0;journal.save()})
 action('削除',()=>{
  if(!confirm('この記憶と直近4往復の会話履歴を消去しますか？'))return false
  eraseHistory();journal.remove(e.id);$('editor').hidden=true
 })
}
function memories(){
 const list=$('memories'),db=journal.db,filter=$('filterMemo').value
 const key=s=>s.normalize('NFKC').toLowerCase().replace(/\s/g,'')
 const query=key($('searchMemo').value)
 const rows=db.entries.filter(e=>{
  if(filter==='完了'?!e.closed:e.closed&&filter!=='すべて')return false
  if(filter==='確認待ち'&&e.source!=='候補'||filter==='大切'&&!e.pinned||journal.kinds.includes(filter)&&e.kind!==filter)return false
  return !query||key([e.kind,e.note,e.topic,e.quote,e.question].join(' ')).includes(query)
 }).sort((a,b)=>Number(!!b.pinned)-Number(!!a.pinned)||b.updated-a.updated)
 list.replaceChildren()
 const pending=db.entries.filter(e=>e.source==='候補').length
 label('journalTitle',memory.paused()?'記憶をお休み中':pending?'一緒に確認したいことがあるよ':db.entries.length?'ふたりの記録':'何から話そうか。')
 label('journalSubtitle',db.entries.length?db.entries.length+'件の記録　'+(pending?'確認待ち '+pending+'件　':'')+(auto()?'自動記録オン':'自動記録オフ'):'「次はここから、ギターの練習」と話すと、次の日も続きから始められます。')
 if(!rows.length)list.append(el('p',db.entries.length?'当てはまる記憶はありません。':'「書き留める」で最初の一つを残せます。'))
 for(const e of rows.slice(0,maxShown)){
  const article=el('article','');article.dataset.id=e.id
  const from=e.source==='候補'?'確認待ち':e.source==='会話'?'会話の要約':e.source
  article.append(el('small',[e.pinned?'★':'',e.kind,e.topic,e.closed?'完了':from,e.legacy?'旧版':detail(e.at)].filter(Boolean).join('　')),el('strong',e.note))
  const before=db.entries.find(x=>x.id===e.replaces)
  if(before)article.append(el('p','以前の記録　'+before.note))
  if(e.source==='候補')article.append(el('p','採用するまで会話には使いません。'))
  if(e.quote)article.append(el('p','話した言葉　「'+e.quote+'」'))
  if(e.question){
   const when=e.asked?'声かけ済み':e.due<Date.now()-604800000?'期限終了':detail(e.due)+' 以降'
   article.append(el('p',when+'　「'+e.question+'」'))
  }
  rowActions(article,e);list.append(article)
 }
 if(rows.length>maxShown)button(list,'さらに表示',()=>{maxShown+=15;memories()})
}
function review(){
 const now=Date.now(),v=memory.overview(now),panel=$('timeline')
 panel.replaceChildren()
 const lead=memory.next(now)
 label('reviewTitle',lead?'話の続き、ここから。':'日々の振り返り')
 label('reviewLead',lead?lead.note:memory.paused()?'記憶はお休み中です。':'残した記憶を、日付や話題ごとにたどれます。')
 function group(title,rows){
  if(!rows.length)return
  panel.append(el('h3',title))
  for(const e of rows.slice(0,6)){
   const r=el('article','')
   r.append(el('small',(e.legacy?'以前':detail(e.at))+'　'+e.kind+(e.topic?'　'+e.topic:'')),el('strong',e.note))
   button(r,'この話を続ける',()=>{
    memory.mark(e);diary.close();showTools(true)
    $('hubText').value='「'+e.note+'」の続きで、';$('hubText').focus()
   })
   if(e.topic)button(r,'この話の進捗を残す',()=>{
    openDiary()
    editor(null)
    $('memoTag').value=e.topic;$('memoKind').value='出来事'
   })
   button(r,'記録を見る',()=>{openDiary();$('searchMemo').value=e.note;memories()})
   panel.append(r)
  }
 }
 group('さっき参照した記憶',memory.sources())
 group('続きと目標',v.threads)
 const topics=new Map()
 for(const e of v.all){
  if(!e.topic)continue
  if(!topics.has(e.topic))topics.set(e.topic,[])
  topics.get(e.topic).push(e)
 }
 for(const [name,rows] of [...topics].filter(([,rows])=>rows.length>1).slice(0,3)){
  const section=el('details','')
  section.append(el('summary',name+'の歩み　'+rows.length+'件'))
  for(const item of rows.slice(0,10).reverse()){
   section.append(el('p',detail(item.at)+'　'+item.kind+'　'+item.note))
  }
  button(section,'まとめて見る',()=>{openDiary();$('searchMemo').value=name;memories()})
  panel.append(section)
 }
 group('今日',v.today);group('昨日',v.yesterday)
 group('大切にしていること',v.pins)
 group('最近の出来事',v.all.filter(e=>!v.today.includes(e)&&!v.yesterday.includes(e)&&!v.threads.includes(e)&&!e.pinned))
 if(!panel.children.length)panel.append(el('p','手帳で「続き」や「目標」を選んで記録してみてね。'))
}
diary.addEventListener('close',()=>{archive.hide();$('recentRows').replaceChildren();$('editor').hidden=true})
