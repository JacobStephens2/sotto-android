"""positive control: plant known faults in a clean WAV and see that score.py finds them"""
import json,hashlib,numpy as np,soundfile as sf,os,score
src='wav/kokoro-int8/d2.wav'; a,sr=sf.read(src,dtype='float32'); w=score.transcript(src,'parakeet')['words']
t=lambda k:int(w[k][1]*sr)-int(.04*sr)
n=len(a); a=a*np.linspace(1,.6,n)                         # fades by 4.4 dB
p=[a[:t(200)],a[t(206):t(500)],a[t(490):t(700)],np.zeros(int(2.6*sr),np.float32),a[t(700):t(900)],a[t(300):t(303)],a[t(900):]]
os.makedirs('wav/planted',exist_ok=True); sf.write('wav/planted/d2.wav',np.concatenate(p).astype(np.float32),sr)
print('cut 6 words:',[x[0] for x in w[200:206]],'| said again 10:',[x[0] for x in w[490:500]],'| 2.6 s silence | 3 stray words:',[x[0] for x in w[300:303]])
