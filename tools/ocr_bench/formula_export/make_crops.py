"""Cuts the equation boxes of one benchmark run out of the benchmark photos, for laptop model checks.

The app reads boxes on its upright working photo (EXIF applied, at most 2800 px); the same is done here, without the
app's lighting correction, so crops are close to, not identical with, what the phone sees.

    python make_crops.py --pages benchmark/pages --run benchmark/results/<run> --variant nolayout --out benchmark/formula/crops
"""
import argparse, json, pathlib
from PIL import Image, ImageOps

ap = argparse.ArgumentParser()
ap.add_argument('--pages', required=True); ap.add_argument('--run', required=True)
ap.add_argument('--variant', default='nolayout'); ap.add_argument('--out', required=True)
a = ap.parse_args()
out = pathlib.Path(a.out); out.mkdir(parents=True, exist_ok=True)
index = []
for result in sorted(pathlib.Path(a.run).glob(f'*.{a.variant}.json')):
    data = json.loads(result.read_text(encoding='utf-8'))
    page = data['page']
    photo = next(p for p in pathlib.Path(a.pages).iterdir() if p.stem == page and p.suffix.lower() in ('.jpg', '.jpeg', '.png', '.webp'))
    image = ImageOps.exif_transpose(Image.open(photo)).convert('RGB')
    scale = min(1.0, 2800 / max(image.size))
    if scale < 1: image = image.resize((round(image.width * scale), round(image.height * scale)), Image.LANCZOS)
    for n, f in enumerate(f for f in data['draft']['formulas'] if not f['keepAsImage']):
        l, t, r, b = f['bounds']
        w, h = image.size
        # mixedPaddedCrop's first read: 8% of the box height, 6-12 px.
        pad = round(min(12, max(6, 0.08 * (b - t) * h)))  # mixedPaddedCrop
        box = (max(0, round(l * w) - pad), max(0, round(t * h) - pad), min(w, round(r * w) + pad), min(h, round(b * h) + pad))
        name = f'{page}-eq{n}.png'
        image.crop(box).save(out / name)
        index.append({'crop': name, 'page': page, 'eq': n, 'area': (r - l) * (b - t), 'mfr': f['latex'], 'error': f['error']})
(out / 'index.json').write_text(json.dumps(index, indent=1), encoding='utf-8')
print(len(index), 'crops')
