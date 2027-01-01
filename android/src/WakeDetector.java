package jp.kohaku.roomlink;

import java.util.Arrays;

// Java port of wake.js for the foreground service. Keeps no recording beyond a
// candidate utterance. Feature extraction and the CNN only run after silence.
final class WakeDetector {
 static final int FRAME=320;
 static final int MAX_SILENCE_FRAMES=42;
 private static final int N=512, B=26, D=13;
 private final double[] hann=new double[400],cos=new double[N],sin=new double[N];
 private final double[][] dct=new double[D][B],bias;
 private final int[] bins=new int[B+2];
 private final float[][] weights;
 private final double[] x=new double[N],y=new double[N],band=new double[B];
 private final short[][] ring=new short[146][FRAME];
 private int pos,used,loud,quiet,count;
 private boolean active,tooLong;
 private double base=.002,blockMin=1;
 private int blockFrames;

 WakeDetector(double[][] bias,float[][] weights){
  this.bias=bias;this.weights=weights;
  for(int i=0;i<400;i++)hann[i]=.5-.5*Math.cos(i*2*Math.PI/399);
  for(int i=0;i<N;i++){cos[i]=Math.cos(i*2*Math.PI/N);sin[i]=Math.sin(i*2*Math.PI/N);}
  for(int i=0;i<B+2;i++)bins[i]=(int)Math.round((800*Math.pow(7800./800,(double)i/(B+1))-700)*N/16000);
  for(int i=0;i<D;i++)for(int j=0;j<B;j++)dct[i][j]=Math.cos(Math.PI*(i+1)*(j+.5)/B);
 }
 void reset(){
  candidate=null;
  base=.002;blockMin=1;blockFrames=0;used=loud=quiet=count=pos=0;active=tooLong=false;
  for(short[] frame:ring)Arrays.fill(frame,(short)0);
 }
 double feed(short[] frame){
  double power=0;
  for(short v:frame){double sample=v/32768.;power+=sample*sample;}
  double level=Math.sqrt(power/FRAME);
  // A constant fan louder than the start gate must not keep a segment open forever.
  // Only learn from a sustained minimum after a segment is too long to be a wake.
  if(tooLong){
   blockMin=Math.min(blockMin,level);
   if(++blockFrames>=25){
    base=Math.max(base,Math.min(.04,blockMin));
    blockFrames=0;blockMin=1;
   }
  }
  boolean above=level>Math.max(active?.0015:.0025,base*(active?1.95:3.15));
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
   // A short "Hey" or "nee" can precede the name by more than 640 ms.
   // Bound the voiced time and total span (including pre-roll) so a complete
   // phrase still finishes after the normal 440 or 640 ms of silence.
   boolean prefix=loud<=18 && used-quiet<=33;
   int endFrames=prefix ? MAX_SILENCE_FRAMES : (loud<=22 ? 32 : 22);
   if(quiet>=endFrames){
    double result=Double.NEGATIVE_INFINITY;
    candidate=null;
    if(loud>=7&&!tooLong){
     int frames=used-Math.max(0,quiet-6);
     float[] a=new float[frames*FRAME];
     for(int i=0;i<frames;i++){
      short[] row=ring[(pos+ring.length-used+i)%ring.length];
      for(int j=0;j<FRAME;j++)a[i*FRAME+j]=row[j]/32768f;
     }
     condition(a,base);
     result=score(a);
     if(candidate!=null && onCandidate!=null)onCandidate.accept(a);
    }
    blockFrames=0;blockMin=1;used=loud=quiet=count=0;active=tooLong=false;
    return result;
   }
  }
  return Double.NEGATIVE_INFINITY;
 }
 // Normalize only completed candidates, after the speech gate. Keep the same
 // waveform for both the acoustic models and the local transcription pass.
 private static void condition(float[] a,double noise){
  float peak=0;
  for(float v:a)peak=Math.max(peak,Math.abs(v));
  if(peak==0)return;
  double gain=Math.min(24,Math.max(1,.25/peak));
  if(gain==1)return;
  suppressFloor(a,noise,gain);
 }
 // Match the same reference with a modest noise floor in addition to clean speech.
 // This runs only while building synthetic templates, never on microphone input.
 float[] noiseReference(float[] clean){
  java.util.Random random=new java.util.Random(59);
  double energy=0;
  for(float v:clean)energy+=v*v;
  double noise=.18*Math.sqrt(energy/clean.length);
  float[] a=clean.clone();
  for(int i=0;i<a.length;i++)a[i]+=random.nextGaussian()*noise;
  suppressFloor(a,noise,1);
  return features(a);
 }
 private static void suppressFloor(float[] a,double noise,double gain){
  for(int i=0;i<a.length;i+=FRAME){
   int end=Math.min(i+FRAME,a.length);
   double p=0;
   for(int j=i;j<end;j++)p+=a[j]*a[j];
   double factor=gain;
   if(noise>=.0001)factor*=Math.max(0,1-1.25*noise*noise*(end-i)/Math.max(p,1e-12));
   for(int j=i;j<end;j++)a[j]*=factor;
  }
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
 java.util.function.Consumer<float[]> onCandidate;
 float[] candidate;
 float[] features(float[] a){
  int n=(a.length-400)/240+1;
  if(n<29)return null;
  double[] rms=new double[n];double peak=0;
  for(int t=0;t<n;t++){
   double sum=0;
   for(int i=0;i<400;i++){double sample=a[t*240+i];sum+=sample*sample;}
   rms[t]=Math.sqrt(sum/400);peak=Math.max(peak,rms[t]);
  }
  if(peak<.008)return null;
  double threshold=Math.max(.001,peak*.055);
  int lo=0,hi=n-1;
  while(lo<n&&rms[lo]<threshold)lo++;
  while(hi>=0&&rms[hi]<threshold)hi--;
  lo=Math.max(0,lo-2);hi=Math.min(n,hi+4);
  n=hi-lo;
  if(n<29||n>150)return null;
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
  return input;
 }
 private double score(float[] a){
  float[] input=features(a);
  if(input==null)return Double.NEGATIVE_INFINITY;
  candidate=input;
  return classify(input);
 }
 double classify(float[] input){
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
