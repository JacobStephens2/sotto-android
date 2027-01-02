import score,sys
for i in sys.argv[2:]:
    r=score.score_one(f'texts/dev/{i}.txt',f'wav/{sys.argv[1]}/{i}.wav'); d=r.pop('detail'); print(i,r)
    for k in ('both_wrong','only_one'):
        for x in d[k]: print(' ','BOTH' if k[0]=='b' else 'one ',x['text'],'| P:',x['parakeet'],'| M:',x['second'],'|',x['context'])
    print(d['skips'],d['repeats'],d['extra'])
