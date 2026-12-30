package jp.kohaku.roomlink;

import android.content.res.AssetManager;
import android.util.Log;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;

/** Direct JNI wrapper for ARMv7 NEON chibi-asr, chibi-yomi, and chibi-tts. */
public final class LocalSpeech {
 private static final boolean AVAILABLE = load();

 private static boolean load() {
  try {
   System.loadLibrary("kohaku_asr");
   return true;
  } catch (UnsatisfiedLinkError | SecurityException e) {
   Log.w("KohakuSpeech", "Native speech library unavailable: " + e.getClass().getSimpleName());
   return false;
  }
 }

 public static boolean isAvailable() {
  return AVAILABLE;
 }

 private static native byte[] recognize(AssetManager assets, byte[] pcmLittleEndian);
 private static native boolean warmTts(AssetManager assets);
 private static native short[] synthesize(AssetManager assets, byte[] utf8Nfkc, int voiceIndex);

 public static boolean warm(AssetManager assets) {
  if (!AVAILABLE || assets == null) return false;
  try {
   return warmTts(assets);
  } catch (Throwable t) {
   Log.w("KohakuSpeech", "warmTts failed: " + t.getClass().getSimpleName());
   return false;
  }
 }

 public static short[] speak(AssetManager assets, String text, int voiceIndex) {
  if (!AVAILABLE || assets == null || text == null) return null;
  String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim();
  if (normalized.isEmpty()) return null;
  byte[] utf8 = normalized.getBytes(StandardCharsets.UTF_8);
  if (utf8.length == 0 || utf8.length > 2048) return null;
  try {
   long t0 = android.os.SystemClock.elapsedRealtime();
   short[] pcm = synthesize(assets, utf8, voiceIndex);
   long ms = android.os.SystemClock.elapsedRealtime() - t0;
   Log.i("KohakuSpeech", "tts chars=" + normalized.length() + " samples=" + (pcm == null ? 0 : pcm.length) + " ms=" + ms);
   return pcm;
  } catch (Throwable t) {
   Log.w("KohakuSpeech", "synthesize failed: " + t.getClass().getSimpleName());
   return null;
  }
 }

 public static String transcribe(AssetManager assets, short[] pcm16k) {
  if (!AVAILABLE || assets == null || pcm16k == null || pcm16k.length == 0) return null;
  int len = Math.min(pcm16k.length, 16000 * 8);
  byte[] le = new byte[len * 2];
  for (int i = 0; i < len; i++) {
   short s = pcm16k[i];
   le[i * 2] = (byte) (s & 0xFF);
   le[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
  }
  try {
   byte[] out = recognize(assets, le);
   return out == null ? null : new String(out, StandardCharsets.UTF_8).trim();
  } catch (Throwable t) {
   Log.w("KohakuSpeech", "recognize failed: " + t.getClass().getSimpleName());
   return null;
  }
 }
}
