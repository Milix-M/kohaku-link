"""Build the optional Japanese Hey Muse classifier using local 16kHz mono PCM WAV fixtures.
Run with python train_muse.py positive-dir negative-dir out.json. Requires numpy, torch.
Training recordings are never shipped. Use multiple voices, rates and hard negatives.
"""
import sys, json, base64, wave
from pathlib import Path
import numpy as np
import torch
from torch import nn

torch.set_num_threads(4)
torch.manual_seed(57)
rng = np.random.default_rng(57)
window = np.hanning(400)
bins = np.rint((800 * (7800/800)**(np.arange(28)/27)-700)*512/16000)
tri = np.zeros((257,26))
for i in range(26):
    l,m,r = bins[i:i+3]
    k = np.arange(257)
    tri[:,i] = np.maximum(0,np.minimum((k-l)/(m-l),(r-k)/(r-m)))
dct = np.cos(np.pi*(np.arange(26)[:,None]+.5)*np.arange(1,14)/26)

def features(a):
    # Match the streaming candidate's trimmed MFCC, relative energy and interpolation.
    def frames(x):
        return np.lib.stride_tricks.sliding_window_view(x,400)[::240]
    rms = np.sqrt((frames(a)**2).mean(1))
    loud = np.where(rms > max(.001,.055*rms.max()))[0]
    if not len(loud): return
    t = slice(max(0,loud[0]-2),loud[-1]+4)
    if not 29 <= len(rms[t]) <= 150: return
    x = frames(a-.965*np.r_[0,a[:-1]])[t]
    e = abs(np.fft.rfft(window*x,512))**2 @ tri
    f = np.log(1e-8+e+.00015*e.max(1,keepdims=True)) @ dct
    f -= .78*f.mean(0)
    f[:,:2] *= [.47,.78]
    f /= .001+np.linalg.norm(f,axis=1,keepdims=True)
    f = np.c_[f,np.maximum(-1,np.log(rms[t]/rms.max()+1e-6)/4)]
    b = np.pad(f,((1,1),(0,0)),mode='edge')
    f = np.round(.25*(b[2:]+b[:-2])+.5*f,3)
    p = np.linspace(0,len(f)-1,72)
    i = np.minimum(p.astype(int),len(f)-2)
    return f[i]+(f[i+1]-f[i])*(p-i)[:,None]

def load(file):
    with wave.open(str(file),'rb') as w:
        assert (w.getframerate(),w.getsampwidth(),w.getnchannels())==(16000,2,1)
        return np.frombuffer(w.readframes(w.getnframes()),'<i2')/32768.

def augment(x):
    a = np.interp(np.arange(0,len(x),rng.uniform(.81,1.2)),np.arange(len(x)),x)
    a = np.pad(a,(rng.integers(1300,3000),2200)) * rng.uniform(.28,1.5)
    a += rng.uniform(-.5,.8)*np.r_[0,a[:-1]]
    d = rng.integers(80,1500)
    a[d:] += rng.uniform(-.35,.35)*a[:-d]
    a += (a.std() * 10**rng.uniform(-5,-1))*rng.standard_normal(len(a))
    return np.clip(a,-1,1)

data,labels=[],[]
for label,folder in enumerate([sys.argv[2],sys.argv[1]]):
    for file in sorted(Path(folder).glob('*.wav')):
        x = load(file)
        for i in range(28 if label else 8):
            if i%4 == 0:
                clean = np.interp(np.arange(0,len(x),rng.uniform(.91,1.09)),np.arange(len(x)),x)
                f = features(np.pad(clean,(rng.integers(1200,2400),2000)))
            else:
                f = features(augment(x))
            if f is not None:
                data.append(f.T)
                labels.append(label)
x = torch.tensor(np.array(data),dtype=torch.float32)
y = torch.tensor(labels,dtype=torch.float32)
net = nn.Sequential(nn.Conv1d(14,24,5,padding=2),nn.ReLU(),nn.MaxPool1d(2),
    nn.Conv1d(24,32,5,padding=2),nn.ReLU(),nn.MaxPool1d(3),
    nn.Conv1d(32,32,3,padding=1),nn.ReLU(),nn.MaxPool1d(3),
    nn.Flatten(),nn.Dropout(.25),nn.Linear(128,1))
opt = torch.optim.AdamW(net.parameters(),lr=.002)
for epoch in range(20):
    for idx in torch.randperm(len(y)).split(128):
        loss = nn.functional.binary_cross_entropy_with_logits(net(x[idx]).flatten(),y[idx])
        opt.zero_grad()
        loss.backward()
        opt.step()
    if epoch%5==4: print(epoch,float(loss.detach()),flush=True)
out=[]
for layer in (net[0],net[3],net[6],net[-1]):
    weight = layer.weight.detach().numpy()
    weight = weight.reshape(len(weight),32,4) if weight.ndim==2 else weight
    scale = float(abs(weight).max()/127)
    packed = np.rint(weight.transpose(0,2,1)/scale).astype('i1')
    out.append([scale,layer.bias.tolist(),base64.b64encode(packed.tobytes()).decode()])
Path(sys.argv[3]).write_text(json.dumps(out,separators=(',',':')))
