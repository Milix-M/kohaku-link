const assert=require('node:assert/strict')
const fs=require('node:fs')
const {makeFaceScanner,nearbyFaces,approachTracker}=require('node:vm').runInNewContext(
 fs.readFileSync('proximity.js','utf8')+';({makeFaceScanner,nearbyFaces,approachTracker})')
const model=fs.readFileSync('web/facefinder')
assert.equal(require('node:crypto').createHash('sha256').update(model).digest('hex'),
 '280b47a50201ab7c62d7efd4203d69d36e4a62c108bf8b702b11a7e8e2f2fae1')
const scan=makeFaceScanner(model)
for(const [w,h] of [[160,96],[96,160]]){
 const gray=new Uint8Array(w*h)
 for(const level of [0,128,255])assert.equal(scan(gray.fill(level),w,h).length,0)
}
const hit={x:80,y:48,size:32,q:6}
assert.equal(nearbyFaces([hit],160,96).length,0)
assert.equal(nearbyFaces([hit,{...hit,x:30}],160,96).length,0)
const faces=nearbyFaces([hit,{...hit,x:82}],160,96)
assert.equal(faces.length,1)
const still=new Uint8Array(80*48).fill(80),moving=still.slice()
for(let y=20;y<28;y++)moving.fill(140,y*80+36,y*80+44)
const tracker=approachTracker(80,48)
assert.equal(tracker.motion(new Uint8Array(still.length).fill(120),still,40,100),false)
assert.equal(tracker.motion(still,still,0,200),false)
assert.equal(tracker.motion(moving,still,1,400),true)
// An unrelated moving object beside a static face must not brighten the room.
const distant=[{...faces[0],x:.15}]
assert.equal(tracker.confirm(distant,400),false)
assert.equal(tracker.confirm(distant,800),false)
assert.equal(tracker.confirm(faces,900),false)
assert.equal(tracker.motion(moving,moving,0,1350),true)
assert.equal(tracker.confirm(faces,1350),true)
assert.equal(tracker.motion(moving,moving,0,2200),false)
assert.equal(tracker.confirm(faces,2200),false)
assert.equal(tracker.motion(still,moving,-1,4000),true)
assert.equal(tracker.confirm(faces,4000),false)
assert.equal(tracker.confirm([],4450),false)
assert.equal(tracker.confirm(faces,4900),true)
const rapid=approachTracker(80,48)
const arrival=still.map((v,i)=>i%2?190:50)
assert.equal(rapid.motion(arrival,still,40,500),true)
assert.equal(rapid.confirm(faces,500),false)
assert.equal(rapid.confirm(faces,500),false) // Same observation cannot confirm itself.
assert.equal(rapid.confirm(faces,1000),true)
console.log('Face model, uniform frames, spatial agreement, two observations and expiry PASS')
