"""PP-FormulaNet_plus-S preprocessing and decoding, matching PaddleOCR's UniMERNetImgDecode, UniMERNetTestTransform,
LatexImageFormat and UniMERNetDecode (is_infer=True). Shared by the export checks; the app's Kotlin port mirrors it."""
import json, re
import numpy as np
from PIL import Image, ImageOps

SIZE = 384
MEAN, STD = 0.7931, 0.1738


def crop_margin(img):
    data = np.asarray(img.convert('L')).astype(np.uint8)
    lo, hi = int(data.min()), int(data.max())
    if lo == hi: return img
    norm = (data - lo) / (hi - lo) * 255
    ys, xs = np.nonzero(norm < 200)
    if len(xs) == 0: return img
    a, b, w, h = xs.min(), ys.min(), xs.max() - xs.min() + 1, ys.max() - ys.min() + 1
    if max(w, h) / min(w, h) > 200: return img
    return img.crop((a, b, a + w, b + h))


def preprocess(img):
    """Returns float32 [1, 1, 384, 384]."""
    img = crop_margin(img.convert('RGB'))
    w, h = img.size
    short, long = (w, h) if w <= h else (h, w)
    new_short, new_long = SIZE, int(SIZE * long / short)
    nw, nh = (new_short, new_long) if w <= h else (new_long, new_short)
    img = img.resize((nw, nh), resample=Image.BILINEAR)
    img.thumbnail((SIZE, SIZE))
    dw, dh = SIZE - img.width, SIZE - img.height
    img = ImageOps.expand(img, (dw // 2, dh // 2, dw - dw // 2, dh - dh // 2))  # black padding, as upstream
    rgb = np.asarray(img).astype(np.float32)
    gray = rgb[..., 0] * 0.299 + rgb[..., 1] * 0.587 + rgb[..., 2] * 0.114  # albumentations ToGray (cv2 RGB2GRAY)
    gray = np.round(gray)  # cv2 returns uint8
    x = (gray / 255.0 - MEAN) / STD
    return x[None, None].astype(np.float32)


class Tokenizer:
    def __init__(self, inference_yml):
        import yaml
        cfg = yaml.safe_load(open(inference_yml, encoding='utf-8'))
        tok = cfg['PostProcess']['character_dict']['fast_tokenizer_file']
        self.vocab = {i: p for p, i in tok['model']['vocab'].items()}
        for t in tok.get('added_tokens', []): self.vocab[t['id']] = t['content']
        self.special = {t['id'] for t in tok.get('added_tokens', []) if t.get('special')}
        bs = list(range(33, 127)) + list(range(161, 173)) + list(range(174, 256))
        cs = bs[:]; n = 0
        for b in range(256):
            if b not in bs: bs.append(b); cs.append(256 + n); n += 1
        self.byte = {chr(c): b for b, c in zip(bs, cs)}
        self.raw = tok

    def decode(self, ids):
        out = bytearray()
        for i in ids:
            i = int(i)
            if i == 2: break
            if i in self.special: continue
            for ch in self.vocab[i]: out.append(self.byte[ch])
        return out.decode('utf-8', errors='replace')


def normalize_infer(s):
    text_reg = r"(\\(operatorname|mathrm|text|mathbf)\s?\*? {.*?})"
    letter = "[a-zA-Z]"; noletter = r"[\W_^\d]"
    names = []
    for x in re.findall(text_reg, s):
        pattern = r"(\\[a-zA-Z]+)\s(?=\w)|\\[a-zA-Z]+\s(?=})"
        for m in re.findall(pattern, x[0]):
            if m not in ["\\operatorname", "\\mathrm", "\\text", "\\mathbf"] and m.strip() != "":
                s = s.replace(m, m + "XXXXXXX"); s = s.replace(" ", ""); names.append(s)
    if names: s = re.sub(text_reg, lambda match: str(names.pop(0)), s)
    news = s
    while True:
        s = news
        news = re.sub(r"(?!\\ )(%s)\s+?(%s)" % (noletter, noletter), r"\1\2", s)
        news = re.sub(r"(?!\\ )(%s)\s+?(%s)" % (noletter, letter), r"\1\2", news)
        news = re.sub(r"(%s)\s+?(%s)" % (letter, noletter), r"\1\2", news)
        if news == s: break
    return s.replace("XXXXXXX", " ")


def postprocess(text):
    text = re.sub(r"\\text\s*{\s*([^}]*?[\u4e00-\u9fff]+[^}]*?)\s*}", lambda m: m.group(1), text).replace('"', '')
    return normalize_infer(text)


def preprocess_app(img):
    """The app's version (FormulaNet.kt formulaNetPlanes): one triangle-filter resize straight to the final size."""
    img = img.convert('RGB')
    arr = np.asarray(img).astype(np.int32)
    grey = (arr[..., 0] * 299 + arr[..., 1] * 587 + arr[..., 2] * 114) // 1000
    lo, hi = grey.min(), grey.max()
    if lo != hi:
        ys, xs = np.nonzero((grey - lo) / (hi - lo) * 255 < 200)
        if len(xs):
            w, h = xs.max() - xs.min() + 1, ys.max() - ys.min() + 1
            if max(w, h) / min(w, h) <= 200: img = img.crop((xs.min(), ys.min(), xs.min() + w, ys.min() + h))
    scale = min(SIZE / img.width, SIZE / img.height)
    nw, nh = max(1, min(SIZE, int(img.width * scale))), max(1, min(SIZE, int(img.height * scale)))
    img = img.resize((nw, nh), resample=Image.BILINEAR)
    rgb = np.asarray(img).astype(np.int64)
    g = (rgb[..., 0] * 4899 + rgb[..., 1] * 9617 + rgb[..., 2] * 1868 + 8192) >> 14
    out = np.full((SIZE, SIZE), (0 / 255 - MEAN) / STD, dtype=np.float32)
    top, left = (SIZE - nh) // 2, (SIZE - nw) // 2
    out[top:top + nh, left:left + nw] = (g / 255.0 - MEAN) / STD
    return out[None, None].astype(np.float32)
