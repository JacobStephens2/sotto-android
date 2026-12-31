"""Minimal reader for the Core ML packages export_coreml writes: ordered consts per function."""
import struct,numpy as np,sys
sys.path.insert(0,__file__.rsplit('/',1)[0])
from inv import blobs
def vint(b,i):
    r=s=0
    while True:
        c=b[i]; i+=1; r|=(c&127)<<s; s+=7
        if c<128: return r,i
def msg(b):
    b=memoryview(b); i=0; out=[]
    while i<len(b):
        k,i=vint(b,i); t=k&7
        if t==0: v,i=vint(b,i)
        elif t==2: n,i=vint(b,i); v=b[i:i+n]; i+=n
        elif t==5: v=b[i:i+4]; i+=4
        elif t==1: v=b[i:i+8]; i+=8
        else: raise ValueError(t)
        out.append((k>>3,v))
    return out
def g(m,t): return [v for k,v in m if k==t]
def mp(m,t):
    r={}
    for e in g(m,t):
        e=msg(e); r[bytes(g(e,1)[0]).decode()]=(g(e,2) or [b''])[0]
    return r
def ttype(vt):
    tt=msg(g(msg(vt),1)[0]); dt=g(tt,1)[0]; dims=[]
    for d in g(tt,3):
        c=g(msg(d),1); c=msg(c[0]); dims.append((g(c,1) or [0])[0])
    return dt,dims
def load(pkg):
    root=pkg+'/Data/com.apple.CoreML/'
    bl={o:(t,a) for o,t,a in blobs(root+'weights/weight.bin')}
    m=msg(open(root+'model.mlmodel','rb').read()); prog=msg(g(m,502)[0]); out={}; ops={}
    for fn,f in mp(prog,2).items():
        bs=mp(msg(f),3); blk=msg(next(iter(bs.values()))); cs=[]; sk=[]
        for op in g(blk,3):
            op=msg(op); ty=bytes(g(op,1)[0]).decode()
            o=[(bytes(g(msg(x),1)[0]).decode(),*ttype(g(msg(x),2)[0])) for x in g(op,3)]
            args={k:tuple(bytes((g(msg(b),1) or [b''])[0]).decode() for b in g(msg(v),1)) for k,v in mp(op,2).items()}
            sk.append((ty,tuple((n,d,tuple(s)) for n,d,s in o),tuple(sorted(args.items()))))
            if ty!='const': continue
            v=msg(mp(op,5)['val']); dt,sh=ttype(g(v,2)[0]); name=o[0][0]
            if g(v,5):
                off=(g(msg(g(v,5)[0]),2) or [0])[0]; a=bl[off][1]; src=off
            else:
                src=None
                tv=msg(g(msg(g(v,3)[0]),1)[0]); k,p=tv[0]; 
                if k==1: a=np.frombuffer(bytes((g(msg(p),1) or [b''])[0]),'<f4')
                elif k==7: a=np.frombuffer(bytes((g(msg(p),1) or [b''])[0]),'<f2')
                else: a=bytes(p)
            if isinstance(a,np.ndarray): a=a.reshape(sh) if a.size==int(np.prod(sh)) else a
            cs.append((name,dt,tuple(sh),src,a))
        out[fn]=cs; ops[fn]=sk
    return bl,out,ops
