package jp.kohaku.roomlink;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import jp.nuits.muse.protocol.*;

/** JVM check against the actual SDK jars. No account, audio device or network required. */
public final class MuseSkillsTest {
 private static final KohakuSkills tools=KohakuSkills.INSTANCE;
 private static void check(boolean ok){if(!ok)throw new AssertionError();}
 private static void reject(Runnable f){
  try{f.run();throw new AssertionError("Rejected input was accepted");}
  catch(IllegalArgumentException expected){}
 }
 public static void main(String[] args){
  Set<String> names=new HashSet<>();
  for(Command c:tools.list((name,data,continuation)->data)){
   check(c.getName().startsWith("kohaku.")&&names.add(c.getName()));
   String name=c.getName().substring(7);
   check(!tools.allowed(name,false,false,false,false));
   switch(name){
    case "notify":case "display":
     check(!tools.allowed(name,true,true,false,true));
     check(tools.allowed(name,false,false,true,false));break;
    case "agenda":
     check(!tools.allowed(name,true,true,true,false));
     check(!tools.allowed(name,false,true,true,true));
     check(tools.allowed(name,true,false,false,true));break;
    default:
     check(tools.allowed(name,true,false,false,false));
     check(tools.allowed(name,false,true,false,false));
   }
  }
  check(names.size()==11);
  check(!tools.allowed("camera",true,true,true,true));
  check(!tools.allowed("arbitrary",true,true,true,true));
  String b64=Base64.getEncoder().encodeToString(new byte[]{1,0,-1,-1});
  ChatMessage.Voice audio=(ChatMessage.Voice)tools.message("audio","",b64);
  ByteBuffer wav=ByteBuffer.wrap(audio.getWav()).order(ByteOrder.LITTLE_ENDIAN);
  check(wav.capacity()==48&&wav.getInt(4)==40&&wav.getInt(40)==4);
  check(wav.getShort(22)==1&&wav.getInt(24)==16000&&wav.getShort(34)==16);
  check(wav.getShort(44)==1&&wav.getShort(46)==-1&&Boolean.FALSE.equals(audio.getVoice()));
  check(!((ChatMessage.Text)tools.message("text","今何時？","")).getVoice());
  check(!((ChatMessage.Image)tools.message("image","何かな？","/9j/2Q==")).getVoice());
  reject(()->tools.message("audio","","AA=="));
  reject(()->tools.message("audio","",Base64.getEncoder().encodeToString(new byte[256002])));
  reject(()->tools.message("image","",b64));
  reject(()->tools.message("text"," ",""));
  for(ChatSendState sent:ChatSendState.values()){
   ChatResult result=new ChatResult(sent,null,List.of(new ChatReply("id","返事",true,true,"返事")),null,null);
   check(tools.failure(result).isEmpty()==(sent==ChatSendState.ACKNOWLEDGED));
   check(!tools.failure(new ChatResult(sent,null,List.of(),null,ChatProblem.TIMEOUT)).isEmpty());
  }
  System.out.println("Muse SDK: 11 command declarations, permissions, text, audio, image and delivery checks passed.");
 }
}
