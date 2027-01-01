package jp.kohaku.roomlink;

import java.io.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import static java.nio.charset.StandardCharsets.*;

// JVM only. Compile with android/src/PhoneSetupServer.java, no Android runtime needed.
public final class PhoneSetupServerTest implements PhoneSetupServer.Listener {
 private static final String PAGE="<!doctype html><title>こはく</title>";
 private static final String LOCAL="KSET1|"+Base64.getEncoder().encodeToString("{\"city\":\"岐阜市\"}".getBytes(UTF_8));
 private final BlockingQueue<String> events=new LinkedBlockingQueue<>();
 private final PhoneSetupServer server;
 private final URL url;
 private final String host,origin;
 public void received(String payload){events.add(payload);}
 public void expired(){events.add("expired");}
 private static void check(boolean ok){if(!ok)throw new AssertionError();}
 private PhoneSetupServerTest(int lifetime)throws Exception{
  server=PhoneSetupServer.start((Inet4Address)InetAddress.getByName("127.0.0.1"),PAGE.getBytes(UTF_8),lifetime,this);
  url=new URL(server.url());
  host=url.getAuthority();origin="http://"+host;
  check(url.getPath().matches("/[a-zA-Z0-9_-]{22}")&&url.getRef().matches("[a-zA-Z0-9_-]{43}"));
 }
 private Socket connect()throws IOException{
  Socket socket=new Socket();
  socket.connect(new InetSocketAddress(url.getHost(),url.getPort()),1000);
  socket.setSoTimeout(2500);return socket;
 }
 private void stopped()throws IOException,InterruptedException{
  // On Linux the listening port can briefly complete a TCP handshake while
  // close() wakes the thread blocked in accept(). Wait for that thread to exit.
  if(!server.awaitListenerClosed(2000))throw new AssertionError("Accept thread did not stop");
  try(Socket ignored=connect()){throw new AssertionError("Listener remained open");}
  catch(ConnectException expected){}
  check(events.isEmpty());
 }
 private byte[] seal(String data)throws Exception{
  byte[] key=Base64.getUrlDecoder().decode(url.getRef()),iv=new byte[12];
  new SecureRandom().nextBytes(iv);
  Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
  ByteArrayOutputStream out=new ByteArrayOutputStream();
  out.write(iv);out.write(cipher.doFinal(data.getBytes(UTF_8)));return out.toByteArray();
 }
 private String request(String head,byte[] body)throws IOException{
  try(Socket s=connect()){
   OutputStream out=s.getOutputStream();out.write((head+"\r\n\r\n").getBytes(US_ASCII));
   if(body!=null)out.write(body);
   out.flush();
   ByteArrayOutputStream response=new ByteArrayOutputStream();
   byte[] b=new byte[2048];int n;
   while((n=s.getInputStream().read(b))!=-1)response.write(b,0,n);
   return response.toString("UTF-8");
  }
 }
 private String postHeader(int n){
  return "POST "+url.getPath()+" HTTP/1.1\r\nHost: "+host+"\r\nOrigin: "+origin+
    "\r\nContent-Type: application/octet-stream\r\nContent-Length: "+n;
 }
 private String post(byte[] body)throws IOException{return request(postHeader(body.length),body);}
 private static void code(String response,int status){check(response.startsWith("HTTP/1.1 "+status+" "));}
 private void flow()throws Exception{
  try(PhoneSetupServer ignored=server;Socket spare=connect()){
   spare.getOutputStream().write("GET ".getBytes(US_ASCII)); // preconnected browser socket
   String get="GET "+url.getPath()+" HTTP/1.1\r\nHost: "+host;
   for(int i=0;i<2;i++){
    String page=request(get,null);code(page,200);
    check(page.endsWith("\r\n\r\n"+PAGE)&&page.contains("Cache-Control: no-store")
      &&page.contains("frame-ancestors 'none'")&&page.contains("Referrer-Policy: no-referrer")
      &&!page.contains(url.getRef())&&!page.contains("Access-Control-Allow-Origin"));
   }
   code(request(get.replace(url.getPath(),"/"),null),404);
   code(request(get.replace(url.getPath(),url.getPath()+"?a=1"),null),404);
   code(request(get.replace(host,"other.example"),null),403);
   byte[] good=seal(LOCAL),bad=good.clone();
   bad[bad.length-1]^=1;
   String head=postHeader(good.length);
   code(request(head.replace(origin,"http://other.example"),null),403);
   code(request(head.replace("Origin: "+origin+"\r\n",""),null),403);
   code(request(head+"\r\norigin: "+origin,null),400);
   code(request(head.replace("application/octet-stream","text/plain"),null),415);
   code(request(head+"\r\nTransfer-Encoding: chunked",null),400);
   code(request(postHeader(4096+29),null),400);
   code(request(postHeader(0),null),400);
   code(post(bad),400);
   code(post(seal("wrong|type")),400);
   check(events.isEmpty());
   code(post(good),202);
   check(LOCAL.equals(events.poll(2,TimeUnit.SECONDS)));
   check(spare.getInputStream().read()==-1);
   stopped();
  }
 }
 private void once(String payload)throws Exception{
  ExecutorService pool=Executors.newFixedThreadPool(2);
  try(PhoneSetupServer ignored=server){
   byte[] data=seal(payload);
   Callable<Boolean> attempt=()->{
    try{return post(data).startsWith("HTTP/1.1 202 ");}catch(IOException e){return false;}
   };
   Future<Boolean> a=pool.submit(attempt),b=pool.submit(attempt);
   check(a.get()^b.get());
   check(payload.equals(events.poll(2,TimeUnit.SECONDS)));
   stopped();
  }finally{pool.shutdownNow();}
 }
 private void finish(boolean expire)throws Exception{
  try(PhoneSetupServer ignored=server;Socket open=connect()){
   open.getOutputStream().write("POST ".getBytes(US_ASCII));
   code(request("GET "+url.getPath()+" HTTP/1.1\r\nHost: "+host,null),200);
   if(expire)check("expired".equals(events.poll(3,TimeUnit.SECONDS)));
   else server.close();
   check(open.getInputStream().read()==-1);
   server.close();stopped();
  }
 }
 public static void main(String[] args)throws Exception{
  new PhoneSetupServerTest(12).flow();
  new PhoneSetupServerTest(12).once("KOH1|192.168.1.20|23456789ABCDEFGH");
  new PhoneSetupServerTest(12).once("KOH2|https://example.com:1234/|testToken_123");
  new PhoneSetupServerTest(12).finish(false);
  new PhoneSetupServerTest(1).finish(true);
  System.out.println("PASS   phone page, headers, AES-GCM, retry, one-shot, spare sockets, close and expiry");
 }
}
