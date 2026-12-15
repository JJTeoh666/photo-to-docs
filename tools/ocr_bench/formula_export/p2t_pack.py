"""Writes a sideload pack for the app's KV-cache pix2text-mfr backend (Pix2TextKv.kt):
p2t-cross.onnx, p2t-step.onnx, optionally p2t-encoder.onnx (else the app uses its downloaded encoder_model.onnx), and
p2t-manifest.json with each file's size and SHA-256.

    python p2t_pack.py --kv <dir with p2t-cross/step.onnx> [--encoder <encoder .onnx>] --out <pack dir>
"""
import argparse, hashlib, json, pathlib, shutil

ap = argparse.ArgumentParser()
ap.add_argument('--kv', required=True); ap.add_argument('--encoder'); ap.add_argument('--out', required=True)
a = ap.parse_args()
out = pathlib.Path(a.out)
if out.exists(): shutil.rmtree(out)
out.mkdir(parents=True)
files = [(pathlib.Path(a.kv) / 'p2t-cross.onnx', 'p2t-cross.onnx'), (pathlib.Path(a.kv) / 'p2t-step.onnx', 'p2t-step.onnx')]
if a.encoder: files.append((pathlib.Path(a.encoder), 'p2t-encoder.onnx'))
manifest = []
for src, name in files:
    shutil.copyfile(src, out / name)
    data = (out / name).read_bytes()
    manifest.append({'name': name, 'size': len(data), 'sha256': hashlib.sha256(data).hexdigest()})
(out / 'p2t-manifest.json').write_text(json.dumps(manifest, indent=1), encoding='utf-8')
for m in manifest: print(f"{m['name']:18s} {m['size'] / 1e6:6.1f} MB {m['sha256']}")
