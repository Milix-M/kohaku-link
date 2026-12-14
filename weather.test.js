const assert=require('node:assert/strict')
const {runInNewContext}=require('node:vm')
const source=require('node:fs').readFileSync('weather.js','utf8')+';roomWeather'
const tick=()=>new Promise(resolve=>setImmediate(resolve))
const forecast={
 current:{temperature_2m:12.5,weather_code:1},
 daily:{temperature_2m_min:[6,3,1],temperature_2m_max:[17,16,9],weather_code:[1,3,61],precipitation_probability_max:[0,20,80]}
}
function setup(prefs={},locate=ok=>ok({coords:{latitude:34.688164,longitude:135.501777}})){
 const nodes={},requests=[],document={hidden:false,addEventListener(){}}
 const $=id=>nodes[id]??={setAttribute(){}}
 let update,now=1800000000000,locations=0
 const api=runInNewContext(source,{
  $,prefs,document,stamp:()=>'2026-12-15T12:00',Date:{now:()=>now},
  navigator:{geolocation:{getCurrentPosition(...args){locations++;locate(...args)}}},
  AbortController,URLSearchParams,setTimeout,clearTimeout,setInterval:fn=>{update=fn},
  async fetch(url,options){
   assert.equal(options.credentials,'omit')
   const req=new URL(url)
   requests.push(req)
   const result=req.hostname==='geocoding-api.open-meteo.com'
    ?{results:[{name:'札幌市',latitude:43.06667,longitude:141.35}]}:forecast
   return {ok:true,json:async()=>result}
  }
 })
 return {api,requests,$,prefs,document,locations:()=>locations,advance(){now+=1800000;update()}}
}
async function run(){
 const home=setup()
 await tick()
 const params=home.requests[0].searchParams
 assert.equal(params.get('latitude'),'34.69')
 assert.equal(params.get('longitude'),'135.5')
 assert.equal(params.get('forecast_days'),'3')
 assert.deepEqual(home.prefs,{})
 assert.match(home.$('outlook').textContent,/明日.*曇り.*20%/)
 assert.match(home.api.summary().forecasts[2],/明後日.*雨.*80%/)
 home.document.hidden=true;home.advance();await tick()
 assert.equal(home.requests.length,1)
 home.document.hidden=false;home.advance();await tick()
 assert.equal(home.requests.length,2)
 const denied=(_,fail)=>fail({code:1})
 const blocked=setup({},denied)
 await tick();blocked.advance();await tick()
 assert.equal(blocked.locations(),1)
 assert.equal(blocked.requests.length,0)
 assert.match(blocked.$('weatherNote').textContent,/市区町村/)
 blocked.$('city').value='札幌市'
 blocked.$('chooseCity').onsubmit({preventDefault(){}})
 await tick()
 assert.equal(blocked.requests[0].searchParams.get('name'),'札幌市')
 assert.equal(blocked.requests[1].searchParams.get('latitude'),'43.07')
 assert.equal(blocked.prefs.weatherMode,'city')
 assert.match(blocked.api.summary().weather,/札幌市/)
 const backup=setup({city:'札幌市'},denied)
 await tick()
 assert.match(backup.$('meteo').textContent,/札幌市/)
 let resolve
 const late=setup({},ok=>{resolve=ok})
 late.$('weatherOff').onclick()
 resolve({coords:{latitude:35,longitude:139}})
 await tick();late.advance();await tick()
 assert.equal(late.requests.length,0)
 assert.equal(late.$('outlook').hidden,true)
 assert.equal(late.prefs.weatherMode,'off')
 const disabled=setup(late.prefs)
 disabled.advance();await tick()
 assert.equal(disabled.locations(),0)
 console.log('Weather, location privacy, denial, city fallback, refresh and cancellation PASS')
}
run().catch(error=>{console.error(error);process.exitCode=1})
