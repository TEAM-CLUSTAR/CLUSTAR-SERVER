#!/usr/bin/env python3
"""AI 검토 빈틈 찾기 전후 비교. 프로젝트 폴더에서 실행한다.
  python3 scripts/review-eval/run.py plan          호출 수만 계산(AI 호출 없음)
  python3 scripts/review-eval/run.py dev           현재/수정안을 조정용 글로 2번씩
  python3 scripts/review-eval/run.py final base|edit  고른 안을 마지막 확인용 글로 1번
  python3 scripts/review-eval/run.py score 이름     저장된 결과만 다시 채점
데이터셋 경로는 REVIEW_DATASET 환경변수로 바꿀 수 있다."""
import json, os, pathlib, re, subprocess, sys, xml.etree.ElementTree as ET
HERE = pathlib.Path(__file__).parent
DS = os.environ.get('REVIEW_DATASET', os.path.expanduser('~/Downloads/빈틈_데이터/CLUSTAR_문서_빈틈_데이터.jsonl'))
GEN = str(HERE / 'general_memos.jsonl')
# build/는 clean build 때 지워지므로 결과를 따로 모아 둔다
OUT = HERE / 'results'
# D02·D12·D17·D21은 프롬프트 예시라 뺀다. final의 문서는 지금까지 한 번도 돌리지 않았다
DEV = 'D01 D04 D05 D07 D08 D09 D10 D11 D13 D15 D19 D20 D22 D23 D26 D27 D28 D30 G01 G02 G03 G04 G05 G06'.split()
FINAL = 'D03 D06 D14 D16 D18 D25 D29 G07 G08 G09 G10 G11 G12'.split()

def gold():
    return {x['doc_id']: x for p in (DS, GEN) for x in map(json.loads, filter(str.strip, open(p, encoding='utf8')))}

def run(label, docs, edit, second):
    e = dict(os.environ)
    if not e.get('GOOGLE_AI_API_KEY'):
        e['GOOGLE_AI_API_KEY'] = next(x.get('value') for x in ET.parse('.idea/workspace.xml').iter('env') if x.get('name') == 'GOOGLE_AI_API_KEY')
    e.update(REVIEW_GEMINI_SMOKE='true', REVIEW_EVAL_LABEL=label, REVIEW_EVAL_ONLY=','.join(docs), REVIEW_EVAL_DATASET=f'{DS},{GEN}',
             REVIEW_EVAL_EDITS=str(HERE / 'prompt_edits.json') if edit else '', REVIEW_EVAL_SECOND_LOOK=str(second).lower())
    r = subprocess.run(['./gradlew', 'test', '--rerun', '--tests', '*ReviewGeminiSmokeTest'], env=e, capture_output=True, text=True)
    if r.returncode: sys.exit((r.stdout + r.stderr)[-3000:].replace(e['GOOGLE_AI_API_KEY'], '***'))
    OUT.mkdir(exist_ok=True)
    (OUT / f'{label}.json').write_text(pathlib.Path(f'build/review-smoke/{label}.json').read_text('utf8'), 'utf8')

def style(q):
    bad = []
    if not re.search(r"['‘\"“].+?['’\"”]", q): bad.append('인용 없음')
    if q.count('?') != 1 or not q.endswith('?'): bad.append('질문이 하나가 아님')
    if re.search(r'어떻게 (처리|대처|대비|대응|해결|방지|예방|보완|개선)', q): bad.append('해결책 요구')
    if re.search(r'인가요, .+인가요|아니면|혹은|하면 어떨까요|조사|통계', q): bad.append('선택지·제안·조사')
    return bad

def tally(rows, G, second):
    hit = tot = cards = right = forced = calls = 0; bad = []; misses = []; errors = []
    for r in rows:
        if 'error' in r or (second and 'secondError' in r): errors.append(r['key']); continue
        k = r['kept'] + (r.get('secondKept', []) if second else []); g = G[r['key']]['gold_gaps']
        same = lambda y, c: y['anchor'] in c['anchorText'] or c['anchorText'] in y['anchor']
        h = [y for y in g if any(same(y, c) for c in k)]
        misses += [f"{r['key']} {y['anchor'][:46]}" for y in g if y not in h]
        if g: hit += len(h); tot += len(g); cards += len(k); right += sum(any(same(y, c) for y in g) for c in k)
        else: forced += len(k)
        bad += [(r['key'], b, c['question']) for c in k if (b := style(c['question']))]
    return dict(hit=hit, tot=tot, cards=cards, right=right, forced=forced, bad=bad, misses=misses, errors=errors)

def score(label):
    G = gold(); rows = json.loads((OUT / f'{label}.json').read_text('utf8'))
    for name, pre in (('주신 파일', 'D'), ('일반 글', 'G')):
        part = [r for r in rows if r['key'].startswith(pre)]
        for second in (False, True):
            if second and not any('secondKept' in r or 'secondError' in r for r in part): continue
            t = tally(part, G, second)
            print(f"{label:8} {name} {'두 번 보기' if second else '한 번 보기'} | 정답 문장 {t['hit']}/{t['tot']} | 카드 {t['cards']}개 중 정답 {t['right']} "
                  f"| 빈틈 없는 글 억지 카드 {t['forced']} | 말투 어긋남 {len(t['bad'])} | 실패 {t['errors']}")
        if '-v' in sys.argv:
            print('  놓침:', *t['misses'], sep='\n   '); print('  말투:', *t['bad'], sep='\n   ')

def upper(docs, reps, second):
    G = gold(); n = len(docs) + (len(docs) if second else 0)
    return n * reps

if __name__ == '__main__':
    a = sys.argv[1:] or ['plan']
    if a[0] == 'plan':
        G = gold(); assert all(d in G for d in DEV + FINAL)
        d = upper(DEV, 2, True) * 2; f = upper(FINAL, 1, True) * 2
        print(f'조정용 {len(DEV)}개, 확인용 {len(FINAL)}개. 많아야 조정 {d}회 + 확인 {f}회 = {d + f}회(하루 한도 500회, 재시도 제외)')
    elif a[0] == 'dev':
        for i in (1, 2):
            for edit in (False, True):
                label = f"{'edit' if edit else 'base'}{i}"; run(label, DEV, edit, True); score(label)
    elif a[0] == 'final':
        label = f'final_{a[1]}'; run(label, FINAL, a[1] == 'edit', True); score(label)
    elif a[0] == 'score': score(a[1])
