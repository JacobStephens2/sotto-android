"""draw 30 counted dev errors (seeded) and give a third opinion: Whisper on a short clip around each"""
import score,norm,random,json,numpy as np,sys
E=['kokoro-int8','kokoro-fp32','supertonic2','supertonic3','kitten-nano','kitten-mini']; rnd=random.Random(10); pool={}
for e in E:
    ev=[]
    for i in ('d1','d2','d3','d4'):
        r=score.score_one(f'texts/dev/{i}.txt',f'wav/{e}/{i}.wav'); d=r['detail']; last=-9
        for x in d['both_wrong']:
            if x['at']-last>2: ev.append((e,i,x['at'],x['text'],x['parakeet'],x['second'],x['context']))
            last=x['at']
        for c,p,q in d['extra']: ev.append((e,i,None,'(added)',' '.join(p),' '.join(q),c))
    pool[e]=ev; print(e,'error events',len(ev))
pick=[]; 
for e in E: rnd.shuffle(pool[e])
while len(pick)<30 and any(pool.values()):
    for e in E:
        if pool[e] and len(pick)<30: pick.append(pool[e].pop())
out=[]
cache={}
for e,i,at,t,p,q,c in sorted(pick,key=lambda x:(x[0],x[1],x[2] or 0)):
    wav=f'wav/{e}/{i}.wav'
    if wav not in cache:
        ref=norm.tokens(open(f'texts/dev/{i}.txt').read()); rw=[(w,k) for k,x in enumerate(ref) for w in x[0]]; pw=[(w,ts) for W,ts in score.transcript(wav,'parakeet')['words'] for tk in norm.tokens(W) for w in tk[0]]
        T={}
        for a,b,ok in score.align([w for w,_ in rw],[w for w,_ in pw]):
            if ok: T.setdefault(rw[a][1],pw[b][1])
        cache[wav]=(ref,T,score.load(wav))
    ref,T,a=cache[wav]
    if at is None:
        words=[' '.join(x[0]) for x in ref]; cs=c.split(); at=next((k for k in range(len(words)) if ' '.join(words[k:k+11]).startswith(' '.join(cs[:6]))),None)
        at=(at or 0)+5
    near=min(T,key=lambda k:abs(k-at)); s=T[near]; clip=a[max(0,int((s-4)*16000)):int((s+4.5)*16000)]
    r=score.recogniser('whisper'); st=r.create_stream(); st.accept_waveform(16000,np.concatenate([np.zeros(4000,np.float32),clip,np.zeros(8000,np.float32)])); r.decode_stream(st)
    o=dict(engine=e,passage=i,at_s=round(s,1),text=t,parakeet=p,moonshine=q,context=c,whisper=st.result.text.strip()); out.append(o); print(json.dumps(o,ensure_ascii=False),flush=True)
json.dump(out,open('results/hand30.json','w'),indent=1,ensure_ascii=False)
