import json,random,sys,os,subprocess,re,xml.etree.ElementTree as ET
# 데이터셋 경로는 REVIEW_FOLLOWUP_DATASET 환경변수로 바꿀 수 있다
DS=os.environ.get('REVIEW_FOLLOWUP_DATASET',os.path.expanduser('~/Downloads/빈틈_데이터/CLUSTAR_후속대화_데이터.jsonl'))
R=[json.loads(l) for l in open(DS,encoding='utf8') if l.strip()]
R=[r for r in R if r['doc_id'] not in('D02','D12','D17')]
docs=sorted({r['doc_id'] for r in R}); random.Random(11).shuffle(docs); half=set(docs[:len(docs)//2])
def kind(r):
    g=r['refined_text']; a=r['selected_gap']['anchor']
    return 'empty' if not g else 'same' if g.split('\n')[0]==a else 'changed'
def pick(dev,sizes):
    rng=random.Random(5); out=[]
    for k,n in sizes:
        c=[r['example_id'] for r in R if (r['doc_id'] in half)==dev and kind(r)==k]; rng.shuffle(c); out+=c[:n]
    return out
label,split=sys.argv[1:3]
if 'show' not in sys.argv:
    e=dict(os.environ)
    if not e.get('GOOGLE_AI_API_KEY'): e['GOOGLE_AI_API_KEY']=next(x.get('value') for x in ET.parse('.idea/workspace.xml').iter('env') if x.get('name')=='GOOGLE_AI_API_KEY')
    ids=pick(split=='dev',[('empty',8),('same',12),('changed',10)] if split=='dev' else [('empty',14),('same',20),('changed',16)])
    e.update(REVIEW_EVAL_TASK='refine',REVIEW_FOLLOWUP_SMOKE='true',REVIEW_EVAL_LABEL=label,REVIEW_EVAL_DATASET=DS,REVIEW_EVAL_ONLY=','.join(ids))
    r=subprocess.run(['./gradlew','test','--rerun','--tests','*ReviewFollowUpSmokeTest'],env=e,capture_output=True,text=True)
    if r.returncode: sys.exit((r.stdout+r.stderr)[-3000:].replace(e['GOOGLE_AI_API_KEY'],'***'))
O=json.load(open(f'build/review-smoke/{label}.json',encoding='utf8')); by={r['example_id']:r for r in R}
def style(s):
    s=re.sub(r"[\s.*'\"’”)]+$",'',s)
    return '니다' if s.endswith('니다') else '요' if s.endswith('요') else '다' if s.endswith('다') else '메모'
import collections
c=collections.Counter(); sty=[0,0]
for o in O:
    if o['actual']=='error': c[(kind(by[o['id']]),'error')]+=1; print('ERR',o['id'],o['message'][-160:]); continue
    x=o['actual']; k='empty' if not x else 'same' if x.split('\n')[0]==o['anchor'] else 'changed'; o['k']=k
    c[(kind(by[o['id']]),k)]+=1
    if x and o['gold']:
        g=collections.Counter(style(l) for l in o['gold'].split('\n')).most_common(1)[0][0]
        bad=[l for l in x.split('\n')[(k=='same'):] if style(l)!=g]; sty[1]+=1; sty[0]+=not bad; o['bad']=(g,bad)
for k,v in sorted(c.items()): print(k,v)
print('문체 일치',sty,'avg ms',sum(o['latencyMs'] for o in O)//len(O))
if 'v' in sys.argv or 'show' in sys.argv:
    for o in O:
        print('\n##',o['id'],kind(by[o['id']]),'->',o.get('k'),'문체!!' if o.get('bad',(0,[]))[1] else ''); print(' 원래:',o['anchor'])
        for h in o['dialogue'][1:]: print('  ',h['role'][0],h['content'])
        print(' 정답:',o['gold'].replace('\n','\n       ')); print(' 결과:',o['actual'].replace('\n','\n       '))
