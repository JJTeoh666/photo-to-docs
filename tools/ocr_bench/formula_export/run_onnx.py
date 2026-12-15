"""Reads benchmark crops with an exported PP-FormulaNet_plus-S ONNX model on this laptop and prints time and LaTeX.

    python run_onnx.py --model benchmark/formula/onnx/p2o/model.onnx --yml <inference.yml> --crops benchmark/formula/crops [--threads 4] [--limit N]
"""
import argparse, json, pathlib, sys, time
sys.path.insert(0, str(pathlib.Path(__file__).parent))
import numpy as np, onnxruntime as ort
from PIL import Image
import ppfn

ap = argparse.ArgumentParser()
ap.add_argument('--model', required=True); ap.add_argument('--yml', required=True); ap.add_argument('--crops', required=True)
ap.add_argument('--threads', type=int, default=4); ap.add_argument('--limit', type=int, default=0); ap.add_argument('--out')
ap.add_argument('--only', default='')
a = ap.parse_args()
so = ort.SessionOptions(); so.log_severity_level = 3; so.intra_op_num_threads = a.threads; so.inter_op_num_threads = 1
t0 = time.time(); s = ort.InferenceSession(a.model, so, providers=['CPUExecutionProvider']); print(f'load {time.time()-t0:.1f}s')
tok = ppfn.Tokenizer(a.yml)
index = json.loads((pathlib.Path(a.crops) / 'index.json').read_text(encoding='utf-8'))
if a.only: index = [e for e in index if a.only in e['crop']]
if a.limit: index = index[:a.limit]
results = []
total = 0
for e in index:
    x = ppfn.preprocess(Image.open(pathlib.Path(a.crops) / e['crop']))
    t = time.time(); ids = s.run(None, {s.get_inputs()[0].name: x})[0]; dt = time.time() - t; total += dt
    row = ids[0]
    n = int(np.argmax(row == 2)) if (row == 2).any() else len(row)
    latex = ppfn.postprocess(tok.decode(row))
    results.append({**e, 'ppfn': latex, 'tokens': n, 'ms': round(dt * 1000)})
    print(f"{e['crop']:42s} {dt*1000:7.0f} ms {n:4d} tok | {latex[:110]}")
print(f'total {total:.1f}s over {len(index)}')
if a.out: pathlib.Path(a.out).write_text(json.dumps(results, indent=1, ensure_ascii=False), encoding='utf-8')
