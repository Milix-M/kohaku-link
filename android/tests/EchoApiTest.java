package jp.kohaku.roomlink;

import java.util.*;
import org.json.*;

// Host JVM test. Use org.json:json:20240303 on javac/java's classpath with src/EchoApi.java.
// No Android runtime or network needed. All API responses below are fixtures.
public final class EchoApiTest {
 static void check(boolean ok){if(!ok)throw new AssertionError();}
 static JSONObject config()throws Exception{
  return EchoApi.merge(new JSONObject(),new JSONObject()
   .put("aiEnabled",true).put("aiKey","dummy-only-for-tests")
   .put("weatherEnabled",true).put("city","東京")
   .put("switchEnabled",true).put("switchToken","dummy-test-token")
   .put("switchSecret","dummy-test-secret").put("lightId","LIGHT").put("acId","REMOTE"));
 }
 static void settings()throws Exception{
  JSONObject c=config();
  String preview=EchoApi.phoneSummary(c);
  check(preview.contains("東京")&&preview.contains("OpenAI")&&preview.contains("照明・エアコン"));
  check(!preview.contains("dummy-")&&!preview.contains("LIGHT"));
  JSONObject weather=new JSONObject().put("weatherEnabled",true).put("city","東京");
  check(EchoApi.phoneSummary(weather).equals("週間天気　東京"));
  for(String key:new String[]{"clearAi","clearSwitch","aiEnabled","aiKey","lightId","switchSecret","other"}){
   JSONObject bad=new JSONObject(weather.toString()).put(key,key.startsWith("clear")?true:key.equals("aiEnabled")?false:"dummy-hidden");
   try{EchoApi.phoneSummary(bad);throw new AssertionError(key);}catch(IllegalArgumentException expected){}
  }
  check(!EchoApi.safeView(c).toString().contains("dummy-"));
  check(EchoApi.merge(c,new JSONObject().put("aiKey","")).getString("aiKey").equals(c.getString("aiKey")));
  for(JSONObject bad:new JSONObject[]{
    new JSONObject().put("lightId","other/url"),
    new JSONObject().put("aiKey","bad key"),
    new JSONObject().put("acId","light"),
    new JSONObject().put("switchEnabled","false"),
    new JSONObject().put("aiModel","bad\nmodel")
   }){
   try{EchoApi.merge(c,bad);throw new AssertionError();}catch(IllegalArgumentException expected){}
  }
  JSONObject cleared=EchoApi.merge(c,new JSONObject().put("clearAi",true).put("clearSwitch",true));
  check(!cleared.toString().contains("dummy-")&&!cleared.optBoolean("aiEnabled")&&!cleared.optBoolean("switchEnabled"));
 }
 static final class Fake implements EchoApi.Transport {
  int commands,confirmations,calls;
  boolean accept=false,broken=false;
  public boolean confirm(String appliance,String name,boolean on){
   confirmations++;return accept;
  }
  public JSONObject request(String url,JSONObject data,Map<String,String> headers)throws Exception{
   if(url.equals(EchoApi.AI)){
    check(!data.getBoolean("store")&&data.getString("model").equals("gpt-6-luna"));
    check(data.getJSONObject("reasoning").getString("effort").equals("none"));
    check(headers.get("Authorization").startsWith("Bearer dummy-"));
    check(!data.toString().contains("dummy-"));
    check(data.getJSONArray("input").length()==Math.min(9,2*calls+1));
    calls++;
    return new JSONObject("{status:completed,output:[{type:reasoning},{type:message,content:[{type:output_text,text:'こんにちは'}]}]}");
   }
   if(url.startsWith(EchoApi.SWITCH)){
    check(headers.get("Authorization").startsWith("dummy-")&&headers.get("sign").length()==44&&!headers.get("nonce").isEmpty());
    if(data==null){
     check(url.equals(EchoApi.SWITCH));
     return new JSONObject("{statusCode:100,body:{deviceList:[{deviceId:LIGHT,deviceType:'Color Bulb'},{deviceId:LOCK,deviceType:Lock}],infraredRemoteList:[{deviceId:REMOTE,remoteType:'Air Conditioner'},{deviceId:OTHER,remoteType:Others}]}}");
    }
    check(data.getString("commandType").equals("command")&&data.getString("parameter").equals("default"));
    check((url.equals(EchoApi.SWITCH+"/LIGHT/commands")&&data.getString("command").equals("turnOn"))||
          (url.equals(EchoApi.SWITCH+"/REMOTE/commands")&&data.getString("command").equals("turnOff")));
    commands++;
    return new JSONObject().put("statusCode",broken?161:100);
   }
   check(headers.isEmpty()&&data==null);
   if(url.startsWith("https://geocoding-api.open-meteo.com/v1/search?")){
    check(url.endsWith("%E6%9D%B1%E4%BA%AC%E9%83%BD"));
    return new JSONObject("{results:[{latitude:35.6895,longitude:139.69171,feature_code:ADM1,name:Tokyo}]}");
   }
   check(url.startsWith("https://api.open-meteo.com/v1/forecast?latitude=35.69&longitude=139.69&")&&url.contains("forecast_days=7"));
   return new JSONObject("{current:{temperature_2m:13.8,weather_code:1},daily:{weather_code:[1,2,3,0,80,1,2],temperature_2m_max:[19,18,17,15,16,19,20],temperature_2m_min:[9,8,7,5,6,9,10],time:['2026-01-01','2026-01-02','2026-01-03','2026-01-04','2026-01-05','2026-01-06','2026-01-07']}}");
  }
 }
 public static void main(String[] args)throws Exception{
  settings();
  Fake client=new Fake();JSONObject c=config();
  check(EchoApi.list(client,c).length()==2);
  EchoApi.control(client,c,"light",true);
  check(client.commands==0&&client.confirmations==1);
  client.accept=true;
  EchoApi.control(client,c,"light",true);
  EchoApi.control(client,c,"ac",false);
  check(client.commands==2&&client.confirmations==3);
  for(String bad:new String[]{"LOCK","OTHER","REMOTE"}){
   try{EchoApi.control(client,new JSONObject(c.toString()).put("lightId",bad),"light",true);throw new AssertionError();}
   catch(EchoApi.Failure expected){}
  }
  check(client.commands==2&&client.confirmations==3);
  client.broken=true;
  try{EchoApi.control(client,c,"light",true);throw new AssertionError();}catch(EchoApi.Failure expected){}
  check(client.commands==3);
  JSONObject weather=EchoApi.forecast(client,c);
  check(!weather.has("latitude")&&weather.getInt("temp")==14&&weather.getJSONArray("days").length()==7);
  EchoApi.Chat chat=new EchoApi.Chat();
  for(int i=0;i<9;i++)check("こんにちは".equals(chat.answer(client,c,"hello",i)));
  client.calls=0;chat.answer(client,c,"hello",660000);
  client.calls=0;chat.reset();chat.answer(client,c,"hello",660001);
  check(JSONObject.NULL.equals(chat.answer(client,new JSONObject(),"hello",660002))&&client.calls==1);
  System.out.println("PASS   config, mapping, confirmation, no mutation retries, forecast, AI context, reset");
 }
}
