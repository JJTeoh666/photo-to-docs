"""Checks the KV-cache pix2text-mfr decoder (p2t_kv.py) against the published no-cache decoder on benchmark crops:
greedy tokens must be identical, and the logits are compared at every position.

    python p2t_check.py --orig <dir with encoder_model.onnx, decoder_model.onnx> --kv <dir with p2t-cross/step.onnx>
                        --crops benchmark/formula/crops [--limit N] [--out results.json] [--tokenizer tokenizer.json]
"""
import argparse, json, pathlib, time
import numpy as np, onnxruntime as ort
from PIL import Image

START, EOS, MAX_NEW = 2, 2, 512
LAYERS, HEADS, HEAD = 6, 8, 32


def session(path, threads):
    so = ort.SessionOptions(); so.log_severity_level = 3; so.intra_op_num_threads = threads; so.inter_op_num_threads = 1
    return ort.InferenceSession(str(path), so, providers=['CPUExecutionProvider'])


def pixels(path):
    """The app's formulaPixels for page crops: composite over white, 384x384 bilinear, (v / 127.5) - 1."""
    img = Image.open(path).convert('RGBA')
    white = Image.new('RGBA', img.size, (255, 255, 255, 255))
    rgb = Image.alpha_composite(white, img).convert('RGB').resize((384, 384), Image.BILINEAR)
    return (np.asarray(rgb, dtype=np.float32) / 127.5 - 1).transpose(2, 0, 1)[None]


def decode_full(dec, hidden):
    ids, rows = [START], []
    for _ in range(MAX_NEW):
        logits = dec.run(None, {'input_ids': np.array([ids], dtype=np.int64), 'encoder_hidden_states': hidden})[0][0, -1]
        rows.append(logits)
        ids.append(int(np.argmax(logits)))
        if ids[-1] == EOS: break
    return ids[1:], rows


def decode_kv(cross, step, hidden):
    c = dict(zip([o.name for o in cross.get_outputs()], cross.run(None, {'encoder_hidden_states': hidden})))
    # The cache starts with one dummy slot of zeros, which the step model masks out (see p2t_kv.py).
    past = {f'past_{p}_{i}': np.zeros((1, HEADS, 1, HEAD), np.float32) for i in range(LAYERS) for p in 'kv'}
    names = [o.name for o in step.get_outputs()]
    token, ids, rows, probs = START, [], [], []
    for _ in range(MAX_NEW):
        out = dict(zip(names, step.run(None, {'input_id': np.array([[token]], np.int64), **past, **c})))
        rows.append(out['logits'][0]); probs.append(float(out['prob'][0]))
        token = int(out['token'][0]); ids.append(token)
        past = {f'past_{p}_{i}': out[f'present_{p}_{i}'] for i in range(LAYERS) for p in 'kv'}
        if token == EOS: break
    return ids, rows, probs


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('--orig', required=True); ap.add_argument('--kv', required=True); ap.add_argument('--crops', required=True)
    ap.add_argument('--limit', type=int, default=0); ap.add_argument('--threads', type=int, default=4); ap.add_argument('--out')
    ap.add_argument('--skip-full', action='store_true', help='only time the cached decoder')
    ap.add_argument('--encoder', help='encoder to use instead of <orig>/encoder_model.onnx (e.g. an int8 one)')
    ap.add_argument('--ref', help='a previous --out JSON: count readings whose tokens match its kv_tokens')
    ap.add_argument('--tokenizer', help='tokenizer.json: adds the decoded LaTeX as kv_latex')
    a = ap.parse_args()
    orig, kv = pathlib.Path(a.orig), pathlib.Path(a.kv)
    enc, dec = session(a.encoder or orig / 'encoder_model.onnx', a.threads), session(orig / 'decoder_model.onnx', a.threads)
    cross, step = session(kv / 'p2t-cross.onnx', a.threads), session(kv / 'p2t-step.onnx', a.threads)
    index = json.loads((pathlib.Path(a.crops) / 'index.json').read_text(encoding='utf-8'))
    if a.limit: index = index[:a.limit]
    ref = {r['crop']: r['kv_tokens'] for r in json.loads(pathlib.Path(a.ref).read_text(encoding='utf-8'))} if a.ref else {}
    tok = None
    if a.tokenizer:
        from tokenizers import Tokenizer
        tok = Tokenizer.from_file(a.tokenizer)
    matched = 0
    same = worst = 0.0; t_full = t_kv = 0.0; results = []
    for e in index:
        hidden = enc.run(None, {'pixel_values': pixels(pathlib.Path(a.crops) / e['crop'])})[0]
        t = time.time(); ids_kv, rows_kv, probs = decode_kv(cross, step, hidden); dk = time.time() - t; t_kv += dk
        row = {**e, 'kv_tokens': ids_kv, 'kv_conf': float(np.mean(probs)), 'kv_ms': round(dk * 1000)}
        if tok: row['kv_latex'] = tok.decode([i for i in ids_kv if i != EOS], skip_special_tokens=True)
        if ref: matched += ref.get(e['crop']) == ids_kv
        if not a.skip_full:
            t = time.time(); ids_full, rows_full = decode_full(dec, hidden); df = time.time() - t; t_full += df
            n = min(len(rows_full), len(rows_kv))
            diff = max(float(np.max(np.abs(rows_full[j] - rows_kv[j]))) for j in range(n))
            worst = max(worst, diff); same += ids_full == ids_kv
            row.update(full_tokens=ids_full, full_ms=round(df * 1000), max_logit_diff=diff)
            print(f"{e['crop']:36s} {len(ids_full):4d} tok  full {df*1000:7.0f} ms  kv {dk*1000:6.0f} ms  "
                  f"{'same' if ids_full == ids_kv else 'DIFFERENT'}  max|dlogit| {diff:.2e}")
        else:
            print(f"{e['crop']:36s} {len(ids_kv):4d} tok  kv {dk*1000:6.0f} ms" + (f"  {'same as ref' if ref.get(e['crop']) == ids_kv else 'differs from ref'}" if ref else ''))
        results.append(row)
    if ref: print(f'{matched}/{len(index)} readings identical to --ref')
    print(f'{int(same)}/{len(index)} identical, worst logit difference {worst:.2e}, '
          f'decode time full {t_full:.1f} s vs cached {t_kv:.1f} s')
    if a.out: pathlib.Path(a.out).write_text(json.dumps(results, ensure_ascii=False), encoding='utf-8')
