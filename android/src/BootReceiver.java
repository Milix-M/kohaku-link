package jp.kohaku.roomlink;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Start the activity first. A microphone service must start from a visible activity. */
public final class BootReceiver extends BroadcastReceiver {
 @Override public void onReceive(Context context,Intent intent){
  if(!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()))return;
  SharedPreferences prefs=WakeService.prefs(context);
  if(!prefs.getBoolean("wakeBoot",true))return;
  if(!prefs.getBoolean("standalone",false)&&!prefs.getBoolean("wakeInRoom",false))return;
  if(!WakeService.open(context))WakeService.bootNotification(context);
 }
}
