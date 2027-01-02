"""Build the passages from src/ into texts/. The sealed ones are not listed here on purpose: add yours in a private copy. Run with python3 -I prep.py"""
import ast,re,html,os,subprocess
H=os.path.dirname(os.path.abspath(__file__))
src=open(os.environ['SOTTO_WEB']+'/app.py',encoding='utf-8').read()
fn=[n for n in ast.parse(src).body if isinstance(n,ast.FunctionDef) and n.name=='clean_markdown'][0]
ns={'re':re}; exec(ast.get_source_segment(src,fn),ns); clean=ns['clean_markdown']
def se(path,a=0,b=None,skip=()):
    t=open(f'{H}/src/{path}',encoding='utf-8').read()
    t=re.sub(r'<a [^>]*noteref[^>]*>.*?</a>','',t,flags=re.S)
    t=re.sub(r'<(figure|table)\b.*?</\1>','',t,flags=re.S)
    ps=re.findall(r'<(?:p|h\d)\b[^>]*>(.*?)</(?:p|h\d)>',t,re.S)
    ps=[re.sub(r'\s+',' ',html.unescape(re.sub(r'<br\s*/>',' ',p) and re.sub(r'<[^>]+>','',re.sub(r'<br\s*/>',' ',p)))).strip() for p in ps]
    ps=[p.replace('\u2060','').replace('\ufeff','').replace('\u200a','').replace('\u00a0',' ') for p in ps]
    return '\n\n'.join(p for i,p in enumerate(ps[a:b],a) if p and i not in skip)
def md(text,start=None,end=None):
    t=re.sub(r'\A---\n.*?\n---\n','',text,flags=re.S)
    if start: t=t[t.index(start):]
    if end: t=t[:t.index(end)]
    t=re.sub(r'<!--.*?-->','',t,flags=re.S)
    t=re.sub(r'<(script|style|aside|figure)\b.*?</\1>','',t,flags=re.S)
    t=re.sub(r'\{%.*?%\}|\{\{[<%].*?[%>]\}\}','',t,flags=re.S)
    t=re.sub(r'\{[#:][^}]*\}','',t)
    t=re.sub(r'\[?\[([^\[\]]+)\]\]?\(#[^)]*\)',r'\1',t)      # bracketed reference links read as plain words
    t=re.sub(r'!\[[^\]]*\]\([^)]*\)','',t)
    t=html.unescape(re.sub(r'</?[a-zA-Z][^>]*>','',t))
    out=[]
    for ln in t.split('\n'):          # undo hard wrapping: join continuation lines
        s=ln.strip()
        if s and out and out[-1] and not re.match(r'([-*+]|\d+\.|#|\||>|```)',s) and not re.match(r'#|\||```',out[-1]) and not out[-1].endswith('**'): out[-1]+=' '+s
        elif s and re.match(r'([-*+]|\d+\.)\s',s): out+=['',s]
        else: out.append(s)
    return '\n'.join(out)
def git(repo,f): return subprocess.run(['git','-C',f'{H}/src/{repo}','show','HEAD:'+f],capture_output=True,check=True).stdout.decode()
def rd(f): return open(f'{H}/src/{f}',encoding='utf-8').read()
def cap(t,n):  # whole paragraphs up to about n words
    o,c=[],0
    for p in t.split('\n\n'):
        if c>=n: break
        o.append(p); c+=len(p.split())
    while len(o[-1].split())<9: o.pop()
    return '\n\n'.join(o)
P={
 'dev/d1':lambda:se('jacob-riis_how-the-other-half-lives/src/epub/text/chapter-1.xhtml',1,7),
 'dev/d2':lambda:se('samuel-butler_erewhon/src/epub/text/chapter-14.xhtml',1),
 'dev/d3':lambda:md(rd('k8s-dep.md'),end='## {{% heading' if "## {{% heading" in rd('k8s-dep.md') else None),
 'dev/d4':lambda:cap(md(rd('guides/content/derisking-government-tech/home/software-solutions.md')),1650),
}
for k,f in P.items():
    t=clean(f()); open(f'{H}/texts/{k}.txt','w',encoding='utf-8').write(t+'\n')
    print(k,len(t.split()),'words; odd:',sorted(set(re.findall(r'[^\w\s.,;:!?\'"“”‘’()\-/]',t))))
