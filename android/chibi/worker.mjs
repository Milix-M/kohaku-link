// Short, local utterances. No microphone access, uploads, persistence or content logs.
import {load as loadTts} from './js/tts.mjs'
import {load as loadAsr} from './js/asr.mjs'

const options = {base: new URL('./models', import.meta.url).href, cache: false}
let speaker, recognizer

async function run({kind, text, voice = 'mio', samples}) {
  if (kind === 'asr') {
    if (!(samples instanceof Int16Array) || !samples.length || samples.length > 20 * 16000)
      throw new RangeError()
    recognizer ??= await loadAsr('chibi-asr:int4', options)
    const result = JSON.parse(recognizer.recognize(samples))
    const line = result.sel || result.ctc || ''
    if (typeof line !== 'string') throw new TypeError()
    return {text: line.trim()}
  }
  if (kind === 'tts') {
    if (typeof text !== 'string' || !text.trim() || Array.from(text).length > 160 ||
        !['mio', 'yamato'].includes(voice)) throw new RangeError()
  } else if (kind !== 'warm') throw new TypeError()
  speaker ??= await loadTts('chibi-tts:int4', options)
  if (kind === 'warm') return {}
  const {audio, sampleRate} = speaker.speak(text, {voice})
  if (sampleRate !== 24000 || !audio.length || !audio.every(Number.isFinite)) throw new TypeError()
  return {audio, sampleRate}
}

// Serialize initialization and synthesis so concurrent warm/tts requests do not
// reserve a model twice in the same Wasm instance.
let pending = Promise.resolve()
self.onmessage = ({data}) => {
  pending = pending.then(async () => {
    const {id, kind} = data || {}
    const start = performance.now()
    try {
      const result = await run(data)
      const ms = Math.round(performance.now() - start)
      self.postMessage({id, kind, ...result, ms}, result.audio ? [result.audio.buffer] : [])
    } catch {
      const error = kind === 'asr' ? '音声を認識できませんでした。' : '端末で音声を合成できませんでした。'
      self.postMessage({id, error})
    }
  })
}
