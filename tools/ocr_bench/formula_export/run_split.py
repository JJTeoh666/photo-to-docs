"""Runs the split PP-FormulaNet_plus-S (encoder.onnx + step.onnx) step by step, like the app will, and compares the
tokens with the single Loop model when --loop is given.

    python run_split.py --dir benchmark/formula/onnx/split --yml <inference.yml> --crops benchmark/formula/crops [--loop model.onnx]
"""
import argparse, json, pathlib, sys, time
sys.path.insert(0, str(pathlib.Path(__file__).parent))
import numpy as np, onnxruntime as ort
from PIL import Image
import ppfn

ap = argparse.ArgumentParser()
ap.add_argument('--dir', required=True); ap.add_argument('--yml', required=True); ap.add_argument('--crops', required=True)
ap.add_argument('--encoder', default='encoder.onnx'); ap.add_argument('--step', default='step.onnx')
ap.add_argument('--loop'); ap.add_argument('--threads', type=int, default=4); ap.add_argument('--limit', type=int, default=0)
ap.add_argument('--only', default=''); ap.add_argument('--out'); ap.add_argument('--app-preprocess', action='store_true')
a = ap.parse_args()
so = ort.SessionOptions(); so.log_severity_level = 3; so.intra_op_num_threads = a.threads; so.inter_op_num_threads = 1
d = pathlib.Path(a.dir)
enc = ort.InferenceSession(str(d / a.encoder), so, providers=['CPUExecutionProvider'])
step = ort.InferenceSession(str(d / a.step), so, providers=['CPUExecutionProvider'])
loop = ort.InferenceSession(a.loop, so, providers=['CPUExecutionProvider']) if a.loop else None
tok = ppfn.Tokenizer(a.yml)
n_states = sum(1 for i in step.get_inputs() if i.name.startswith('state_'))
index = json.loads((pathlib.Path(a.crops) / 'index.json').read_text(encoding='utf-8'))
if a.only: index = [e for e in index if a.only in e['crop']]
if a.limit: index = index[:a.limit]


def read(x, max_steps=342):
    t = time.time()
    outs = enc.run(None, {'x': x})
    te = time.time() - t
    states, hidden = outs[:n_states], outs[n_states]
    tokens, probs = [], []
    for i in range(max_steps):
        feed = {'iter': np.array([i], dtype=np.int64), 'hidden': hidden}
        feed.update({f'state_{k}': v for k, v in enumerate(states)})
        res = step.run(None, feed)
        states = res[:n_states]
        new, p = res[n_states + 1][0], res[n_states][0]
        for t_, p_ in zip(new.tolist(), p.tolist()):
            tokens.append(t_); probs.append(p_)
        if 2 in new.tolist() or not bool(states[0]): break
    return tokens, probs, te, time.time() - t - te, i + 1


results, mismatches, total = [], 0, 0.0
for e in index:
    x = (ppfn.preprocess_app if a.app_preprocess else ppfn.preprocess)(Image.open(pathlib.Path(a.crops) / e['crop']))
    tokens, probs, te, td, steps = read(x)
    total += te + td
    n = tokens.index(2) if 2 in tokens else len(tokens)
    latex = ppfn.postprocess(tok.decode(tokens))
    conf = float(np.mean(probs[:n + 1])) if probs else 0.0
    line = f"{e['crop']:42s} enc {te*1000:5.0f} ms dec {td*1000:6.0f} ms {steps:3d} steps {n:4d} tok conf {conf:.3f}"
    if loop is not None:
        ref = loop.run(None, {'x': x})[0][0].tolist()
        rn = ref.index(2) if 2 in ref else len(ref)
        same = ref[3:rn] == tokens[:n]  # the Loop output starts with its three start tokens
        if not same: mismatches += 1
        line += ' same' if same else f' DIFF loop={rn}'
    print(line, '|', latex[:80])
    results.append({**e, 'ppfn': latex, 'tokens': n, 'conf': conf, 'encMs': round(te * 1000), 'decMs': round(td * 1000)})
print(f'total {total:.1f}s over {len(index)}; mismatches {mismatches}')
if a.out: pathlib.Path(a.out).write_text(json.dumps(results, indent=1, ensure_ascii=False), encoding='utf-8')
