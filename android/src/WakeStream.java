package jp.kohaku.roomlink;

import android.content.Context;

/** Java service bridge, built before the Kotlin SDK adapter. */
interface WakeStream extends AutoCloseable {
 static WakeStream open(Context context) throws Exception {
  return (WakeStream)Class.forName("jp.kohaku.roomlink.MultiWake").getConstructor(Context.class).newInstance(context);
 }
 double feed(short[] frame, double threshold);
 void reset();
 void close();
}
