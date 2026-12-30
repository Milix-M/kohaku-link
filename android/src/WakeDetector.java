package jp.kohaku.roomlink;

import android.content.Context;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Arrays;
import org.json.JSONArray;

// Java port of wake.js for the foreground service. Keeps no recording beyond a
// candidate utterance. Feature extraction and the CNN only run after silence.
final class WakeDetector {
 static final int FRAME=320;
 static WakeDetector load(Context c)throws Exception{
  ByteArrayOutputStream bytes=new ByteArrayOutputStream();
  try(InputStream in=c.getAssets().open("wake-model.json")){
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
 private static final int N=512, B=26, D=13;
 private final double[] hann=new double[400],cos=new double[N],sin=new double[N];
 private final double[][] dct=new double[D][B],bias;
 private final int[] bins=new int[B+2];
 private final float[][] weights;
 private final double[] x=new double[N],y=new double[N],band=new double[B];
 private final short[][] ring=new short[146][FRAME];
 private int pos,used,loud,quiet,count;
 private boolean active,tooLong;
 private double base=.002;

 WakeDetector(double[][] bias,float[][] weights){
  this.bias=bias;this.weights=weights;
  for(int i=0;i<400;i++)hann[i]=.5-.5*Math.cos(i*2*Math.PI/399);
  for(int i=0;i<N;i++){cos[i]=Math.cos(i*2*Math.PI/N);sin[i]=Math.sin(i*2*Math.PI/N);}
  for(int i=0;i<B+2;i++)bins[i]=(int)Math.round((800*Math.pow(7800./800,(double)i/(B+1))-700)*N/16000);
  for(int i=0;i<D;i++)for(int j=0;j<B;j++)dct[i][j]=Math.cos(Math.PI*(i+1)*(j+.5)/B);
 }
 void reset(){
  base=.002;used=loud=quiet=count=pos=0;active=tooLong=false;
  for(short[] frame:ring)Arrays.fill(frame,(short)0);
 }
 double feed(short[] frame){
  double power=0;
  for(short v:frame){double sample=v/32768.;power+=sample*sample;}
  double level=Math.sqrt(power/FRAME);
  boolean above=level>Math.max(active?.004:.007,base*(active?1.95:3.15));
  if(!active&&!above)base+=(Math.min(.04,level)-base)*.044;
  System.arraycopy(frame,0,ring[pos],0,FRAME);
  pos=(pos+1)%ring.length;
  used++;
  if(!active){
   used=Math.min(12,used);
   count=above?count+1:Math.max(0,count-1);
   if(count>=3){active=true;loud=count;}
  }else{
   if(above)loud++;
   quiet=above?0:quiet+1;
   if(used>145){used--;tooLong=true;}
   if(quiet>=(loud<=22?32:22)){
    double result=Double.NEGATIVE_INFINITY;
    if(loud>=7&&!tooLong){
     int frames=used-Math.max(0,quiet-6);
     float[] a=new float[frames*FRAME];
     for(int i=0;i<frames;i++){
      short[] row=ring[(pos+ring.length-used+i)%ring.length];
      for(int j=0;j<FRAME;j++)a[i*FRAME+j]=row[j]/32768f;
     }
     result=score(a);
    }
    used=loud=quiet=count=0;active=tooLong=false;
    return result;
   }
  }
  return Double.NEGATIVE_INFINITY;
 }
 private double[] feature(float[] a,int offset){
  Arrays.fill(x,0);Arrays.fill(y,0);
  for(int i=0,j=0;i<N;i++){
   if(i<400)x[j]=hann[i]*(a[offset+i]-.965*(offset+i==0?0:a[offset+i-1]));
   int k=N>>1;while((j&k)!=0){j^=k;k>>=1;}j|=k;
  }
  for(int n=1;n<N;n*=2)for(int i=0;i<N;i+=2*n)for(int j=i;j<i+n;j++){
   int p=(j-i)*N/(2*n);
   double u=cos[p]*x[j+n]+sin[p]*y[j+n],v=cos[p]*y[j+n]-sin[p]*x[j+n];
   x[j+n]=x[j]-u;y[j+n]=y[j]-v;x[j]+=u;y[j]+=v;
  }
  for(int i=0;i<N/2;i++)x[i]=x[i]*x[i]+y[i]*y[i];
  double max=0;
  for(int b=0;b<B;b++){
   double e=0;
   for(int k=bins[b];k<bins[b+2];k++)
    e+=x[k]*Math.min((double)(k-bins[b])/(bins[b+1]-bins[b]),(double)(bins[b+2]-k)/(bins[b+2]-bins[b+1]));
   band[b]=e;max=Math.max(max,e);
  }
  double floor=1e-8+max*.00015;
  for(int b=0;b<B;b++)band[b]=Math.log(floor+band[b]);
  double[] row=new double[D+1];
  for(int i=0;i<D;i++)for(int j=0;j<B;j++)row[i]+=dct[i][j]*band[j];
  return row;
 }
 private double score(float[] a){
  int n=(a.length-400)/240+1;
  if(n<29)return Double.NEGATIVE_INFINITY;
  double[] rms=new double[n];double peak=0;
  for(int t=0;t<n;t++){
   double sum=0;
   for(int i=0;i<400;i++){double sample=a[t*240+i];sum+=sample*sample;}
   rms[t]=Math.sqrt(sum/400);peak=Math.max(peak,rms[t]);
  }
  if(peak<.008)return Double.NEGATIVE_INFINITY;
  double threshold=Math.max(.001,peak*.055);
  int lo=0,hi=n-1;
  while(lo<n&&rms[lo]<threshold)lo++;
  while(hi>=0&&rms[hi]<threshold)hi--;
  lo=Math.max(0,lo-2);hi=Math.min(n,hi+4);
  n=hi-lo;
  if(n<29||n>150)return Double.NEGATIVE_INFINITY;
  double[][] rows=new double[n][];
  double[] avg=new double[D];
  for(int i=0;i<n;i++){
   rows[i]=feature(a,(i+lo)*240);
   for(int j=0;j<D;j++)avg[j]+=rows[i][j];
  }
  for(int i=0;i<n;i++){
   double[] r=rows[i];double sum=0;
   for(int j=0;j<D;j++){
    r[j]=(r[j]-avg[j]/n*.78)*(j==0?.47:j<2?.78:1);sum+=r[j]*r[j];
   }
   double norm=Math.sqrt(sum)+.001;
   for(int j=0;j<D;j++)r[j]/=norm;
   r[D]=Math.max(-1,Math.log(rms[lo+i]/peak+1e-6)/4);
  }
  double[][] frames=new double[n][14];
  for(int i=0;i<n;i++)for(int j=0;j<14;j++)
   frames[i][j]=Math.round(1000*(rows[i][j]*.5+rows[Math.max(i-1,0)][j]*.25+rows[Math.min(i+1,n-1)][j]*.25))/1000.;
  float[] input=new float[72*14];
  for(int i=0;i<72;i++){
   double t=i*(n-1)/71.;int j=Math.min((int)t,n-2);
   for(int k=0;k<14;k++)input[14*i+k]=(float)(frames[j][k]+(frames[j+1][k]-frames[j][k])*(t-j));
  }
  float[] last=conv(conv(conv(input,14,0,5,2),24,1,5,3),32,2,3,3);
  double sum=bias[3][0];
  for(int i=0;i<last.length;i++)sum+=(double)last[i]*weights[3][i];
  return sum;
 }
 private float[] conv(float[] input,int width,int layer,int kernel,int pool){
  int steps=input.length/width,channels=bias[layer].length,stride=width*kernel,pad=width*(kernel>>1);
  float[] output=new float[steps/pool*channels];
  for(int i=0;i<steps;i++){
   int start=i*width-pad,lo=Math.max(0,-start),hi=Math.min(stride,input.length-start),offset=i/pool*channels;
   for(int j=0;j<channels;j++){
    double v=bias[layer][j];int base=j*stride;
    for(int k=lo;k<hi;k++)v+=(double)input[start+k]*weights[layer][base+k];
    if(v>output[offset+j])output[offset+j]=(float)v;
   }
  }
  return output;
 }
}
