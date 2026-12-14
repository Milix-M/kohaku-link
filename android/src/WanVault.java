package jp.kohaku.roomlink;

import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

// Keep the saved bearer out of WebView storage. Bind the URL to the ciphertext.
final class WanVault {
 static final String NAME="KohakuLinkWAN1";
 static KeyStore store()throws Exception{
  KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);return ks;
 }
 static boolean save(SharedPreferences prefs,LinkClient client)throws Exception{
  KeyStore ks=store();
  SecretKey key=(SecretKey)ks.getKey(NAME,null);
  if(key==null){
   KeyGenerator gen=KeyGenerator.getInstance("AES","AndroidKeyStore");
   gen.init(new KeyGenParameterSpec.Builder(NAME,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
     .setKeySize(256).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
   key=gen.generateKey();
  }
  Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.ENCRYPT_MODE,key);
  cipher.updateAAD(client.ip.getBytes(StandardCharsets.UTF_8));
  byte[] box=cipher.doFinal(client.auth.substring(7).getBytes(StandardCharsets.UTF_8));
  return prefs.edit().putString("wanHost",client.ip)
   .putString("wanIV",Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP))
   .putString("wanBox",Base64.encodeToString(box,Base64.NO_WRAP)).commit();
 }
 static LinkClient restore(SharedPreferences prefs,String id)throws Exception{
  String host=prefs.getString("wanHost","");
  Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.DECRYPT_MODE,store().getKey(NAME,null),new GCMParameterSpec(128,Base64.decode(prefs.getString("wanIV",""),Base64.NO_WRAP)));
  cipher.updateAAD(host.getBytes(StandardCharsets.UTF_8));
  byte[] data=cipher.doFinal(Base64.decode(prefs.getString("wanBox",""),Base64.NO_WRAP));
  return new LinkClient(host,new String(data,StandardCharsets.UTF_8),id);
 }
 static boolean clear(SharedPreferences prefs)throws Exception{
  store().deleteEntry(NAME);
  return prefs.edit().remove("wanHost").remove("wanIV").remove("wanBox").commit();
 }
}
