import struct,sys,numpy as np
def blobs(p):
    d=open(p,'rb').read(); n,v=struct.unpack('<II',d[:8]); o=64; out=[]
    while o+64<=len(d):
        m,t,s,off=struct.unpack('<IIQQ',d[o:o+24])
        assert m==0xdeadbeef and off==o+64,(o,m)
        a=np.frombuffer(d[off:off+s],dtype={1:'<f2',2:'<f4'}[t]); out.append((o,t,a)); o=(off+s+63)//64*64
    assert len(out)==n; return out
if __name__=='__main__':
    for o,t,a in blobs(sys.argv[1]): 
        f=a.astype('<f4'); bf=(f.view('<u4')&0xffff==0).mean()
        print(o,t,a.size,f'{f.std():.4g} {f.min():.4g} {f.max():.4g} bf16frac={bf:.4f}')
