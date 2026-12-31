"""Turn the Core ML bundle Gradium attaches to its v0.10.2 release back into a checkpoint.

rebuild.py BUNDLE_DIR OUT_DIR   (tools/fetch-phonon.sh runs it; needs numpy)

Every weight is copied, none is trained or guessed, except the two time embedders: the
bundle keeps only their folded output, so stand-ins that return exactly that take their
place, which is valid for the single decoding step this model uses.
"""
import sys,json,struct,shutil,os,glob,numpy as np
sys.path.insert(0,__file__.rsplit('/',1)[0])
from mlread import load
B,OUT=sys.argv[1:3]; os.makedirs(OUT+'/voices',exist_ok=True)
T={}; notes=[]
def unperm(a,H,A):
    hd=A//H; h2=hd//2; o=a.copy()
    for part in (0,1):
        for h in range(H):
            b=part*A+h*hd
            o[b:b+hd:2]=a[b:b+h2]; o[b+1:b+hd:2]=a[b+h2:b+hd]
    return o
class It:
    def __init__(s,cs): s.cs=[c for c in cs if c[1] in(10,11) and c[2]!=()]; s.i=0
    def take(s,name,shape):
        c=s.cs[s.i]; s.i+=1
        assert c[2]==tuple(shape),(name,shape,c[:4]); 
        if name: T[name]=c[4].astype('<f4').copy()
        return c[4].astype('<f4')
def z(n): assert (it.take(None,(n,))==0).all()
D,H,L,FF,LD,FD,FB=512,8,6,2048,32,512,6
_,F,_=load(B+'/flow-c1200.mlpackage'); it=It(F['step']); print({k:len(v) for k,v in F.items()})
for i in range(L):
    p=f'flow_lm.transformer.layers.{i}.'
    it.take(p+'norm1.weight',(D,)); it.take(p+'norm1.bias',(D,))
    T[p+'self_attn.in_proj.weight']=unperm(it.take(None,(3*D,D)),H,D); z(3*D)
    it.take(p+'self_attn.out_proj.weight',(D,D)); z(D); it.take(p+'norm2.weight',(D,)); it.take(p+'norm2.bias',(D,))
    it.take(p+'linear1.weight',(FF,D)); it.take(p+'linear2.weight',(D,FF)); z(FF); z(D)
it.take('flow_lm.out_norm.weight',(D,)); it.take('flow_lm.out_norm.bias',(D,))
it.take('flow_lm.out_eos.weight',(1,D)); it.take('flow_lm.out_eos.bias',(1,))
p='flow_lm.flow_net.'
def lin(n,o,i): it.take(p+n+'.weight',(o,i)); it.take(p+n+'.bias',(o,))
lin('input_proj',FD,LD); ts=it.take(None,(1,FD))[0]; lin('cond_embed',FD,D)
for i in range(FB):
    q=f'res_blocks.{i}.'; lin(q+'adaLN_modulation.1',3*FD,FD)
    it.take(p+q+'in_ln.weight',(FD,)); it.take(p+q+'in_ln.bias',(FD,)); lin(q+'mlp.0',FD,FD); lin(q+'mlp.2',FD,FD)
lin('final_layer.adaLN_modulation.1',2*FD,FD)
assert (it.take(None,(FD,))==1).all() and (it.take(None,(FD,))==0).all()
lin('final_layer.linear',LD,FD); assert it.i==len(it.cs),(it.i,len(it.cs))
# Folded time conditioning: the two embedders at s=0,t=1 averaged is all the bundle keeps. Two
# stand-in embedders whose output is that vector whatever the time (only one LSD step is valid).
for k in (0,1):
    q=f'{p}time_embed.{k}.'
    T[q+'freqs']=np.exp(-np.log(10000.)*np.arange(128)/128).astype('<f4')
    T[q+'mlp.0.weight']=np.zeros((FD,256),'<f4'); T[q+'mlp.0.bias']=np.zeros(FD,'<f4')
    T[q+'mlp.2.weight']=np.zeros((FD,FD),'<f4'); T[q+'mlp.2.bias']=np.ones(FD,'<f4')
    T[q+'mlp.3.alpha']=(ts.astype('f8')*np.sqrt(1+1e-5)).astype('<f4')
_,M,_=load(B+'/mimi-c266.mlpackage'); it=It(M['step']); print({k:len(v) for k,v in M.items()})
it.take('flow_lm.emb_mean',(LD,)); it.take('flow_lm.emb_std',(LD,))
it.take('mimi.quantizer.output_proj.weight',(512,LD,1)); it.take('mimi.upsample.convtr.convtr.weight',(512,1,32))
for i in range(2):
    p=f'mimi.decoder_transformer.transformer.layers.{i}.'
    it.take(p+'norm1.weight',(512,)); it.take(p+'norm1.bias',(512,))
    T[p+'self_attn.in_proj.weight']=unperm(it.take(None,(1536,512)),8,512); z(1536)
    it.take(p+'self_attn.out_proj.weight',(512,512)); z(512); it.take(p+'layer_scale_1.scale',(512,))
    it.take(p+'norm2.weight',(512,)); it.take(p+'norm2.bias',(512,))
    it.take(p+'linear1.weight',(2048,512)); it.take(p+'linear2.weight',(512,2048)); z(2048); z(512); it.take(p+'layer_scale_2.scale',(512,))
d='mimi.decoder.model.'
def conv(n,sh,b): it.take(d+n+'.weight',sh); it.take(d+n+'.bias',(b,))
conv('0.conv',(512,512,7),512); ch=512
for i,r in enumerate((6,5,4)):
    conv(f'{3*i+2}.convtr',(ch,ch//2,2*r),ch//2); ch//=2; m=ch//2
    conv(f'{3*i+3}.block.1.conv',(m,ch,3),m); conv(f'{3*i+3}.block.3.conv',(ch,m,1),ch)
conv('11.conv',(1,64,3),1); assert it.i==len(it.cs)
def st(p):
    b=open(p,'rb').read(); n=struct.unpack('<Q',b[:8])[0]; h=json.loads(b[8:8+n])
    return {k:np.frombuffer(b[8+n+v['data_offsets'][0]:8+n+v['data_offsets'][1]],'<f4').reshape(v['shape']) for k,v in h.items() if k!='__metadata__'}
h=st(B+'/host.safetensors'); cond=h.pop('flow_lm.conditions'); T.update(h)
T['flow_lm.condition_provider.conditioners.num_speakers.embed.weight']=cond.reshape(1,D)
hdr={}; raw=[]; off=0; nb=0
for k in sorted(T):
    a=np.ascontiguousarray(T[k]).astype('<f4'); assert np.isfinite(a).all(),k
    u=a.view('<u4') if a.ndim else a; stand='time_embed' in k
    bf=((u&0xffff)==0).all() and not stand
    by=(u>>16).astype('<u2').tobytes() if bf else a.tobytes()
    if not bf: notes.append((k,a.shape,round(float(((u&0xffff)==0).mean()),4)))
    nb+=a.size; hdr[k]={'dtype':'BF16' if bf else 'F32','shape':list(a.shape),'data_offsets':[off,off+len(by)]}; raw.append(by); off+=len(by)
hdr['__metadata__']={'format':'pt','note':'rebuilt from phonon-31m-en-coreml.zip; time_embed and conditioners are stand-ins'}
hb=json.dumps(hdr).encode(); hb+=b' '*(-len(hb)%8)
open(OUT+'/model.safetensors','wb').write(struct.pack('<Q',len(hb))+hb+b''.join(raw))
print('params',nb,'bytes',off,'stored f32 (not bf16-exact):'); [print(' ',*n) for n in notes]
json.dump({
 "flow_lm":{"d_model":D,"num_heads":H,"num_layers":L,"dim_feedforward":FF,"max_period":10000.0,"n_bins":4000,"lut_dim":512,"flow_dim":FD,"flow_depth":FB,"ldim":LD,"time_rms_norm":"rms","gelu":"erf"},
 "mimi":{"channels":1,"sample_rate":24000,"frame_rate":12.5,"dimension":512,"quantizer_dimension":32,"quantizer_output_dimension":512,"n_filters":64,"n_residual_layers":1,"ratios":[6,5,4],"kernel_size":7,"last_kernel_size":3,"residual_kernel_size":3,"dilation_base":2,"compress":2,"transformer_d_model":512,"transformer_num_heads":8,"transformer_num_layers":2,"transformer_layer_scale":0.01,"transformer_context":250,"transformer_max_period":10000.0,"transformer_dim_feedforward":2048,"gelu":"erf"},
 "lsd_decode_steps":1,"eos_threshold":4.0,"model_id":{"sig":"5f0a2aab","epoch":200},
 "conditioners":[{"type":"lut","name":"num_speakers","lut":{"n_bins":0,"dim":512,"tokenizer":"noop","possible_values":["1"],"default_value":"1"}}],
 "languages":["en"]},open(OUT+'/config.json','w'),indent=2)
shutil.copy(B+'/tokenizer.json',OUT)
for f in glob.glob(B+'/voices/*.safetensors'): shutil.copy(f,OUT+'/voices')
