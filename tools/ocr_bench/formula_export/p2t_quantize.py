"""Dynamic int8 (MatMul weights, per channel) for the KV-cache pix2text-mfr files, optionally the encoder too.

    python p2t_quantize.py --kv <fp32 dir> --out <dir> [--encoder <encoder_model.onnx>]
"""
import argparse, pathlib, shutil
from onnxruntime.quantization import QuantType, quantize_dynamic

ap = argparse.ArgumentParser()
ap.add_argument('--kv', required=True); ap.add_argument('--out', required=True); ap.add_argument('--encoder')
ap.add_argument('--per-channel', action='store_true')
a = ap.parse_args()
out = pathlib.Path(a.out); out.mkdir(parents=True, exist_ok=True)
jobs = [(pathlib.Path(a.kv) / n, out / n) for n in ('p2t-cross.onnx', 'p2t-step.onnx')]
if a.encoder: jobs.append((pathlib.Path(a.encoder), out / 'encoder_model.onnx'))
for src, dst in jobs:
    quantize_dynamic(str(src), str(dst), op_types_to_quantize=['MatMul'], weight_type=QuantType.QInt8,
                     per_channel=a.per_channel, extra_options={'MatMulConstBOnly': True})
    print(dst.name, round(dst.stat().st_size / 1e6, 1), 'MB')
