package jp.kohaku.roomlink;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** One temporary Wi-Fi endpoint, serving only a bundled page and accepting one sealed proposal. */
final class PhoneSetupServer implements Closeable {
 interface Listener {
  void received(String payload);
  void expired();
 }
 private static final int CLIENTS=6, MAX_PAYLOAD=4096, IV=12, TAG=16;
 private static final byte[] EMPTY=new byte[0];
 private final ServerSocket server;
 private final Thread acceptThread;
 private final Listener listener;
 private final String authority,path;
 private final SecretKeySpec key;
 private final byte[] page;
 private final long deadline;
 private final ExecutorService workers=Executors.newFixedThreadPool(CLIENTS);
 private final ScheduledThreadPoolExecutor clock=new ScheduledThreadPoolExecutor(1);
 private final Set<Socket> clients=new HashSet<>();
 private boolean stopped;

 static PhoneSetupServer start(Inet4Address address,byte[] page,int lifetimeSeconds,Listener listener)throws IOException{
  if(address==null||(!address.isSiteLocalAddress()&&!address.isLoopbackAddress())
     ||page==null||listener==null||lifetimeSeconds<=0)throw new IllegalArgumentException();
  PhoneSetupServer s=new PhoneSetupServer(address,page,lifetimeSeconds,listener);
  s.clock.setRemoveOnCancelPolicy(true);
  s.clock.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
  s.clock.schedule(s::expire,lifetimeSeconds,TimeUnit.SECONDS);
  s.acceptThread.start();
  return s;
 }
 private PhoneSetupServer(Inet4Address address,byte[] page,int seconds,Listener listener)throws IOException{
  this.page=page;this.listener=listener;
  byte[] id=new byte[16],secret=new byte[32];
  SecureRandom random=new SecureRandom();random.nextBytes(id);random.nextBytes(secret);
  key=new SecretKeySpec(secret,"AES");
  path="/"+encode(id);
  server=new ServerSocket(0,CLIENTS,address);
  acceptThread=new Thread(this::accept,"Kohaku-phone");
  authority=address.getHostAddress()+":"+server.getLocalPort();
  deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
 }
 private static String encode(byte[] data){return Base64.getUrlEncoder().withoutPadding().encodeToString(data);}
 // The fragment stays in the scanner's browser. The HTTP request includes only the path.
 String url(){return "http://"+authority+path+"#"+encode(key.getEncoded());}

 // Never join from close() or under the server lock: accept() may need it to exit.
 boolean awaitListenerClosed(long timeoutMillis)throws InterruptedException{
  acceptThread.join(timeoutMillis);
  return !acceptThread.isAlive();
 }
 private void accept(){
  try{while(true)dispatch(server.accept());}
  catch(IOException e){expire();}
 }
 private static void discard(Closeable c){try{c.close();}catch(IOException ignored){}}
 private synchronized void dispatch(Socket socket){
  if(stopped||clients.size()>=CLIENTS){discard(socket);return;}
  clients.add(socket);
  // Browsers can open spare sockets before making a request. Bound both concurrent
  // clients and total request time, including a stalled write or trickled headers.
  ScheduledFuture<?> timeout=clock.schedule(()->discard(socket),6,TimeUnit.SECONDS);
  workers.execute(()->{
   try{socket.setSoTimeout(3000);serve(socket);}
   catch(IOException ignored){}
   finally{
    discard(socket);timeout.cancel(false);
    synchronized(PhoneSetupServer.this){clients.remove(socket);}
   }
  });
 }
 // Reserve the only successful response before writing it. Other requests,
 // expiry and lifecycle cancellation all race for this same transition.
 private synchronized boolean stop(Socket winner){
  if(stopped||winner!=null&&System.nanoTime()-deadline>=0)return false;
  stopped=true;
  discard(server);
  for(Socket s:clients)if(s!=winner)discard(s);
  workers.shutdown();clock.shutdown();
  return true;
 }
 @Override public void close(){stop(null);}
 private void expire(){if(stop(null))listener.expired();}

 private void serve(Socket socket)throws IOException{
  InputStream in=new BufferedInputStream(socket.getInputStream());
  String[] headers=readHeaders(in);
  boolean get=headers[0].equals("GET "+path+" HTTP/1.1");
  if(!get&&!headers[0].equals("POST "+path+" HTTP/1.1")){
   reply(socket,"404 Not Found",EMPTY);return;
  }
  Map<String,String> fields=new HashMap<>();
  for(int i=1;i<headers.length;i++){
   int colon=headers[i].indexOf(':');
   if(colon<=0){reply(socket,"400 Bad Request",EMPTY);return;}
   String name=headers[i].substring(0,colon).toLowerCase(Locale.ROOT);
   if(!name.matches("[a-z0-9_-]+")||name.equals("transfer-encoding")
     ||fields.put(name,headers[i].substring(colon+1).trim())!=null){
    reply(socket,"400 Bad Request",EMPTY);return;
   }
  }
  if(!authority.equals(fields.get("host"))){reply(socket,"403 Forbidden",EMPTY);return;}
  if(get){reply(socket,"200 OK",page);return;}
  if(!("http://"+authority).equals(fields.get("origin"))){
   reply(socket,"403 Forbidden",EMPTY);return;
  }
  if(!"application/octet-stream".equalsIgnoreCase(fields.get("content-type"))){
   reply(socket,"415 Unsupported Media Type",EMPTY);return;
  }
  String length=fields.get("content-length");
  if(length==null||!length.matches("[0-9]{1,5}")){reply(socket,"400 Bad Request",EMPTY);return;}
  int n=Integer.parseInt(length);
  if(n<=IV+TAG||n>IV+TAG+MAX_PAYLOAD){reply(socket,"400 Bad Request",EMPTY);return;}
  byte[] body=new byte[n];
  new DataInputStream(in).readFully(body);
  String proposal;
  try{proposal=decrypt(body);}
  catch(GeneralSecurityException e){reply(socket,"400 Bad Request",EMPTY);return;}
  if(proposal==null){reply(socket,"400 Bad Request",EMPTY);return;}
  if(stop(socket)){
   try{reply(socket,"202 Accepted",EMPTY);}
   finally{discard(socket);listener.received(proposal);}
  }
 }
 private String decrypt(byte[] body)throws GeneralSecurityException{
  Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(TAG*8,body,0,IV));
  String value=new String(cipher.doFinal(body,IV,body.length-IV),StandardCharsets.UTF_8);
  // The application still validates the individual fields and asks for approval.
  if(value.matches("KSET1\\|[A-Za-z0-9+/]+={0,2}")
    ||value.matches("KOH[12]\\|[A-Za-z0-9.:/_-]+\\|[A-Za-z0-9_-]+"))return value;
  return null;
 }
 private static String[] readHeaders(InputStream in)throws IOException{
  byte[] bytes=new byte[8192];
  for(int i=0;i<bytes.length;i++){
   int b=in.read();
   if(b<0||b>126||(b<32&&b!='\t'&&b!='\r'&&b!='\n')
     ||(b=='\n'&&(i==0||bytes[i-1]!='\r'))||(i>0&&bytes[i-1]=='\r'&&b!='\n'))throw new IOException();
   bytes[i]=(byte)b;
   if(i>=3&&b=='\n'&&bytes[i-2]=='\n')
    return new String(bytes,0,i-3,StandardCharsets.US_ASCII).split("\r\n",-1);
  }
  throw new IOException();
 }
 private static void reply(Socket socket,String status,byte[] body)throws IOException{
  String headers="HTTP/1.1 "+status+"\r\nConnection: close\r\nContent-Length: "+body.length+
   "\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer"+
   "\r\nContent-Security-Policy: frame-ancestors 'none'\r\nX-Content-Type-Options: nosniff\r\n\r\n";
  OutputStream out=socket.getOutputStream();
  out.write(headers.getBytes(StandardCharsets.US_ASCII));
  if(body.length!=0)out.write(body);
  out.flush();
 }
}
