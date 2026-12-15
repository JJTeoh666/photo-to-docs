"""Side-by-side numbers for benchmark runs scored by score.py (summary.json) and their raw traces.

    python compare_runs.py benchmark/results/<run> [<run> ...] [--variant nolayout]
"""
import argparse, glob, json, os, statistics


def stage(trace, name):
    return sum(s['ms'] for s in trace['stages'] if s['stage'] == name)


def group(trace, prefix):
    return sum(s['ms'] for s in trace['stages'] if s['stage'].split('.')[0] == prefix)


def describe(run, variant):
    summary = json.load(open(os.path.join(run, 'summary.json'), encoding='utf-8'))
    device = summary['device']
    rows = summary['pages'].get(variant) or []
    if not rows: return None
    raw = {}
    for f in glob.glob(os.path.join(run, f'*.{variant}.json')):
        d = json.load(open(f, encoding='utf-8'))
        raw[d['page']] = d
    traces = [raw[r['page']]['trace'] for r in rows if r['page'] in raw and 'trace' in raw[r['page']]]
    ms = [r['ms'] for r in rows]
    expected = sum(r.get('formulasExpected') or 0 for r in rows)
    pooled_formula = sum((r.get('formulaDistance') or 0) * (r.get('formulasExpected') or 0) for r in rows) / max(1, expected)
    chars = sum(r.get('textChars') or 0 for r in rows)
    temps = [(raw[p].get('before', {}).get('batteryC'), raw[p].get('after', {}).get('batteryC')) for p in raw]
    temps = [t for t in temps if t[0] is not None]
    counts = lambda k: sum(t['counts'].get(k, 0) for t in traces)
    out = {
        'run': os.path.basename(run.rstrip('/\\')), 'variant': variant, 'pages': len(rows),
        'settings': f"{device.get('formulaBackend', 'pix2text-mfr')} {device.get('ortSettings')} guard={device.get('repetitionGuard', 'n/a')} "
                    f"layoutClear={device.get('layoutClear', 'n/a')} det={device.get('detMaxSide', 1536)}",
        'mean s': statistics.fmean(ms) / 1000, 'median s': statistics.median(ms) / 1000,
        'pages 2+ mean s': statistics.fmean(ms[1:]) / 1000 if len(ms) > 1 else None,
        'total s': sum(ms) / 1000,
        'formula s': sum(group(t, 'formula') for t in traces) / 1000,
        '  encode s': sum(stage(t, 'formula.encode') for t in traces) / 1000,
        '  decode s': sum(stage(t, 'formula.decode') for t in traces) / 1000,
        'layout s': sum(group(t, 'layout') for t in traces) / 1000,
        'det s': sum(group(t, 'det') for t in traces) / 1000,
        'rec s': sum(group(t, 'rec') for t in traces) / 1000,
        '  rec.ctc s': sum(stage(t, 'rec.ctc') for t in traces) / 1000,
        '  rec.vocab s': sum(stage(t, 'rec.vocab') for t in traces) / 1000,
        'mfd s': sum(group(t, 'mfd') for t in traces) / 1000,
        '  mfd.prepare s': sum(stage(t, 'mfd.prepare') for t in traces) / 1000,
        'load s': sum(t['loadMs'] for t in traces) / 1000,
        'sessions reused': counts('sessions reused'),
        'decoder steps': counts('formula decoder steps'),
        'equations read': counts('equations read'),
        'stopped repeating': counts('equations stopped repeating'),
        'retries': counts('equation retries'),
        'peak native MB': max(r['peakNativeMB'] for r in rows),
        'page distance': statistics.fmean(r['pageDistance'] for r in rows if r.get('pageDistance') is not None),
        'formula distance (pooled)': pooled_formula,
        'missed / expected': f"{sum(r.get('formulasMissed') or 0 for r in rows)} / {expected}",
        'text CER (pooled)': sum(r.get('textEdits') or 0 for r in rows) / chars if chars else None,
        'battery C start/max': f"{temps[0][0]} / {max(max(a, b) for a, b in temps)}" if temps else 'n/a',
    }
    return out


ap = argparse.ArgumentParser(); ap.add_argument('runs', nargs='+'); ap.add_argument('--variant', default='')
a = ap.parse_args()
cols = []
for run in a.runs:
    variants = [a.variant] if a.variant else json.load(open(os.path.join(run, 'summary.json'), encoding='utf-8'))['pages'].keys()
    for v in variants:
        d = describe(run, v)
        if d: cols.append(d)
keys = list(cols[0].keys())
fmt = lambda v: f'{v:.3f}' if isinstance(v, float) and v < 10 else (f'{v:.1f}' if isinstance(v, float) else str(v))
width = max(len(k) for k in keys)
for k in keys:
    print(k.ljust(width), ' | '.join(fmt(c[k]).rjust(14) if k != 'settings' else fmt(c[k]) for c in cols))
