package jp.kohaku.roomlink;

import android.content.Context;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.json.JSONArray;

final class WakeModels {
 static WakeDetector load(Context c)throws Exception{
  return load(c,"wake-model.json");
 }
 static WakeDetector load(Context c,String file)throws Exception{
  ByteArrayOutputStream bytes=new ByteArrayOutputStream();
  try(InputStream in=c.getAssets().open(file)){
   byte[] buf=new byte[4096];
   for(int n;(n=in.read(buf))>0;)bytes.write(buf,0,n);
  }
  JSONArray layers=new JSONArray(bytes.toString("UTF-8"));
  float[][] w=new float[4][];
  double[][] b=new double[4][];
  for(int i=0;i<4;i++){
   JSONArray layer=layers.getJSONArray(i),bias=layer.getJSONArray(1);
   byte[] packed=Base64.decode(layer.getString(2),Base64.DEFAULT);
   double scale=layer.getDouble(0);
   w[i]=new float[packed.length];b[i]=new double[bias.length()];
   for(int j=0;j<w[i].length;j++)w[i][j]=(float)(packed[j]*scale);
   for(int j=0;j<b[i].length;j++)b[i][j]=bias.getDouble(j);
  }
  return new WakeDetector(b,w);
 }
}
