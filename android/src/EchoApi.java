package jp.kohaku.roomlink;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.*;

// Service contracts are separate from Android networking so tests use a fake transport.
final class EchoApi {
 static final String AI="https://api.openai.com/v1/responses";
 static final String SWITCH="https://api.switch-bot.com/v1.1/devices";
 private static final String DEFAULT_MODEL="gpt-6-luna";
 interface Transport {
  JSONObject request(String url,JSONObject body,Map<String,String> headers)throws Exception;
  boolean confirm(String appliance,String name,boolean on)throws Exception;
 }
 static final class Failure extends Exception {Failure(String message){super(message);}}
 static Failure httpError(String url,int code){
  String service=url.startsWith(AI)?"OpenAI":url.startsWith(SWITCH)?"SwitchBot":"Open-Meteo";
  if(code==401||code==403)return new Failure(service+" の認証情報を確認してください。");
  if(code==429)return new Failure(service+" の利用上限または混雑で接続できません。");
  if(service.equals("OpenAI")&&(code==400||code==404))return new Failure("OpenAI のモデル設定を確認してください。");
  return new Failure(service+" に接続できませんでした。");
 }
 static JSONObject merge(JSONObject old,JSONObject patch)throws JSONException{
  JSONObject c=new JSONObject(old.toString());
  for(String name:new String[]{"aiEnabled","weatherEnabled","switchEnabled"}){
   if(!patch.has(name))continue;
   if(!(patch.get(name) instanceof Boolean))throw new IllegalArgumentException("オン・オフの設定を確認してください。");
   c.put(name,patch.getBoolean(name));
  }
  for(String name:new String[]{"aiKey","aiModel","city","switchToken","switchSecret","lightId","acId"}){
   if(!patch.has(name))continue;
   if(!(patch.get(name) instanceof String))throw new IllegalArgumentException("設定の形式を確認してください。");
   String v=patch.getString(name).trim();
   boolean secret=name.equals("aiKey")||name.equals("switchToken")||name.equals("switchSecret");
   if(secret&&v.isEmpty())continue;
   if(secret&&!v.matches("[!-~]{12,1024}"))throw new IllegalArgumentException("キーまたはトークンの形式を確認してください。");
   if(name.equals("aiModel")){
    if(v.isEmpty())v=DEFAULT_MODEL;
    if(!v.matches("[a-zA-Z0-9._:-]{1,100}"))throw new IllegalArgumentException("モデル名を確認してください。");
   }
   if(name.equals("city")&&(v.length()>70||v.matches("(?s).*\\p{Cntrl}.*")))throw new IllegalArgumentException("地域名を確認してください。");
   if(name.endsWith("Id")&&!v.matches("[A-Za-z0-9_-]{0,80}"))throw new IllegalArgumentException("SwitchBot のデバイスIDを確認してください。");
   c.put(name,v);
  }
  if(patch.optBoolean("clearAi")){
   c.remove("aiKey");c.put("aiEnabled",false);
  }
  if(patch.optBoolean("clearSwitch")){
   for(String name:new String[]{"switchToken","switchSecret","lightId","acId"})c.remove(name);
   c.put("switchEnabled",false);
  }
  if(c.optBoolean("aiEnabled")&&c.optString("aiKey").isEmpty())throw new IllegalArgumentException("OpenAI の API キーを入力してください。");
  if(c.optBoolean("weatherEnabled")&&c.optString("city").length()<2)throw new IllegalArgumentException("市区町村名を2文字以上で入力してください。");
  if(c.optBoolean("switchEnabled")&&!registered(c))throw new IllegalArgumentException("SwitchBot のトークンとシークレットが必要です。");
  if(!c.optString("lightId").isEmpty()&&c.optString("lightId").equalsIgnoreCase(c.optString("acId")))throw new IllegalArgumentException("照明とエアコンには別のデバイスを選んでください。");
  return c;
 }
 // Only show / accept complete groups. A hidden key, disabled flag or unrelated setting
 // must never piggyback on a proposal described as a weather update.
 static String phoneSummary(JSONObject input)throws JSONException{
  List<String> lines=new ArrayList<>();
  Set<String> fields=new HashSet<>();
  JSONObject checked=merge(new JSONObject(),input);
  if(checked.optBoolean("weatherEnabled")){
   Collections.addAll(fields,"weatherEnabled","city");
   lines.add("週間天気　"+checked.getString("city"));
  }
  if(checked.optBoolean("aiEnabled")){
   Collections.addAll(fields,"aiEnabled","aiKey");
   lines.add("AI 会話　未対応の発話を文字で OpenAI に送ります。利用料がかかります。");
  }
  if(checked.optBoolean("switchEnabled")){
   Collections.addAll(fields,"switchEnabled","switchToken","switchSecret");
   List<String> devices=new ArrayList<>();
   if(!checked.optString("lightId").isEmpty()){devices.add("照明");fields.add("lightId");}
   if(!checked.optString("acId").isEmpty()){devices.add("エアコン");fields.add("acId");}
   if(devices.isEmpty())throw new IllegalArgumentException();
   lines.add("SwitchBot　"+String.join("・",devices));
  }
  if(lines.isEmpty()||input.length()!=fields.size())throw new IllegalArgumentException();
  for(String field:fields)if(!input.has(field))throw new IllegalArgumentException();
  return String.join("\n",lines);
 }
 private static boolean registered(JSONObject c){return !c.optString("switchToken").isEmpty()&&!c.optString("switchSecret").isEmpty();}
 static JSONObject safeView(JSONObject c)throws JSONException{
  JSONObject result=new JSONObject();
  for(String name:new String[]{"aiEnabled","weatherEnabled","switchEnabled"})result.put(name,c.optBoolean(name));
  for(String name:new String[]{"city","lightId","acId"})result.put(name,c.optString(name));
  return result.put("aiModel",c.optString("aiModel",DEFAULT_MODEL)).put("hasAi",c.has("aiKey")).put("hasSwitch",registered(c));
 }

 static final class Chat {
  private final Deque<JSONObject> turns=new ArrayDeque<>();
  private long last;
  private int generation;
  synchronized void reset(){turns.clear();last=0;generation++;}
  Object answer(Transport client,JSONObject c,String line,long now)throws Exception{
   if(!c.optBoolean("aiEnabled")||line.trim().isEmpty())return JSONObject.NULL;
   if(line.length()>1000)throw new Failure("もう少し短く話してみてね。");
   JSONArray messages=new JSONArray();
   JSONObject user=new JSONObject().put("role","user").put("content",line);
   int epoch;
   synchronized(this){
    if(now-last>600000)reset();
    epoch=++generation;
    for(JSONObject item:turns)messages.put(item);
   }
   messages.put(user);
   JSONObject body=new JSONObject().put("model",c.optString("aiModel",DEFAULT_MODEL))
    .put("instructions","あなたは日本語で話す相棒のこはく。親しみのある自然な口調で簡潔に、読み上げやすい一、二文で返事をする。記号や見出しは避ける。家電や端末の操作、予定の登録、ウェブ閲覧はできない。実行したふりをしない。")
    .put("store",false).put("max_output_tokens",420).put("input",messages);
   if(DEFAULT_MODEL.equals(body.getString("model")))body.put("reasoning",new JSONObject().put("effort","none"));
   JSONObject response=client.request(AI,body,Collections.singletonMap("Authorization","Bearer "+c.getString("aiKey")));
   if(!"completed".equals(response.optString("status")))throw new Failure("AI の返答が途中で止まりました。");
   JSONArray output=response.getJSONArray("output");
   StringBuilder text=new StringBuilder();
   for(int i=0;i<output.length();i++){
    JSONObject item=output.getJSONObject(i);
    if(!"message".equals(item.optString("type")))continue;
    JSONArray parts=item.getJSONArray("content");
    for(int j=0;j<parts.length();j++){
     JSONObject part=parts.getJSONObject(j);
     if("output_text".equals(part.optString("type")))text.append(part.optString("text"));
     if("refusal".equals(part.optString("type")))text.append(part.optString("refusal"));
    }
   }
   String reply=text.toString().trim();
   if(reply.isEmpty())throw new Failure("AI の返事を取得できませんでした。");
  if(reply.codePointCount(0,reply.length())>160)reply=reply.substring(0,reply.offsetByCodePoints(0,159))+"…";
   synchronized(this){
    if(epoch!=generation)return JSONObject.NULL;
    turns.addLast(user);
    turns.addLast(new JSONObject().put("role","assistant").put("content",reply));
    while(turns.size()>8)turns.removeFirst();
    last=now;
   }
   return reply;
  }
 }

 private static JSONObject switchRequest(Transport client,JSONObject c,String suffix,JSONObject body)throws Exception{
  if(!registered(c))throw new Failure("SwitchBot のトークンとシークレットを保存してください。");
  String token=c.getString("switchToken"),time=String.valueOf(System.currentTimeMillis()),nonce=UUID.randomUUID().toString();
  Mac sig=Mac.getInstance("HmacSHA256");
  sig.init(new SecretKeySpec(c.getString("switchSecret").getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
  Map<String,String> headers=new HashMap<>();
  headers.put("Authorization",token);headers.put("t",time);headers.put("nonce",nonce);
  headers.put("sign",Base64.getEncoder().encodeToString(sig.doFinal((token+time+nonce).getBytes(StandardCharsets.UTF_8))));
  JSONObject response=client.request(SWITCH+suffix,body,headers);
  if(response.optInt("statusCode")!=100)throw new Failure("SwitchBot が受け付けませんでした。機器の状態と登録内容を確認してね。");
  return response.optJSONObject("body");
 }
 private static final Set<String> LIGHTS=new HashSet<>(Arrays.asList(
  "Ceiling Light","Ceiling Light Pro","Color Bulb","Floor Lamp","Strip Light","Strip Light 3",
  "RGBICWW Floor Lamp","RGBICWW Strip Light","RGBICWW Ceiling Light","RGBICWW Light Bars",
  "RGBIC Neon Rope Light","RGBIC Neon Wire Rope Light","Permanent Outdoor Lights"));
 static JSONArray list(Transport client,JSONObject c)throws Exception{
  JSONObject devices=switchRequest(client,c,"",null);
  if(devices==null)throw new Failure("SwitchBot の機器一覧を取得できませんでした。");
  JSONArray safe=new JSONArray();
  for(String list:new String[]{"deviceList","infraredRemoteList"}){
   boolean ir=list.equals("infraredRemoteList");
   JSONArray entries=devices.optJSONArray(list);
   if(entries==null)continue;
   for(int i=0;i<entries.length();i++){
    JSONObject d=entries.getJSONObject(i);
    String id=d.optString("deviceId"),type=d.optString(ir?"remoteType":"deviceType");
    String kind=ir?(type.equals("Air Conditioner")?"ac":type.equals("Light")?"light":""):LIGHTS.contains(type)?"light":"";
    if(kind.isEmpty()||!id.matches("[A-Za-z0-9_-]{1,80}"))continue;
    String name=d.optString("deviceName",id);
    if(name.length()>64)name=name.substring(0,64);
    safe.put(new JSONObject().put("device",kind).put("id",id).put("name",name));
   }
  }
  return safe;
 }
 static String control(Transport client,JSONObject c,String device,boolean on)throws Exception{
  if(!c.optBoolean("switchEnabled"))throw new Failure("SwitchBot はオフです。");
  if(!"light".equals(device)&&!"ac".equals(device))throw new Failure("その家電は操作できません。");
  String target=device.equals("light")?"照明":"エアコン";
  String id=c.optString(device+"Id");
  if(id.isEmpty())throw new Failure(target+"のデバイスを設定してね。");
  // Validate the actual device type before any mutation, even after a phone import.
  JSONArray available=list(client,c);
  for(int i=0;i<available.length();i++){
   JSONObject item=available.getJSONObject(i);
   if(!device.equals(item.getString("device"))||!id.equalsIgnoreCase(item.getString("id")))continue;
   if(!client.confirm(target,item.optString("name",id),on))return "操作を取り消したよ。";
   JSONObject cmd=new JSONObject().put("command",on?"turnOn":"turnOff").put("parameter","default").put("commandType","command");
   switchRequest(client,c,"/"+item.getString("id")+"/commands",cmd);
   return target+"を"+(on?"つける":"消す")+"指示を送ったよ。";
  }
  throw new Failure(target+"のデバイスIDか機器の種類を確認してね。");
 }

 private static JSONObject city(Transport client,String query)throws Exception{
  JSONObject result=client.request("https://geocoding-api.open-meteo.com/v1/search?language=ja&count=5&countryCode=JP&name="+
    URLEncoder.encode(query,"UTF-8"),null,Collections.emptyMap());
  JSONArray choices=result.optJSONArray("results");
  if(choices==null)return null;
  for(int i=0;i<choices.length();i++){
   JSONObject point=choices.getJSONObject(i);
   String code=point.optString("feature_code");
   if(code.startsWith("PPL")||code.startsWith("ADM"))return point;
  }
  return null;
 }
 static JSONObject forecast(Transport client,JSONObject c)throws Exception{
  if(!c.optBoolean("weatherEnabled"))throw new Failure("天気はオフです。");
  String name=c.getString("city");
  String query=name.equals("東京")?"東京都":name;
  JSONObject point=city(client,query);
  if(point==null&&query.endsWith("市")&&query.length()>=3)point=city(client,query.substring(0,query.length()-1));
  if(point==null&&query.matches(".*[一-龯ぁ-んァ-ヶ].*")&&!query.endsWith("市"))point=city(client,query+"市");
  if(point==null)throw new Failure("地域が見つかりません。市名かローマ字で入力してください。");
  String coords=String.format(Locale.US,"latitude=%.2f&longitude=%.2f",point.getDouble("latitude"),point.getDouble("longitude"));
  JSONObject report=client.request("https://api.open-meteo.com/v1/forecast?"+coords+
    "&timezone=Asia%2FTokyo&forecast_days=7&current=temperature_2m,weather_code"+
    "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max",null,Collections.emptyMap());
  JSONObject daily=report.getJSONObject("daily"),now=report.getJSONObject("current");
  JSONArray days=new JSONArray();
  for(int i=0;i<7;i++){
   JSONObject day=new JSONObject().put("date",daily.getJSONArray("time").getString(i)).put("code",daily.getJSONArray("weather_code").getInt(i))
    .put("high",Math.round(daily.getJSONArray("temperature_2m_max").getDouble(i)))
    .put("low",Math.round(daily.getJSONArray("temperature_2m_min").getDouble(i)));
   JSONArray rain=daily.optJSONArray("precipitation_probability_max");
   if(rain!=null&&!rain.isNull(i))day.put("rain",rain.getInt(i));
   days.put(day);
  }
  return new JSONObject().put("city",name).put("name",point.optString("name",name))
   .put("temp",Math.round(now.getDouble("temperature_2m"))).put("code",now.getInt("weather_code"))
   .put("days",days).put("time",System.currentTimeMillis());
 }
}
