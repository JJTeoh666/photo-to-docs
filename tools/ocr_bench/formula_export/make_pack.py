"""Builds the files the app reads for PP-FormulaNet_plus-S from one quantised variant:
  ppfn-encoder.onnx, ppfn-step.onnx   the split models (split_loop.py, quantize.py)
  ppfn-tokens.json                    {"tokens": [50,000 byte-level BPE pieces by id], "special": [ids skipped when decoding]}
  ppfn-manifest.json                  name, size and SHA-256 of each file (read by the benchmark for sideloaded files)

    python make_pack.py --variant benchmark/formula/onnx/w8 --yml <inference.yml> --out benchmark/formula/pack/w8
"""
import argparse, hashlib, json, pathlib, shutil
import yaml

ap = argparse.ArgumentParser(); ap.add_argument('--variant', required=True); ap.add_argument('--yml', required=True); ap.add_argument('--out', required=True)
a = ap.parse_args()
out = pathlib.Path(a.out); out.mkdir(parents=True, exist_ok=True)
shutil.copy(pathlib.Path(a.variant) / 'encoder.onnx', out / 'ppfn-encoder.onnx')
shutil.copy(pathlib.Path(a.variant) / 'step.onnx', out / 'ppfn-step.onnx')
tok = yaml.safe_load(open(a.yml, encoding='utf-8'))['PostProcess']['character_dict']['fast_tokenizer_file']
vocab = tok['model']['vocab']
pieces = [None] * len(vocab)
for piece, i in vocab.items(): pieces[i] = piece
for t in tok.get('added_tokens', []): pieces[t['id']] = t['content']
assert None not in pieces and len(pieces) == 50000
special = sorted(t['id'] for t in tok.get('added_tokens', []) if t.get('special'))
(out / 'ppfn-tokens.json').write_text(json.dumps({'model': 'PP-FormulaNet_plus-S', 'tokens': pieces, 'special': special}, ensure_ascii=False, separators=(',', ':')), encoding='utf-8')
manifest = []
for name in ('ppfn-encoder.onnx', 'ppfn-step.onnx', 'ppfn-tokens.json'):
    data = (out / name).read_bytes()
    manifest.append({'name': name, 'size': len(data), 'sha256': hashlib.sha256(data).hexdigest()})
(out / 'ppfn-manifest.json').write_text(json.dumps(manifest, indent=1), encoding='utf-8')
for m in manifest: print(m['name'], round(m['size'] / 1e6, 2), 'MB', m['sha256'][:16])
print('total', round(sum(m['size'] for m in manifest) / 1e6, 1), 'MB')
