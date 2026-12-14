package jp.kohaku.roomlink;
import java.io.*;
import java.nio.file.*;
import javax.net.ssl.HttpsURLConnection;
import java.nio.charset.StandardCharsets;
class WanProbe {
 static String base="https://kohaku.test:19443";
 static String id="f".repeat(32);
 static byte[] check(LinkClient c,String path,String json,int status)throws Exception{
  HttpsURLConnection r=c.post(path,json.getBytes(StandardCharsets.UTF_8));
  int code=r.getResponseCode();
  if(code!=status)throw new AssertionError(path+" status "+code);
  byte[] data=code==200?r.getInputStream().readAllBytes():new byte[0];
  System.out.println(path+" "+code+" bytes="+data.length+" lead="+r.getHeaderField("X-First-Bytes"));
  r.disconnect();return data;
 }
 public static void main(String[] args)throws Exception{
  String t=Files.readString(Path.of("token")).trim();
  for(String url:new String[]{"http://kohaku.test","https://name@kohaku.test","https://kohaku.test/?q","https://kohaku.test/test","https://kohaku.test:0"}){
   try{new LinkClient(url,t,id);throw new AssertionError(url);}catch(IOException e){}
  }
  LinkClient l=new LinkClient(base,t,id);
  check(new LinkClient(base,"z".repeat(43),id),"/hello","{}",401);
  String status=new String(check(l,"/hello","{}",200));
  if(!status.contains("\"transport\":\"https\""))throw new AssertionError(status);
  check(l,"/iro/state","{}",200);
  check(l,"/key/status","{}",200);
  check(l,"/iro/say","{}",400);
  if(status.contains("\"calls\":true")){
   String lease=new String(check(l,"/register","{}",200));
   if(lease.length()!=48)throw new AssertionError();
   String body="{\"id\":\""+lease+"\"}";
   check(l,"/refresh",body,204);check(l,"/forget",body,204);check(l,"/refresh",body,410);
  }else check(l,"/register","{}",403);
  byte[] pcm=check(l,"/iro/say","{\"voice\":\"IroA\",\"steps\":2,\"text\":\"こんにちは、こはくだよ。聞こえるかな？\"}",200);
  if(pcm.length<48000 || pcm.length%2!=0)throw new AssertionError();
  Files.write(Path.of("wan.pcm"),pcm);
 }
}
