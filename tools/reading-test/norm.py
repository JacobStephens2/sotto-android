"""Fair word comparison: every token gets a default reading plus other acceptable readings; spelling, spacing and sound-alikes do not count as errors."""
import os, re, itertools, functools, unicodedata
LEX=os.environ.get('KOKORO_LEXICON') or os.path.join(os.path.dirname(os.path.abspath(__file__)),'models/kokoro-multi-lang-v1_0/lexicon-us-en.txt')
ONES='zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen'.split()
TENS='x x twenty thirty forty fifty sixty seventy eighty ninety'.split()
ORD={'one':'first','two':'second','three':'third','five':'fifth','eight':'eighth','nine':'ninth','twelve':'twelfth'}
def card(n,and_=False):
    if n<20: return [ONES[n]]
    if n<100: return [TENS[n//10]]+([ONES[n%10]] if n%10 else [])
    if n<1000: return [ONES[n//100],'hundred']+((['and'] if and_ else [])+card(n%100) if n%100 else [])
    for v,w in ((10**12,'trillion'),(10**9,'billion'),(10**6,'million'),(1000,'thousand')):
        if n>=v: return card(n//v,and_)+[w]+((['and'] if and_ and n%v<100 else [])+card(n%v,and_) if n%v else [])
def ordw(ws):
    l=ws[-1]; return ws[:-1]+[ORD.get(l) or (l[:-1]+'ieth' if l.endswith('y') else l+'th')]
def two(n): return card(n) if n>9 else ['o',ONES[n]]
def digits(s): return [ONES[int(c)] for c in s]
def number(s,comma=False):
    """readings of a digit string, best guess first"""
    if len(s)>13: return [digits(s)]
    n=int(s); out=[card(n),card(n,True),digits(s),['o' if w=='zero' else w for w in digits(s)]]
    if len(s)>1 and s[0]=='0': out=[out[2],out[3],['o']+card(n),card(n)]
    if len(s)==4 and n>=1000 and not comma:
        a,b=n//100,n%100
        y=card(a)+(['hundred'] if b==0 else two(b)); out.insert(0 if 1100<=n<=2099 and a!=20 or 2010<=n<2100 else 1,y)
        if a!=20: out.append(card(a)+['hundred']+(['and']+card(b) if b else [])); 
    if len(s)==3: out.append([ONES[n//100]]+(two(n%100) if n%100 else ['hundred']))
    return out
ABB={'mr':['mister'],'mrs':['missus'],'dr':['doctor'],'yds':['yards'],'yd':['yard'],'ft':['feet'],'lbs':['pounds'],'lb':['pounds'],'etc':['et','cetera'],'vs':['versus'],'jr':['junior'],'sr':['senior'],'prof':['professor'],'capt':['captain'],'lat':['latitude'],'long':['long'],'inc':['incorporated'],'dept':['department'],'ok':['okay'],'st':['saint'],'gov':['government'],'sec':['section'],'seq':['sequence']}
ALT={'mrs':[['misses'],['missis']],'etc':[['etcetera'],['e','t','c']],'eg':[['for','example'],['e','g']],'ie':[['that','is'],['i','e']],'inc':[['inc']],'no':[['number']],'st':[['street'],['st']],'okay':[['ok']],'vs':[['vs'],['v','s']],'ft':[['foot'],['f','t']],'am':[['a','m']],'pm':[['p','m']],'and':[],'yds':[['yds'],['y','d','s']],'lat':[['lat']],'sec':[['sec'],['second']],'seq':[['seq']],'dept':[['dept']],'gov':[['gov']],'capt':[['capt']],'o':[['zero'],['oh']],'oh':[['o']],'zero':[['o']]}
ROM={'ii':2,'iii':3,'iv':4,'vi':6,'vii':7,'viii':8,'ix':9,'xi':11,'xii':12,'xiii':13,'xiv':14,'xv':15}
WORDALT={'gonna':'going to','wanna':'want to','til':'till','alright':'all right','cannot':'can not','whilst':'while','towards':'toward','afterwards':'afterward','amongst':'among'}
NUMW='(?:'+'|'.join(ONES[1:]+TENS[2:])+r')\b'
def tokens(text):
    """-> list of (default words, [other readings])"""
    t=unicodedata.normalize('NFKC',text).lower().replace('’',"'").replace('‘',"'").replace('“','"').replace('”','"')
    t=''.join(c for c in unicodedata.normalize('NFD',t) if not unicodedata.combining(c)).replace('æ','ae').replace('œ','oe')
    t=re.sub(r'\$\s?(\d[\d,]*(?:\.\d+)?)(\s(?:hundred|thousand|million|billion|trillion))?',r'\1\2 dollars',t)
    t=re.sub(r'£\s?(\d[\d,]*(?:\.\d+)?)(\s(?:hundred|thousand|million|billion|trillion))?',r'\1\2 pounds',t)
    t=re.sub(r'(?<=\d)\s?(k|m|bn|b)(?= dollars\b| pounds\b|\b(?!\.))',lambda m:{'k':' thousand','m':' million','bn':' billion','b':' b'}[m[1]],t)
    t=t.replace('%',' percent').replace('per cent ','percent ').replace('&',' and ').replace('@',' at ').replace('+',' plus ')
    t=re.sub(r'(\d)\s*[–—-]\s*(\d)',r'\1 \2',t)
    t=re.sub(r'\b(?:[a-z]\.){2,}',lambda m:' '+m.group().replace('.','')+' ',t)          # u.s. e.g. p.m.
    t=re.sub(r'(\d):00\b',r'\1',t)
    t=re.sub(rf'\b(hundred|thousand|million|billion)(?:,? and |-and-)(?={NUMW})',r'\1 ',t)      # "a hundred and five" = "105"
    out=[]
    for w in re.findall(r"\d[\d,]*\.\d+|\d[\d,]*(?:st|nd|rd|th)\b|\d+(?:,\d{3})+|\d+|[a-z]+(?:'[a-z]+)*'?",t):
        if w[0].isdigit():
            c=',' in w; s=w.replace(',','')
            m=re.match(r'(\d+)\.(\d+)$',s)
            if m:
                f=[digits(m[2]),['o' if x=='zero' else x for x in digits(m[2])],card(int(m[2])) if len(m[2])<4 else digits(m[2])]
                r=[a+['point']+b for a in number(m[1])[:2] for b in f]+[number(m[1])[0]+b for b in f]+[number(m[1])[0]+['dot']+f[0],number(m[1])[0]+['dot']+f[2]]
            elif s[-1].isalpha():
                r=[ordw(x) for x in number(s[:-2])[:2]]
            else:
                r=number(s,c)
                if len(s)<3: r=r+[ordw(r[0])]
        else:
            w=w.strip("'"); b=ABB.get(w); r=[b or [w]]+ALT.get(w,[])
            if b and len(w)<5: r.append([w])
            if w in ROM: r=r+[card(ROM[w]),ordw(card(ROM[w])),['the']+ordw(card(ROM[w])),['part']+card(ROM[w])]
            if w=='i' : r=r+[['one'],['the','first'],['first']]
            if w=='v' : r=r+[['five'],['versus'],['the','fifth']]
            if w in WORDALT: r.append(WORDALT[w].split())
        seen=[]; [seen.append(x) for x in r if x not in seen]
        out.append((seen[0],seen[1:]))
    return out
SP=[(r'(?<=[a-z]{2})our(?=$|s$|ed$|ing$|able$|ite|er|ful|less)','or'),(r'is(?=e$|es$|ed$|ing$|ation|er$|ers$)','iz'),(r'yse','yze'),(r'(?<=[^aeiou])re$','er'),(r'(?<=t)re(?=s$|d$)','er'),(r'ogue$','og'),(r'(?:(?<=trave)|(?<=cance)|(?<=mode)|(?<=labe)|(?<=ounse)|(?<=marve)|(?<=signa)|(?<=jewe)|(?<=fue)|(?<=leve))ll(?=ed$|ing$|er$|ers$|ous$)','l'),(r'ence$','ense'),(r'ae|oe','e'),(r'gement$','gment'),(r'ward$','wards'),(r'grey','gray'),(r'licence','license'),(r'programme','program'),(r'enquir','inquir'),(r'cheque','check'),(r'(?<=t)st$','') if 0 else (r'ph(?=antasy)','f')]
@functools.lru_cache(None)
def spell(w):
    w=w.replace("'",'')
    for a,b in SP: w=re.sub(a,b,w)
    return w
_lex=None
def lex():
    global _lex
    if _lex is None:
        _lex={}
        for l in open(LEX,encoding='utf-8'):
            a=l.split(); _lex.setdefault(a[0].lower(),a[1:])
    return _lex
_es=None
def espeak(w):
    global _es
    if _es is None:
        import espeakng_loader
        from phonemizer.backend.espeak.wrapper import EspeakWrapper
        EspeakWrapper.set_library(espeakng_loader.get_library_path()); EspeakWrapper.set_data_path(espeakng_loader.get_data_path())
        from phonemizer.backend import EspeakBackend
        _es=EspeakBackend('en-us',with_stress=False)
    return _es.phonemize([w],strip=True)[0]
FOLD={'ɚ':'əɹ','ɝ':'əɹ','ɜ':'ə','ʌ':'ə','ɐ':'ə','ᵻ':'ə','ɪ':'i','ɑ':'ɔ','ɒ':'ɔ','ɾ':'t','T':'t','O':'ou','A':'ei','I':'ai','W':'au','Y':'oi','Q':'ou','ʤ':'dʒ','ʧ':'tʃ','ɡ':'g','ʊ':'u','r':'ɹ','ᵊ':'ə','o':'o','ɛ':'e','æ':'a'}
@functools.lru_cache(None)
def phon(w,fold=True):
    w=w.strip("'"); p=lex().get(w)
    if p is None and w.endswith("'s"): p=lex().get(w[:-2]); p=p and p+['z']
    s=''.join(p) if p else espeak(w)
    s=re.sub(r"[ˈˌː\s\-_ʰ̩‍]",'',s); return s if not fold else re.sub(r'(.)\1+',r'\1',''.join(FOLD.get(c,c) for c in s)).replace('əi','i')
def known(w): return w.strip("'") in lex() or (w.endswith("'s") and w[:-2] in lex())
def lev(a,b):
    p=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        q=[i]
        for j,y in enumerate(b,1): q.append(min(p[j]+1,q[-1]+1,p[j-1]+(x!=y)))
        p=q
    return p[-1]
@functools.lru_cache(200000)
def same_word(a,b):
    if a==b or spell(a)==spell(b): return True
    if known(a) and known(b): return phon(a,False)==phon(b,False)      # dictionary words must sound exactly alike
    pa,pb=phon(a),phon(b)
    if pa and pa==pb: return True
    return not known(a) and len(pa)>2 and lev(pa,pb)/max(len(pa),len(pb))<=.4       # names the recogniser cannot spell
def same_run(a,b):
    """a (reference words) and b (heard words) are the same apart from spacing, spelling or sound-alikes"""
    if not a or not b: return not a and not b
    if ''.join(map(spell,a))==''.join(map(spell,b)): return True
    if len(a)>4 or len(b)>6: return False
    f=not all(map(known,a+b)); x,y=''.join(phon(w,f) for w in a),''.join(phon(w,f) for w in b)
    if x and x==y: return True
    return any(not known(w) for w in a) and len(x)>4 and lev(x,y)/max(len(x),len(y))<=.3
