package jp.kohaku.roomlink;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

// This is a capability bridge, not a general HTTP proxy. Only packaged room.html
// can request work. No caller can read a credential or specify a destination URL.
final class EchoOnline {
 private static final String ALIAS="KohakuEchoOnline1";
 private final Main owner;
 private SharedPreferences prefs;
 private final ExecutorService workers=Executors.newFixedThreadPool(3);
 private final ConcurrentMap<Integer,Job> jobs=new ConcurrentHashMap<>();
 private volatile boolean foreground,room,destroyed;
 private final EchoApi.Chat chat=new EchoApi.Chat();
 private ConnectivityManager manager;
 private volatile int revision;
 private final ConnectivityManager.NetworkCallback network=new ConnectivityManager.NetworkCallback(){
  @Override public void onAvailable(Network n){send("reconnect()");}
 };
 EchoOnline(Main activity){owner=activity;}
 void create(){
  prefs=owner.getSharedPreferences("echoOnline",Context.MODE_PRIVATE);
  owner.view.addJavascriptInterface(new Bridge(),"EchoNet");
  try{
   manager=owner.getSystemService(ConnectivityManager.class);
   manager.registerDefaultNetworkCallback(network);
  }catch(RuntimeException e){manager=null;}
 }
 private boolean active(){return room&&foreground&&!destroyed;}
 private boolean visible(){return active()&&(Main.BASE+"room").equals(owner.view.getUrl());}
 private void send(String expression){
  owner.runOnUiThread(()->{if(visible())owner.view.evaluateJavascript("window.echoOnline?."+expression,null);});
 }
 void ready(boolean inRoom){
  room=inRoom;
  if(inRoom)send("reload()");
  else {cancelAll();chat.reset();}
 }
 void resume(){foreground=true;send("reload()");}
 void pause(){
  // Android can pause a WebView without firing visibilitychange (e.g. permissions).
  send("pause()");foreground=false;cancelAll();
 }
 void destroy(){
  destroyed=true;
  if(manager!=null)try{manager.unregisterNetworkCallback(network);}catch(RuntimeException ignored){}
  cancelAll();workers.shutdownNow();chat.reset();
 }
 private void cancelAll(){for(Job task:jobs.values())task.cancel();}

 // The phone and the local settings panel share one validation and encryption path.
 // Omitted fields preserve the old value. Secrets are never echoed back.
 synchronized void configure(JSONObject patch){
  try{
   JSONObject next=EchoApi.merge(read("options"),patch);
   String box=seal("options",next);
   if(!prefs.edit().putString("options",box).commit())throw new IOException();
   revision++;
   chat.reset();
  }catch(IllegalArgumentException e){throw e;}
   catch(Exception e){throw new IllegalStateException("端末の保護された設定を保存できません。");}
 }
 private JSONObject read(String name)throws Exception{
  String value=prefs.getString(name,"");
  if(value.isEmpty())return new JSONObject();
  byte[] raw=Base64.decode(value,Base64.NO_WRAP);
  if(raw.length<28)throw new IOException();
  Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.DECRYPT_MODE,WanVault.store().getKey(ALIAS,null),new GCMParameterSpec(128,raw,0,12));
  cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
  return new JSONObject(new String(cipher.doFinal(raw,12,raw.length-12),StandardCharsets.UTF_8));
 }
 private String seal(String name,JSONObject data)throws Exception{
  KeyStore store=WanVault.store();
  SecretKey key=(SecretKey)store.getKey(ALIAS,null);
  if(key==null){
   KeyGenerator gen=KeyGenerator.getInstance("AES","AndroidKeyStore");
   gen.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
    .setKeySize(256).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
   key=gen.generateKey();
  }
  Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.ENCRYPT_MODE,key);
  cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
  ByteArrayOutputStream out=new ByteArrayOutputStream();
  if(cipher.getIV().length!=12)throw new IOException();
  out.write(cipher.getIV());
  out.write(cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8)));
  return Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP);
 }
 private synchronized JSONObject status(JSONObject config)throws Exception{
  JSONObject view=EchoApi.safeView(config);
  // A server outage must never silently turn linked conversations into personal API calls.
  view.put("canChat",owner.standalone&&!owner.echo.recovering());
  if(config.optBoolean("weatherEnabled")){
   JSONObject cache=null;
   try{cache=read("forecast");}catch(Exception ignored){}
   if(cache!=null&&cache.optString("city").equals(config.optString("city")))view.put("forecast",cache);
  }
  return view;
 }
 final class Bridge {
  @JavascriptInterface public boolean request(int id,String action,String input){
   if(!active()||id<1||action==null||input==null||input.length()>8192||jobs.size()>=6)return false;
   Job task=new Job(id,action,input);
   if(jobs.putIfAbsent(id,task)!=null)return false;
   try{workers.execute(task);return true;}
   catch(RejectedExecutionException e){jobs.remove(id,task);return false;}
  }
  @JavascriptInterface public void cancel(int id){Job task=jobs.get(id);if(task!=null)task.cancel();}
 }
 private final class Job implements Runnable, EchoApi.Transport {
  final int id;
  final String action,input;
  final int version=revision;
  volatile HttpsURLConnection activeConnection;
  volatile boolean cancelled;
  private volatile AlertDialog prompt;
  private final CompletableFuture<Boolean> answer=new CompletableFuture<>();
  Job(int id,String action,String input){this.id=id;this.action=action;this.input=input;}
  void cancel(){
   cancelled=true;
   answer.complete(false);
   HttpsURLConnection c=activeConnection;
   if(c!=null)try{workers.execute(c::disconnect);}catch(RejectedExecutionException ignored){}
   closePrompt();
  }
  private void closePrompt(){owner.runOnUiThread(()->{if(prompt!=null){prompt.dismiss();prompt=null;}});}
  private void check()throws InterruptedIOException{
   if(cancelled||!active()||version!=revision||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
  }
  @Override public boolean confirm(String appliance,String name,boolean on)throws Exception{
   check();
   owner.runOnUiThread(()->{
    if(!visible()||cancelled||version!=revision||answer.isDone()){answer.complete(false);return;}
    String target=appliance.equals(name)?appliance:appliance+"（"+name+"）";
    prompt=new AlertDialog.Builder(owner).setTitle("SwitchBot")
     .setMessage(target+"を"+(on?"つけますか？":"消しますか？"))
     .setPositiveButton(on?"つける":"消す",(d,w)->answer.complete(true))
     .setNegativeButton("キャンセル",(d,w)->answer.complete(false))
     .setOnCancelListener(d->answer.complete(false)).create();
    prompt.show();
   });
   try{return answer.get(24,TimeUnit.SECONDS);}
   catch(TimeoutException e){answer.complete(false);return false;}
   finally{closePrompt();}
  }
  @Override public JSONObject request(String url,JSONObject body,Map<String,String> headers)throws Exception{
   check();
   HttpsURLConnection c=(HttpsURLConnection)new URL(url).openConnection();
   activeConnection=c;
   try{
    c.setConnectTimeout(6500);c.setReadTimeout(url.startsWith(EchoApi.AI)?23000:8500);
    c.setInstanceFollowRedirects(false);c.setUseCaches(false);
    c.setRequestProperty("Accept","application/json");
    for(Map.Entry<String,String> h:headers.entrySet())c.setRequestProperty(h.getKey(),h.getValue());
    check();
    if(body!=null){
     byte[] data=body.toString().getBytes(StandardCharsets.UTF_8);
     c.setDoOutput(true);c.setRequestMethod("POST");
     c.setRequestProperty("Content-Type","application/json; charset=utf-8");
     c.setFixedLengthStreamingMode(data.length);
     try(OutputStream stream=c.getOutputStream()){check();stream.write(data);}
    }
    int status=c.getResponseCode();
    if(status!=200)throw EchoApi.httpError(url,status);
    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
    byte[] buffer=new byte[4096];
    try(InputStream stream=c.getInputStream()){
     for(int n;(n=stream.read(buffer))!=-1;){
      check();
      if(bytes.size()+n>524288)throw new IOException();
      bytes.write(buffer,0,n);
     }
    }
    check();
    return new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
   }finally{activeConnection=null;c.disconnect();}
  }
  private Object runAction()throws Exception{
   check();
   JSONObject args=new JSONObject(input);
   if(action.equals("save")){
    configure(args);
    return status(read("options"));
   }
   if(action.equals("forget")){chat.reset();return true;}
   JSONObject config=read("options");
   switch(action){
    case "status":return status(config);
    case "forecast":{
     JSONObject value=EchoApi.forecast(this,config);
     synchronized(EchoOnline.this){
      check();
      prefs.edit().putString("forecast",seal("forecast",value)).apply();
     }
     return value;
    }
    case "answer":
     if(!owner.standalone||owner.echo.recovering())return JSONObject.NULL;
     return chat.answer(this,config,args.optString("line"),SystemClock.elapsedRealtime());
    case "switch":return EchoApi.control(this,config,args.getString("device"),args.getBoolean("on"));
    case "devices":return EchoApi.list(this,config);
    default:throw new EchoApi.Failure("この操作には対応していません。");
   }
  }
  @Override public void run(){
   JSONObject response=new JSONObject();
   try{
    try{response.put("value",runAction());}
    catch(EchoApi.Failure e){response.put("error",e.getMessage());}
    catch(IllegalArgumentException|IllegalStateException e){
     response.put("error",action.equals("save")?e.getMessage():"登録内容を確認してください。");
    }
    catch(IOException e){
     response.put("error",action.equals("switch")?"家電の動作を確認できません。状態を確認してね。":
      "接続できませんでした。端末の操作は引き続き使えます。");
    }
    catch(Exception e){response.put("error","設定または接続先の応答を確認できません。");}
    if(!cancelled)send("result("+id+","+response.toString().replace("\u2028","\\u2028").replace("\u2029","\\u2029")+")");
   }catch(JSONException ignored){}
   finally{jobs.remove(id,this);}
  }
 }
}
