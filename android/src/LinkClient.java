package jp.kohaku.roomlink;
import java.net.*;
import java.io.*;
import java.util.*;
import javax.net.ssl.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.security.auth.x500.X500Principal;
import java.nio.charset.StandardCharsets;

final class LinkClient {
 final String ip,id,auth;
 final boolean wan;
 final SSLSocketFactory factory;
 private final Set<HttpsURLConnection> active=Collections.newSetFromMap(new IdentityHashMap<>());
 private volatile boolean closed;
 // Keep streamed responses registered until WebView closes their input.
 void release(HttpsURLConnection c){
  synchronized(active){if(!active.remove(c))return;}
  c.disconnect();
 }
 void cancel(){
  final List<HttpsURLConnection> pending;
  synchronized(active){
   closed=true;
   if(active.isEmpty())return;
   pending=new ArrayList<>(active);active.clear();
  }
  // Called from Activity lifecycle callbacks. TLS teardown can block.
  new Thread(()->{
   for(HttpsURLConnection c:pending)try{c.disconnect();}catch(RuntimeException ignored){}
  },"Kohaku-disconnect").start();
 }
 static String mac(String code,byte[] data)throws GeneralSecurityException{
  Mac m=Mac.getInstance("HmacSHA256");
  m.init(new SecretKeySpec(code.getBytes(StandardCharsets.US_ASCII),"HmacSHA256"));
  StringBuilder s=new StringBuilder();
  for(byte b:m.doFinal(data))s.append(Integer.toHexString((b&255)|256).substring(1));
  return s.toString();
 }
 LinkClient(String address,final String code,String device)throws Exception{
  wan=address.startsWith("https://");
  if(wan){
   URI uri=new URI(address);
   String host=uri.getHost();
   int port=uri.getPort();
   if(host==null || host.length()>253 || !host.matches("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?") || port==0 || port>65535 ||
       !code.matches("[A-Za-z0-9_-]{43}"))throw new IOException();
   String base="https://"+host+(port==-1?"":":"+port);
   if(!address.equals(base) && !address.equals(base+"/"))throw new IOException();
   ip=port==443?"https://"+host:base;id=device;auth="Bearer "+code;factory=null;
   return;
  }
  if(!address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")||!code.matches("[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{16}")||!device.matches("[a-f0-9]{32}"))throw new IOException();
  InetAddress target=InetAddress.getByName(address);
  if(!target.isSiteLocalAddress()||!target.getHostAddress().equals(address))throw new IOException();
  ip=address;id=device;
  auth="Bearer "+mac(code,("device:"+id).getBytes(StandardCharsets.US_ASCII));
  SSLContext tls=SSLContext.getInstance("TLS");
  tls.init(null,new TrustManager[]{new X509TrustManager(){
   public void checkClientTrusted(X509Certificate[] c,String a)throws CertificateException{throw new CertificateException();}
   public X509Certificate[] getAcceptedIssuers(){return new X509Certificate[0];}
   public void checkServerTrusted(X509Certificate[] chain,String alg)throws CertificateException{
    if(chain==null||chain.length!=1)throw new CertificateException();
    try{
     X509Certificate leaf=chain[0];
     leaf.checkValidity();
     PublicKey key=leaf.getPublicKey();
     X500Principal expected=new X500Principal("CN="+mac(code,key.getEncoded()));
     if(!expected.equals(leaf.getSubjectX500Principal()))throw new CertificateException();
     leaf.verify(key);
    }catch(GeneralSecurityException e){throw new CertificateException(e);}
   }
  }},new SecureRandom());
  factory=tls.getSocketFactory();
 }
 static int limit(String path){return "/transcribe".equals(path)?1100000:"/ask".equals(path)?460000:64000;}
 static boolean allowed(String path){
  return Arrays.asList("/hello","/iro/state","/iro/say","/key/status","/register","/ask","/explore","/transcribe","/connect","/refresh","/forget").contains(path);
 }
 static String route(String path)throws IOException{
  switch(path){
   case "/hello":return "/v1/status";
   case "/iro/state":return "/v1/audio/status";
   case "/iro/say":return "/v1/audio/speech";
   case "/key/status":return "/v1/realtime/status";
   case "/register":return "/v1/realtime/sessions";
   case "/transcribe":return "/v1/assistant/transcribe";
   case "/explore":return "/v1/assistant/explore";
   case "/ask":return "/v1/assistant/ask";
   case "/connect":return "/v1/realtime/calls";
   case "/refresh":return "/v1/realtime/refresh";
   case "/forget":return "/v1/realtime/close";
   default:throw new IOException();
  }
 }
 HttpsURLConnection post(String path,byte[] body)throws Exception{
  if(!allowed(path)||body.length>limit(path))throw new IOException();
  HttpsURLConnection c=(HttpsURLConnection)new URL(wan?ip+route(path):"https://"+ip+":18759"+path).openConnection(Proxy.NO_PROXY);
  // Internet hosts use standard platform chain and hostname validation.
  if(!wan)c.setSSLSocketFactory(factory);
  boolean get=wan&&route(path).endsWith("/status");
  if(wan&&path.equals("/register"))body="{}".getBytes(StandardCharsets.UTF_8);
  c.setConnectTimeout(wan?9000:4000);c.setReadTimeout(path.equals("/iro/say")?100000:path.equals("/explore")?65000:(path.equals("/ask")||path.equals("/transcribe")||path.equals("/connect"))?26000:5000);
  c.setUseCaches(false);c.setInstanceFollowRedirects(false);
  c.setRequestMethod(get?"GET":"POST");c.setRequestProperty("Content-Type","application/json");
  c.setRequestProperty("Authorization",auth);if(!wan)c.setRequestProperty("X-Kohaku-Device",id);
  c.setRequestProperty("Accept-Encoding","identity");
  if(!get){c.setDoOutput(true);c.setFixedLengthStreamingMode(body.length);}
  synchronized(active){
   if(closed)throw new InterruptedIOException();
   active.add(c);
  }
  try{
   if(!get)try(OutputStream out=c.getOutputStream()){
    if(closed)throw new InterruptedIOException();
    out.write(body);
   }
   if(closed)throw new InterruptedIOException();
   c.getResponseCode();
   if(closed)throw new InterruptedIOException();
   return c;
  }catch(Exception e){release(c);throw e;}
 }
}
