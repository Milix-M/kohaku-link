package jp.kohaku.roomlink;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import jp.nuits.muse.protocol.*;
import org.json.JSONObject;

/** JVM check against the actual SDK jars. No account, audio device or network required. */
public final class MuseSkillsTest {
 private static final KohakuSkills tools=KohakuSkills.INSTANCE;
 private static void check(boolean ok){if(!ok)throw new AssertionError();}
 private static void reject(Runnable f){
  try{f.run();throw new AssertionError("Rejected input was accepted");}
  catch(IllegalArgumentException expected){}
 }
 public static void main(String[] args){
  check(KohakuSkills.guide.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=4096);
  Set<String> names=new HashSet<>();
  for(Command c:tools.list((name,data,continuation)->data)){
   String full=c.getName();
   check(names.add(full));
   String key=full.startsWith("kohaku.")?full.substring(7):full;
   check(!tools.allowed(key,false,false,false));
   switch(key){
    case "wol":case "device_status":
     check(!tools.allowed(key,true,true,true,false));
     check(!tools.allowed(key,false,false,true,true));
     check(tools.allowed(key,true,false,false,true));
     check(tools.allowed(key,false,true,false,true));break;
    case "notify":
     check(!tools.allowed(key,true,true,false));
     check(tools.allowed(key,false,false,true));break;
    case "display.card":
     check(tools.allowed(key,true,false,false));
     check(tools.allowed(key,false,false,true));
     check(!tools.allowed(key,false,true,false));break;
    default:
     check(tools.allowed(key,true,false,false));
     check(tools.allowed(key,false,true,false));
   }
  }
  check(names.size()==14 && names.containsAll(List.of("kohaku.wol","kohaku.device_status")) && names.contains("kohaku.health"));
  check(!names.contains("kohaku.brightness") && !tools.allowed("brightness",true,true,true,true));
  PcRegistration empty=new PcRegistration(null,false);
  JSONObject proposal=new JSONObject().put("mac","020000001011").put("ip","").put("tcp","").put("allow",false);
  PcRegistration registered=empty.propose(proposal);
  check(!registered.getAllowMuse() && registered.getTarget().address==null);
  check(registered.snapshot().getString("suffix").equals("10:11") && !registered.snapshot().has("mac"));
  proposal.put("mac","").put("ip","192.168.1.25").put("tcp","27036").put("allow",true);
  reject(()->empty.propose(proposal));
  PcRegistration updated=registered.propose(proposal);
  check(updated.getTarget().mac.equals(registered.getTarget().mac) && updated.getAllowMuse());
  check(updated.summary().contains("27036") && updated.summary().contains("オン"));
  check(updated.propose(new JSONObject().put("remove",true)).equals(empty));
  reject(()->updated.propose(proposal.put("allow","true")));
  reject(()->updated.propose(proposal.put("allow",true).put("remove",true)));
  PendingEnd pending=new PendingEnd("owner","vm","body",1000,0,false);
  check(pending.equals(PendingEnd.Companion.decode(pending.encode())));
  check(pending.matches("owner","vm") && !pending.matches("owner","other") && !pending.matches("other","vm"));
  check(!pending.exhausted(1001) && pending.exhausted(999) && pending.exhausted(601001));
  for(int i=0;i<=7;i++) {
   PendingEnd item=pending.copy("owner","vm","body",1000,i,false);
   check(item.delayMs()==Math.min(32000,1000<<i) && item.exhausted(1001)==(i==7));
  }
  check(pending.copy("owner","vm","body",1000,1,true).exhausted(1001));
  WakeNames wake=WakeNames.INSTANCE;
  check(wake.matches("Hey, Muse!",List.of()));
  check(wake.matches("ヘイ、ミューズ",List.of()));
  check(wake.matches("へい、ひまり！",List.of("ヒマリ")));
  check(!wake.matches("へい、ひまり",List.of("こはく")));
  check(!wake.matches("ひまり",List.of("ヒマリ")));
  check(!wake.matches("へい",List.of("ヒマリ")));
  check(!wake.matches("はい、ニュース",List.of("ヒマリ")));
  check(wake.matches("ねぇ、こはく！",List.of()));
  check(wake.matches("ねえ、琥珀",List.of()));
  check(!wake.matches("ねえ、琥珀色",List.of()));
  check(!wake.matches("こはく",List.of()));
  check(!wake.matches("ヘイ、ニュース",List.of()));
  WakeMatch match=new WakeMatch();
  check(match.accept(20,6,-10)==null);
  match.setMuse(.15);
  match.setSimilar(.11);
  check(match.accept(20,6,-10)==null);
  match.setSimilar(.17);
  check(match.accept(-20,6,-10)==null);
  match.setSimilar(.4);
  check("hey_muse_ja".equals(match.accept(-20,6,-10)));
  match.setMuse(.5);
  check(match.accept(20,6,-10)==null);
  match.setSimilar(.65);
  check("hey_muse_ja".equals(match.accept(10,6,-10)));
  match.setCharacter(.275);
  check("hey_name".equals(match.accept(-20,1,-10)) && match.accept(-20,6,-10)==null);
  match.setCharacter(1);
  match.setKohaku(.36);
  check("kohaku".equals(match.accept(-20,1,2)) && match.accept(-20,1,-2)==null);
  match.setKohaku(.92);
  check(match.accept(-20,6,6.05)==null);
  match.setKohaku(.53);
  check("kohaku".equals(match.accept(-20,6,6.5)));
  match.setKohaku(.13);
  check("kohaku".equals(match.accept(-20,6,-10)));
  check("".equals(wake.reading(" ")));
  check("アオイ".equals(wake.reading(" アオイ ")));
  reject(()->wake.reading("ア".repeat(33)));
  reject(()->wake.reading("a\nb"));
  check(names.containsAll(List.of("media.control","media.status","chat.list","chat.switch","chat.create")));
  check(!tools.allowed("sound.play",false,false,true));
  check(tools.allowed("sound.play",true,false,false));
  check(tools.allowed("sound.play",false,true,false));
  ChatBook book = new ChatBook(null,"legacy",3);
  check(book.label("legacy").equals("会話 3"));
  book.add("仕事","abc");
  book.add("趣味","xyz");
  ChatBook saved = new ChatBook(book.encode(), "abc",4);
  check(saved.names().equals(List.of("メイン","会話 3","仕事","趣味")));
  check(saved.id("趣味").equals("xyz") && saved.id("メイン")==null);
  for(String invalid:List.of(" ","メイン","仕事","趣味 ", "x".repeat(33),"a\nb")){
   try{saved.validate(invalid);throw new AssertionError();}catch(Exception expected){check(expected instanceof CommandFailure);}
  }
  try{saved.id("missing");throw new AssertionError();}catch(Exception expected){check(expected instanceof CommandFailure);}
  check(names.contains("kohaku.avatar")&&names.contains("display.card"));
  check(!names.contains("kohaku.timer")&&!names.contains("kohaku.shopping")&&!names.contains("kohaku.agenda"));
  check(!tools.allowed("camera",true,true,true));
  check(!tools.allowed("timer",true,true,true));
  check(!tools.allowed("shopping",true,true,true));
  check(!tools.allowed("agenda",true,true,true));
  check(!tools.allowed("switch",true,true,true));
  check(!tools.allowed("arbitrary",true,true,true));

  // Verify AI-driven Live2D avatar validation
  KohakuSkills.AvatarCommand av=tools.parseAvatar(new JSONObject()
   .put("expression","smile").put("gesture","cheer").put("next_gesture","wink").put("intensity",0.85));
  check("smile".equals(av.getExpression())&&"cheer".equals(av.getGesture())&&"wink".equals(av.getNextGesture()));
  KohakuSkills.AvatarCommand av2=tools.parseAvatar(new JSONObject()
   .put("expression","thinking").put("gesture","tilt").put("next_gesture","none"));
  check(av2.getNextGesture()==null&&Math.abs(av2.getIntensity()-1.0f)<0.001f);
  reject(()->tools.parseAvatar(new JSONObject().put("expression","invalid").put("gesture","nod")));
  reject(()->tools.parseAvatar(new JSONObject().put("expression","smile").put("gesture","invalid")));
  reject(()->tools.parseAvatar(new JSONObject().put("expression","smile").put("gesture","nod").put("next_gesture","bad")));
  reject(()->tools.parseAvatar(new JSONObject().put("expression","smile").put("gesture","nod").put("intensity",0.1)));
  reject(()->tools.parseAvatar(new JSONObject().put("expression","smile").put("gesture","nod").put("intensity",1.5)));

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
  System.out.println("Muse SDK: "+names.size()+" app commands, PC setup, sound permissions, named chat persistence (incl. kohaku.avatar & display.card), permissions, avatar validation, audio/image and delivery checks passed.");
 }
}
