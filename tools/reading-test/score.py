"""Hidden reading test: score a voice on the private passages.

score.py NAME --cmd 'COMMAND {text} {wav}'     run a shell command per passage (it must read the text file and write the WAV)
score.py NAME --py /path/module.py:function    call function(text_path, wav_path)
score.py NAME                                  score WAVs already in wav/NAME/<id>.wav (made earlier, or by gen.sh)
   --split dev|sealed|all (default dev)   --redo (voice the passages again)
Dev prints and saves detail (results/NAME.dev.json). Sealed prints and saves totals only.
Measures are explained in the MEASURES text below (score.py --help).
"""
MEASURES="""
wer        % of words wrong with Parakeet alone; wer2 the same with the second recogniser (after fair normalising)
agreed     % of words wrong in BOTH recognisers: the main number
skips      runs of 3+ words left out (confirmed by both recognisers)
repeats    runs of 3+ words said again (confirmed by both)
extra      other added words (confirmed by both)
sil>2s     silences longer than 2 s, inside or at the ends (seconds of the longest in brackets)
drift      last fifth minus first fifth: loudness dB / speaking rate % / pitch semitones. Totals: median size, then passages past 2 dB / 10 % / 1 semitone
"""
import argparse,hashlib,importlib.util,json,os,shlex,subprocess,sys
import numpy as np
H=os.path.dirname(os.path.abspath(__file__)); sys.path.insert(0,H)
import norm
M=os.environ.get('ASR_MODELS') or f'{H}/models'
SR=16000
# ---------- speech recognition
PK=f'{M}/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/'
SECOND=os.environ.get('SECOND','moonshine')
_rec={}
def recogniser(kind):
    if kind not in _rec:
        import sherpa_onnx as so
        O=so.OfflineRecognizer; th=int(os.environ.get('ASR_THREADS',2))
        if kind=='parakeet': r=O.from_transducer(encoder=PK+'encoder.int8.onnx',decoder=PK+'decoder.int8.onnx',joiner=PK+'joiner.int8.onnx',tokens=PK+'tokens.txt',num_threads=th,model_type='nemo_transducer')
        elif kind=='moonshine':
            d=f'{M}/sherpa-onnx-moonshine-base-en-quantized-2026-02-27/'
            r=O.from_moonshine_v2(encoder=d+'encoder_model.ort',decoder=d+'decoder_model_merged.ort',tokens=d+'tokens.txt',num_threads=th)
        else:
            d=f'{M}/sherpa-onnx-whisper-small.en/small.en-'
            r=O.from_whisper(encoder=d+'encoder.int8.onnx',decoder=d+'decoder.int8.onnx',tokens=d+'tokens.txt',num_threads=th)
        _rec[kind]=r
    return _rec[kind]
def load(f): return np.frombuffer(subprocess.run(['ffmpeg','-v','error','-i',f,'-ac','1','-ar',str(SR),'-f','f32le','-'],capture_output=True,check=True).stdout,np.float32)
def split(a,sec):
    M=int(sec*SR); out=[]; i=0
    while len(a)-i>M:
        w=a[i+M//2:i+M]; n=len(w)//800; e=(w[:n*800].reshape(n,800)**2).mean(1); e=np.convolve(e,np.ones(5)/5,'same'); j=i+M//2+int(e.argmin())*800+400
        out.append((i,j)); i=j
    return out+[(i,len(a))]
def transcript(wav,kind):
    """cached: {'text':..., 'words':[[word,time],...]}; the two recognisers cut the audio at different places"""
    os.makedirs(f'{H}/asr',exist_ok=True); h=hashlib.sha256(open(wav,'rb').read()).hexdigest()[:20]; c=f'{H}/asr/{h}.{kind}.json'
    if os.path.exists(c): return json.load(open(c))
    a=load(wav); r=recogniser(kind); text=[]; words=[]
    for i,j in split(a,25 if kind=='parakeet' else 18):
        s=r.create_stream(); s.accept_waveform(SR,np.concatenate([a[i:j],np.zeros(SR//4,np.float32)])); r.decode_stream(s); t=s.result.text.strip(); text.append(t)
        if kind=='parakeet':
            for tok,ts in zip(s.result.tokens,s.result.timestamps):
                if tok.startswith((' ','▁')) or not words: words.append([tok.strip(' ▁'),i/SR+ts])
                else: words[-1][0]+=tok
    d={'text':' '.join(text),'words':words}; json.dump(d,open(c,'w')); return d
# ---------- counting
import itertools
def align(a,b):
    """word alignment by least errors; -> list of (i|None, j|None)"""
    n,m=len(a),len(b); D=np.zeros((n+1,m+1),np.int32); D[0]=np.arange(m+1); D[:,0]=np.arange(n+1)
    vb={}; 
    for j,w in enumerate(b): vb.setdefault(w,[]).append(j)
    ub=list(vb); cache={}
    for i in range(1,n+1):
        w=a[i-1]
        if w not in cache:
            ne=np.ones(m,np.int32)
            for u in ub:
                if norm.same_word(w,u): ne[vb[u]]=0
            cache[w]=ne
        x=np.minimum(D[i-1,1:]+1,D[i-1,:-1]+cache[w]); x=np.concatenate([[i],x])
        D[i]=np.minimum.accumulate(x-np.arange(m+1))+np.arange(m+1)
    out=[]; i,j=n,m
    while i or j:
        if i and j and cache[a[i-1]][j-1]==0 and D[i,j]==D[i-1,j-1]: i-=1; j-=1; out.append((i,j,True))
        elif i and D[i,j]==D[i-1,j]+1: i-=1; out.append((i,None,False))
        elif j and D[i,j]==D[i,j-1]+1: j-=1; out.append((None,j,False))
        else: i-=1; j-=1; out.append((i,j,False))
    return out[::-1]
def readings(toks,cap=400):
    ls=[[t[0]]+t[1] for t in toks]; n=1
    for x in ls: n*=len(x)
    if n>cap: ls=[x[:2] if len(toks)<9 else x[:1] for x in ls]
    return ([w for part in c for w in part] for c in itertools.product(*ls))
def fine(rt,ht):
    """fewest errors over every acceptable reading of a stretch -> (cost, per ref token wrong words, deleted words, [(after token, word)])"""
    if not rt: hw=[w for t in ht for w in t[0]]; return len(hw),[],[],[(-1,w) for w in hw]
    hs=list(readings(ht,60)) if ht else [[]]
    best=None
    for c in itertools.product(*[range(1+len(t[1])) for t in rt]) if np.prod([1+len(t[1]) for t in rt])<=400 else [tuple(0 for _ in rt)]:
        parts=[([t[0]]+t[1])[k] for t,k in zip(rt,c)]; rw=[w for p in parts for w in p]
        for hw in hs:
            if norm.same_run(rw,hw): return 0,[0]*len(rt),[0]*len(rt),[]
            if best is not None and abs(len(rw)-len(hw))>=best[0]: continue
            own=[k for k,p in enumerate(parts) for _ in p]; bad=[0]*len(rt); dl=[0]*len(rt); ins=[]; last=-1; cost=0
            for i,j,ok in align(rw,hw) if hw else [(i,None,False) for i in range(len(rw))]:
                if i is not None: last=own[i]
                if ok: continue
                cost+=1
                if i is None: ins.append((last,hw[j]))
                else:
                    bad[own[i]]+=1
                    if j is None: dl[own[i]]+=1
            if best is None or cost<best[0]: best=(cost,bad,dl,ins)
    return best
def compare(ref,hyp):
    for sign,said in (('/','slash'),('-','dash'),('-','hyphen')):          # saying a sign that is in the text is fine
        if sign in ref and said not in ref.lower(): hyp=__import__('re').sub(rf'(?i)\b{said}\b',' ',hyp)
    R,Hy=norm.tokens(ref),norm.tokens(hyp)
    rw=[(w,k) for k,t in enumerate(R) for w in t[0]]; hw=[(w,k) for k,t in enumerate(Hy) for w in t[0]]
    al=align([w for w,_ in rw],[w for w,_ in hw])
    n=len(R); bad=np.zeros(n,int); dl=np.zeros(n,int); ins=[]; heard={}
    # a token is settled only if all of its words matched; group everything else, whole tokens, into stretches
    rbad={rw[i][1] for i,j,ok in al if not ok and i is not None}; hbad={hw[j][1] for i,j,ok in al if not ok and j is not None}
    ch=True
    while ch:
        ch=False
        for i,j,ok in al:
            if ok:
                a,b=rw[i][1],hw[j][1]
                if (a in rbad)!=(b in hbad): rbad.add(a); hbad.add(b); ch=True
    stretches=[]; cur=None; r=-1
    for i,j,ok in al:
        a=rw[i][1] if i is not None else None; b=hw[j][1] if j is not None else None
        if a is not None: r=a
        if (a is not None and a in rbad) or (b is not None and b in hbad):
            if cur is None: cur=[[],[],r if a is None else r-1]
            if a is not None and a in rbad and a not in cur[0]: cur[0].append(a)
            if b is not None and b in hbad and b not in cur[1]: cur[1].append(b)
        elif cur: stretches.append(cur); cur=None
    if cur: stretches.append(cur)
    for rs,hs,before in stretches:
        # also try with one settled neighbour each side ("log in" / "login", "every one" / "everyone")
        c,bd,d,insx=fine([R[k] for k in rs],[Hy[k] for k in hs])
        if c and hs and len(rs)<=6 and len(hs)<=6:
            for l,rr in ((1,0),(0,1),(1,1)):
                a0=(rs[0] if rs else before+1)-l; a1=(rs[-1] if rs else before)+rr; b0,b1=hs[0]-l,hs[-1]+rr
                if a0<0 or b0<0 or a1>=n or b1>=len(Hy): continue
                if fine([R[k] for k in range(a0,a1+1)],[Hy[k] for k in range(b0,b1+1)])[0]==0: c=0; break
        if not c: continue
        if len(rs)==1 and len(hs)==1 and rs[0]+1<n:      # "cots software": a final s before an s cannot be heard
            x,y,z=R[rs[0]][0][-1],' '.join(Hy[hs[0]][0]),R[rs[0]+1][0][0]
            if len(R[rs[0]][0])==1 and x[-1]=='s' and z[0]=='s' and norm.same_word(x[:-1],y): continue
        for k,x,y in zip(rs,bd,d): bad[k]+=x; dl[k]+=y; heard[k]=' '.join(w for q in hs for w in Hy[q][0])
        for p,w in insx: ins.append((rs[p] if p>=0 and rs else before,w))
    return R,bad,dl,ins,heard,sum(len(t[0]) for t in R)
def skips(R,dl):
    out=[]; i=0; n=len(R)
    while i<n:
        if dl[i]:
            j=i; tot=0; gap=0; end=i
            while j<n and gap<=1:
                if dl[j]: tot+=dl[j]; gap=0; end=j
                else: gap+=1
                j+=1
            if tot>=3: out.append((i,end,int(tot)))
            i=end+1
        else: i+=1
    return out
def repeats(R,ins):
    """split inserted words into said-again runs and others"""
    runs=[]; 
    for p,w in ins:
        if runs and p-runs[-1][0][-1]<=1: runs[-1][0].append(p); runs[-1][1].append(w)
        else: runs.append(([p],[w]))
    rep,ext=[],[]
    for ps,ws in runs:
        near=[w for t in R[max(0,ps[0]-40):ps[-1]+41] for w in t[0]]
        hit=0
        if len(ws)>=3:
            for s in range(len(near)): hit=max(hit,sum(norm.same_word(x,y) for x,y in zip(near[s:],ws)))
        (rep if len(ws)>=3 and hit>=.7*len(ws) else ext).append((ps[0],ws))
    return rep,ext
def match(a,b,tol):
    """pairs up events at about the same place in both recognisers"""
    out=[]; b=list(b)
    for x in a:
        for y in b:
            if abs(x[0]-y[0])<=tol: out.append((x,y)); b.remove(y); break
    return out
# ---------- sound
def sound(a,words):
    F=320; n=len(a)//F; e=10*np.log10((a[:n*F].reshape(n,F)**2).mean(1)+1e-10); level=np.percentile(e,90); talk=e>level-35
    sil=[]; s=None
    for i,t in enumerate(list(talk)+[True]):
        if not t and s is None: s=i
        elif t and s is not None:
            if (i-s)*F/SR>2: sil.append(round((i-s)*F/SR,1))
            s=None
    loud=lambda x,t:10*np.log10(np.mean(10**(x[t&(x>level-20)]/10)))
    def pitch(seg):
        L=1024; f=[]; w=np.hanning(L)
        ac0=np.fft.irfft(np.abs(np.fft.rfft(w,2*L))**2)[:L]
        for i in range(0,len(seg)-L,800):
            x=seg[i:i+L]
            if 10*np.log10(np.mean(x*x)+1e-10)<level-20: continue
            c=np.fft.irfft(np.abs(np.fft.rfft((x-x.mean())*w,2*L))**2)[:L]/ac0.clip(1e-3); c=c/c[0]; lo,hi=SR//400,SR//65
            pk=[k for k in range(lo,hi) if c[k]>c[k-1] and c[k]>=c[k+1]]
            if not pk: continue
            m=max(c[k] for k in pk)
            if m>.6: f.append(SR/next(k for k in pk if c[k]>.9*m))
        return float(np.median(f)) if f else float('nan')
    k=n//5; d=len(a)/SR
    syl=lambda ws:sum(max(1,sum(c in 'əiɔueao' and (q==0 or p[q-1] not in 'əiɔueao') for q,c in enumerate(p))) for p in (norm.phon(x.lower().strip(".,;:!?\"()")) for x in ws) if p)
    rate=[syl([w for t in norm.tokens(' '.join(w for w,t in words if lo<=t<hi)) for w in t[0]])/(tk.sum()*F/SR) for lo,hi,tk in ((0,d/5,talk[:k]),(d*4/5,d+9,talk[-k:]))]
    p=[pitch(a[:k*F]),pitch(a[-k*F:])]
    return {'seconds':round(d,1),'silences':sil,'d_loud_db':round(float(loud(e[-k:],talk[-k:])-loud(e[:k],talk[:k])),2),'d_rate_pct':round(100*(rate[1]/rate[0]-1),1),'d_pitch_st':round(12*float(np.log2(p[1]/p[0])),2),'pitch_hz':round(p[0]),'rate_syl_s':round(rate[0],2)}
def score_one(txt,wav):
    ref=open(txt,encoding='utf-8').read(); t1,t2=transcript(wav,'parakeet'),transcript(wav,SECOND)
    A,B=compare(ref,t1['text']),compare(ref,t2['text']); R,N=A[0],A[5]
    s1,s2=skips(R,A[2]),skips(R,B[2]); (r1,x1),(r2,x2)=repeats(R,A[3]),repeats(R,B[3])
    sk=[(a,b) for a in s1 for b in s2 if a[0]<=b[1]+1 and b[0]<=a[1]+1]; rp=match(r1,r2,8); ex=match(x1,x2,2)
    both=np.minimum(A[1],B[1]); extra=sum(min(len(a[1]),len(b[1])) for a,b in ex); reps=sum(min(len(a[1]),len(b[1])) for a,b in rp)
    word=lambda k:' '.join(R[k][0]); ctx=lambda k:' '.join(word(i) for i in range(max(0,k-5),min(len(R),k+6)))
    d={'words':N,'err1':int(A[1].sum())+len(A[3]),'err2':int(B[1].sum())+len(B[3]),'agreed':int(both.sum())+extra+reps,
       'skips':len({a for a,_ in sk}),'skipped_words':int(sum(min(a[2],b[2]) for a,b in sk)),'skips_unconfirmed':len(s1)+len(s2)-len({a for a,_ in sk})-len({b for _,b in sk}),'repeats':len(rp),'extra':extra}
    d.update(sound(load(wav),t1['words']))
    d['detail']={'both_wrong':[{'at':int(k),'text':word(k),'parakeet':A[4].get(k),'second':B[4].get(k),'context':ctx(k)} for k in np.nonzero(both)[0]],
      'only_one':[{'at':int(k),'text':word(k),'parakeet':A[4].get(k) if A[1][k] else 'ok','second':B[4].get(k) if B[1][k] else 'ok','context':ctx(k)} for k in np.nonzero((A[1]+B[1]>0)&(both==0))[0]],
      'skips':[[' '.join(word(i) for i in range(a[0],a[1]+1)),a,b] for a,b in sk],'repeats':[[ctx(a[0]),a[1],b[1]] for a,b in rp],'extra':[[ctx(max(0,a[0])),a[1],b[1]] for a,b in ex]}
    return d
def total(rs):
    n=sum(r['words'] for r in rs); s=lambda k:sum(r[k] for r in rs); al=[x for r in rs for x in r['silences']]
    t={'passages':len(rs),'words':n,'minutes':round(s('seconds')/60,1),'wer':round(100*s('err1')/n,2),'wer2':round(100*s('err2')/n,2),'agreed':round(100*s('agreed')/n,2),**{k:s(k) for k in('skips','skipped_words','skips_unconfirmed','repeats','extra')},'silences':len(al),'longest_silence':max(al,default=0)}
    for k,lim in(('d_loud_db',2),('d_rate_pct',10),('d_pitch_st',1)):
        v=[abs(r[k]) for r in rs]; t[k]=[round(float(np.median(v)),2),sum(not x<=lim for x in v)]
    return t
def main():
    p=argparse.ArgumentParser(description=__doc__+MEASURES,formatter_class=argparse.RawDescriptionHelpFormatter); p.add_argument('name'); p.add_argument('--cmd'); p.add_argument('--py'); p.add_argument('--split',default='dev',choices=['dev','sealed','all']); p.add_argument('--redo',action='store_true'); a=p.parse_args()
    os.makedirs(f'{H}/wav/{a.name}',exist_ok=True)
    fn=None
    if a.py:
        path,f=a.py.rsplit(':',1); sp=importlib.util.spec_from_file_location('voice',path); m=importlib.util.module_from_spec(sp); sp.loader.exec_module(m); fn=getattr(m,f)
    for split_ in ['dev','sealed'] if a.split=='all' else [a.split]:
        rs=[]
        for t in sorted(os.listdir(f'{H}/texts/{split_}')):
            i=t[:-4]; txt=f'{H}/texts/{split_}/{t}'; wav=f'{H}/wav/{a.name}/{i}.wav'
            if (a.cmd or fn) and (a.redo or not os.path.exists(wav)):
                if os.path.exists(wav): os.remove(wav)
                if fn: fn(txt,wav)
                else: subprocess.run(a.cmd.replace('{text}',shlex.quote(txt)).replace('{wav}',shlex.quote(wav)),shell=True,check=True,stdout=subprocess.DEVNULL)
            if not os.path.exists(wav): sys.exit(f'no WAV for {i} ({wav}); every passage must be voiced')
            r=score_one(txt,wav); r['id']=i; rs.append(r)
            if split_=='dev': print(f"{i}: "+' '.join(f'{k}={round(100*r[v]/r["words"],2)}' for k,v in(('wer','err1'),('wer2','err2'),('agreed','agreed')))+' '+' '.join(f'{k}={r[k]}' for k in('skips','repeats','extra','silences','d_loud_db','d_rate_pct','d_pitch_st','seconds')),flush=True)
        tt=total(rs); json.dump({'engine':a.name,'total':tt,**({'passages':rs} if split_=='dev' else {})},open(f'{H}/results/{a.name}.{split_}.json','w'),indent=1,ensure_ascii=False)
        print(f'{a.name} {split_} TOTAL '+json.dumps(tt),flush=True)
if __name__=='__main__': main()
