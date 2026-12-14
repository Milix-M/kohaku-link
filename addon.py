put('<section id="dial">','<div id="homeColumn"><section id="dial">')
put('<!-- Home panels -->',P('hub.html').read_text()+P('companion.html').read_text()+P('home.html').read_text()+'</div>')
import base64
put('context??=new AudioContext()','context??=new AudioContext({sampleRate:48000})')
rn=P('package/dist/rnnoise/workletProcessor.js').read_text().split('//# sourceMappingURL')[0]
assert rn.count('this.destroyed&&this.destroy()')==1
rn=rn.replace('this.destroyed&&this.destroy()', 'this.destroyed?this.destroy():this.port.postMessage("ready")')
put('const voiceWorklet=', 'const rnCode='+json.dumps(rn).replace('</','<\\/')+';\nconst rnBin="'+base64.b64encode(P('package/dist/rnnoise.wasm').read_bytes()).decode()+'";\nconst voiceWorklet=')
