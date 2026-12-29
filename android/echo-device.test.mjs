import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import {readFileSync} from 'node:fs'

const code=readFileSync(new URL('./echo-device.js',import.meta.url),'utf8')
const bag={}
vm.runInNewContext(code,bag)
const parse=s=>JSON.parse(JSON.stringify(bag.echoAction(s)))
test('local voice actions cover chibi Japanese and Western spellings',()=>{
 for(const s of ['音量を60パーセントにして','こはく、音量を６０％にして。','おんりょうを六十パーセントにしてね','ボリューム60%に設定してください'])assert.deepEqual(parse(s),['setVolume',60])
 for(const s of ['画面の明るさを４０％にして','明るさを四十パーセントにして','画面を40%にして'])assert.deepEqual(parse(s),['setLight',40])
 assert.deepEqual(parse('音量を0%にして'),['setVolume',0])
 assert.deepEqual(parse('画面の明るさを百パーセントにして'),['setLight',100])
 assert.deepEqual(parse('画面をもう少し暗くして'),['lightDelta',-15])
 assert.deepEqual(parse('音量を上げて'),['volumeDelta',10])
 assert.deepEqual(parse('自動調光をオンにして'),['auto',true])
 assert.deepEqual(parse('マイクは使える？'),['mic'])
 assert.deepEqual(parse('現在の時刻'),null)
 assert.deepEqual(parse('端末の状態を教えて'),['health'])
})
test('avoid guessing from clipped words, unrelated phrases, or out-of-range values',()=>{
 for(const s of ['60%にして','４０パーセントにして'])assert.deepEqual(parse(s),['incomplete'])
 for(const s of ['音量を120%にして','明るさを-1にして','音量を1.5にして'])assert.deepEqual(parse(s),['invalid'])
 for(const s of ['音量を60%にしてってメモして','音量を変えないで','明るさを40%にしてと聞いた','3分のタイマー','明日の予定は？','60','牛乳を買い物リストに追加して','照明を消して'])assert.equal(parse(s),null)
})
