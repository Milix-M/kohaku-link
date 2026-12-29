// Run after chibi/prepare.py. Test the staged modules and Wasm binaries, not mocks.
import test from 'node:test'
import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'

const staged = new URL('../assets/chibi/worker.mjs', import.meta.url)
const replies = new Map()
let nextId = 0
globalThis.fetch = () => assert.fail('Chibi attempted a network request')
globalThis.self = {
  postMessage(value, transfer = []) {
    replies.get(value.id)(structuredClone(value, {transfer}))
    replies.delete(value.id)
  }
}
await import(staged)

function send(kind, input = {}) {
  const id = ++nextId
  return new Promise(resolve => {
    replies.set(id, resolve)
    self.onmessage({data: {id, kind, ...input}})
  })
}

test('staged worker is current', async () => {
  assert.deepEqual(await readFile(staged), await readFile(new URL('worker.mjs', import.meta.url)))
})

test('malformed jobs fail without echoing their contents or poisoning the queue', async () => {
  for (const input of [{text: ' '}, {text: '秘密', voice: 'unknown'}, {text: 'あ'.repeat(161)}]) {
    const msg = await send('tts', input)
    assert.ok(msg.error && !msg.error.includes(input.text))
  }
  for (const samples of [new Float32Array(16000), new Int16Array(0), new Int16Array(320001)]) {
    assert.ok((await send('asr', {samples})).error)
  }
})

test('offline warm-up, both voices, and 16 kHz ASR', async () => {
  const [warm, mio, yamato] = await Promise.all([
    send('warm'),
    send('tts', {text: '今何時？', voice: 'mio'}),
    send('tts', {text: 'お茶にしよっか？', voice: 'yamato'})
  ])
  assert.equal(warm.kind, 'warm')
  for (const item of [mio, yamato]) {
    assert.equal(item.kind, 'tts')
    assert.equal(item.sampleRate, 24000)
    assert.ok(item.ms >= 0 && item.audio instanceof Float32Array)
    assert.ok(item.audio.some(x => Math.abs(x) > 0.01))
    assert.ok(item.audio.every(x => Math.abs(x) <= 1))
  }
  // Resample the synthetic question to mono 16 kHz and add 250 ms silence at either end.
  const src = mio.audio
  const samples = new Int16Array(Math.floor(src.length * 2 / 3) + 8000)
  for (let i = 0; i < samples.length - 8000; i++) {
    const p = i * 1.5, k = Math.floor(p)
    const value = p === k ? src[k] : (src[k] + src[k+1]) * 0.5
    samples[i+4000] = Math.round(32760 * value)
  }
  const heard = await send('asr', {samples})
  assert.equal(heard.kind, 'asr')
  assert.ok(heard.ms >= 0)
  assert.match(heard.text, /何時|なんじ|ナンジ/u)
})
