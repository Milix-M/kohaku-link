const assert=require("node:assert/strict"),fs=require("node:fs")
const src=fs.readFileSync('talk.js','utf-8'), f=src.slice(src.indexOf('function phraseEnd'),src.indexOf('async function pumpSpeech'))
const captionMode=()=>"ready",roomLine=()=>{},$=()=>({}),pumpSpeech=()=>{},react=()=>'nod'
const run=new Function('captionMode','roomLine','$','pumpSpeech','react','recordCaption',f+';return speakText')(captionMode,roomLine,$,pumpSpeech,react,()=>{})
function test(str,expected){
 const c={iro:{pending:'',jobs:[]},text:''}
 for(const ch of str)run(c,ch,false)
 run(c,'',true)
 c.iro.jobs=c.iro.jobs.map(j=>j.line);assert.equal(c.iro.pending,'')
 if(expected)assert.deepEqual(c.iro.jobs,expected)
 assert.equal(c.iro.jobs.join(''),str.normalize('NFKC'))
 console.log(c.iro.jobs.map(s=>s.length))
}
for(const t of ['今日はいい天気だし、近くの公園まで、一緒に散歩しに行こうよ。','そうだね。いいね！そろそろ出かけようか？','今日は、朝から、雨が、降ってるよ。','冷蔵庫に何がある？','うん。','スーパーで牛乳と卵を買いたいんだけど帰りに寄ってもいいかな'])test(t,[t.normalize('NFKC')])
test('暖かくなると、ここに咲く花がとてもきれいだね。'.repeat(4))
test('新しいレシピを思いついたんだけど教えてもいいかな'.repeat(4))
