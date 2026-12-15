"""Formula distance of two readings of the same crops (pix2text-mfr from a phone run vs an exported model on the
laptop), against benchmark ground truth. Uses score.py's own matching, per page, all equations of the page.

    python compare.py --truth benchmark/pages --results <run_onnx --out json> [--key ppfn]
"""
import argparse, collections, json, pathlib, statistics, sys
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent))
import score

ap = argparse.ArgumentParser(); ap.add_argument('--truth', required=True); ap.add_argument('--results', required=True)
ap.add_argument('--keys', default='mfr,ppfn')
a = ap.parse_args()
rows = json.loads(pathlib.Path(a.results).read_text(encoding='utf-8'))
pages = collections.defaultdict(list)
for r in rows: pages[r['page']].append(r)
keys = a.keys.split(',')
pooled = {k: [] for k in keys}
for page, items in sorted(pages.items()):
    md = pathlib.Path(a.truth, page + '.md')
    if not md.exists(): continue
    truth = score.parse_markdown(md.read_text(encoding='utf-8'))
    formulas = truth['display'] + truth['inline']
    if not formulas: continue
    line = f'{page:30s} n={len(formulas):3d}'
    for k in keys:
        d, extra = score.match_formulas(formulas, [r.get(k) or '' for r in items if r.get(k)])
        pooled[k] += d
        line += f'  {k} {statistics.fmean(d):.3f} miss {sum(x >= 1 for x in d):2d}'
    print(line)
for k in keys: print(f'{k}: mean formula distance {statistics.fmean(pooled[k]):.3f} over {len(pooled[k])}, missed {sum(x >= 1 for x in pooled[k])}')
