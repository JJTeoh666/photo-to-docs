# PP-FormulaNet_plus-S export (plan.md Phase 2)

Turns PaddleOCR's **PP-FormulaNet_plus-S** (Apache-2.0, [Hugging Face](https://huggingface.co/PaddlePaddle/PP-FormulaNet_plus-S), revision `3d46f557e3a1752f4bf81202395af3b5ecfadfd2`) into the three files the app's `FormulaNetModel` reads. Nothing here is published: where the exported files are hosted is still undecided (plan.md §10 #2), and they must never go to the main repository's `/releases/latest` (the in-app updater reads it).

Work in the git-ignored `benchmark/formula/` folder. Downloads get their own folder; these scripts stay here.

## Tools

Use Python 3.12, because paddle2onnx 2.1 has no wheels for 3.13. PaddlePaddle 3.3 breaks paddle2onnx's DLL on Windows, so pin 3.1.1:

```powershell
uv venv --python 3.12 benchmark\formula\venv
$env:VIRTUAL_ENV = "$PWD\benchmark\formula\venv"; uv pip install paddlepaddle==3.1.1 paddle2onnx==2.1.0 onnxruntime onnx pyyaml ml_dtypes onnx_ir sympy
```

The model files are `inference.json`, `inference.pdiparams` (257 MB, SHA-256 `e464f944…069b`) and `inference.yml`. Put them in `benchmark\formula\downloads\pp-formulanet-plus-s\`.

## Steps

1. **Export** (the "cheap path"). It produces one graph whose KV-cached decoding (3 tokens per step, at most 1,024 tokens) runs inside an ONNX `Loop`:

   ```powershell
   benchmark\formula\venv\Scripts\paddle2onnx --model_dir benchmark\formula\downloads\pp-formulanet-plus-s --model_filename inference.json --params_filename inference.pdiparams --save_file benchmark\formula\onnx\p2o\model.onnx --opset_version 17
   ```

   ONNX Runtime runs it correctly. The app still needs to stop between tokens (repetition guard, confidence, progress, cancellation), so:
2. **`split_loop.py`** cuts it into `encoder.onnx` and `step.onnx`. The step model is the loop body, unchanged, plus a `token_probs` output (the softmax maximum per new token). The script also folds the embedding's 0/1 padding mask into the table, which removes 77 MB and 19M multiplications per step. `run_split.py --loop model.onnx` checks that the step-by-step tokens match the `Loop` model (69 of 69 benchmark crops matched).
3. **`quantize.py`** builds these variants:
   - `int8`: dynamic int8 for MatMul, Gather and Conv. Its int8 convolutions were 17× slower and less accurate, so it is rejected.
   - `int8mm`: int8 MatMul only.
   - `w8`: `int8mm` plus weight-only int8 convolutions.
   - `nbits`, `w8nbits`: 4-bit output layer and embedding.
4. **`make_pack.py`** writes `ppfn-encoder.onnx`, `ppfn-step.onnx`, `ppfn-tokens.json` (the 50,000 BPE pieces and the special-token ids) and `ppfn-manifest.json` (sizes and SHA-256).
5. **Phone**: `run-phone-benchmark.ps1 -FormulaNet benchmark\formula\pack\<variant> -Extra 'ocrFormulaBackend=pp-formulanet-plus-s'`. The runner copies the files into the app's private `formula-net` folder with `run-as`. The benchmark checks them against the manifest. Add `-RemoveFormulaNet` to delete them afterwards.

## Laptop checks

- `make_crops.py` cuts equation boxes from a run's photos. It skips the app's lighting correction, so for exact phone crops use the benchmark's `-Extra 'ocrDumpCrops=true'`.
- `run_onnx.py` (the `Loop` model) and `run_split.py` read the crops.
- `run_split.py --app-preprocess` uses the app's single-resize preprocessing.
- `compare.py` scores readings against the ground truth with `score.py`'s formula matching.
- `ppfn.py` holds the reference preprocessing and LaTeX clean-up (PaddleOCR `UniMERNetImgDecode`, `UniMERNetTestTransform`, `LatexImageFormat`, `UniMERNetDecode`).

# pix2text-mfr with a KV-cache decoder

pix2text-mfr (MIT, [breezedeus/pix2text-mfr](https://huggingface.co/breezedeus/pix2text-mfr) at revision `bea257edb2653f2ae413b084f2ac0e8299d08df0`, the files the app downloads) publishes only ONNX, and its decoder has no cache. Every new token re-reads the whole sequence. These scripts rebuild the same decoder with a cache. The weights are read out of `decoder_model.onnx`, so no PyTorch is needed. The encoder and the vocabulary are unchanged.

Inputs: the app's `encoder_model.onnx`, `decoder_model.onnx` and `tokenizer.json`. They can be copied from a phone where Formula OCR is installed (`adb exec-out run-as com.jjteo.phototodocs cat files/offline-ocr/formula-encoder/encoder_model.onnx`, `…/formula-tokens/tokenizer.json`; the original `decoder_model.onnx` is only kept on phones upgraded from 1.7.0 without the KV-cache decoder; the SHA-256 must match the app's `resources/ocr/offline-ocr-manifest.json`). Put them in `benchmark\formula\p2t\orig\`.

1. **`p2t_kv.py`** writes two models:
   - `p2t-cross.onnx` (4.7 MB): the encoder output to each layer's cross-attention keys and values, once per equation.
   - `p2t-step.onnx` (25.1 MB): one token at a time with the self-attention cache. It outputs the next token (argmax), its softmax probability and the grown cache.
   The cache starts as one slot of zeros that attention masks out, so the app never creates an empty tensor.
2. **`p2t_check.py`** compares the step-by-step decoding with the published decoder on the benchmark crops. It checks the greedy tokens and the largest logit difference: 69 of 69 crops were identical, and the logits differed by at most 7.6e-5. With `--skip-full --ref <json> --tokenizer <tokenizer.json>` it compares a variant with an earlier run and writes LaTeX for `compare.py`.
3. **`p2t_quantize.py`** applies dynamic int8 to the MatMul weights:
   - the cross and step models shrink to 1.2 + 7.8 MB;
   - with `--encoder`, the encoder shrinks to 24.0 MB.
4. **`p2t_pack.py`** writes a sideload pack: `p2t-cross.onnx`, `p2t-step.onnx`, an optional `p2t-encoder.onnx` and `p2t-manifest.json` (sizes and SHA-256).
5. **Phone**: run `run-phone-benchmark.ps1 -Pix2TextKv <pack> -Extra 'ocrFormulaBackend=pix2text-mfr-kv'`. Add `-RemovePix2TextKv` to delete the pack afterwards. The app uses the cached decoder whenever a complete pack is in its private `formula-kv` folder ([Pix2TextKv.kt](../../../app/src/main/java/com/jjteo/phototodocs/ai/Pix2TextKv.kt)). The pinned sizes are 0 until hosting is decided, so no user receives it.
