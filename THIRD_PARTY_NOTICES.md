# Third-party notices

The app includes these open-source components. Versions are pinned in the Gradle and npm lock files.

| Component | License | Use |
| --- | --- | --- |
| AndroidX, Jetpack Compose, WorkManager | Apache-2.0 | Native UI, lifecycle, file sharing, local WebView assets and resumable model downloads |
| Kotlin and kotlinx.coroutines | Apache-2.0 | Application code and background work |
| ONNX Runtime 1.32.0 | MIT | Offline text, equation-region and mathematical formula recognition |
| Google LiteRT-LM | Apache-2.0 | On-device text and image model inference |
| KaTeX 0.19.1 | MIT | Offline equation preview and MathML generation |
| mathml2omml 0.5.0 | LGPL-3.0-or-later | MathML to editable Office Math conversion |
| @xmldom/xmldom 0.9.12 | MIT | Validate and normalize equation XML before Word export |
| Manrope | SIL Open Font License 1.1 | Bundled offline interface typeface; license in app assets |
| OkHttp 4.12.0 and Okio | Apache-2.0 | HTTPS requests, cancellation, and streamed ChatGPT and Gemini responses |
| Nimbus JOSE + JWT 10.10 | Apache-2.0 | OpenAI ID-token signature and claim verification |

KaTeX and mathml2omml notices are packaged in `app/src/main/assets/licenses/`. The corresponding mathml2omml source, published build metadata, and license are supplied in `web/vendor-sources/mathml2omml/`, including the upstream source files used to produce the published package. The application's use of this library is in `web/src/preview.js`; rebuilding is documented in `web/build.mjs`, `web/package.json`, and the npm lock file.

To replace or modify mathml2omml, install a compatible local replacement in `web/`, run `npm run build`, and rebuild the APK. There is no production signing restriction in this personal debug build; the source can be rebuilt and installed with your own development key. Retain the notices and corresponding source when redistributing this component.

Google ML Kit Text Recognition is distributed under [Google's ML Kit terms](https://developers.google.com/ml-kit/terms). Its bundled recognition model is used for on-device printed text OCR.

Gemma model weights are downloaded separately and are not included in the APK. The selected [Gemma 4 E2B deployment artifact](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) is marked Apache-2.0. The setup screen identifies this model and its source.

Other transitive libraries retain their respective licenses; dependency metadata is available through `./gradlew :app:dependencies`.

The Apache License 2.0 text for the Apache-licensed dependencies, including OkHttp/Okio and Nimbus JOSE + JWT, is included in `app/src/main/assets/licenses/Apache-2.0.txt`.

Qwen3.5 2B and 0.8B model weights are optional separate downloads under Apache-2.0. Upstream models: [Qwen3.5-2B](https://huggingface.co/Qwen/Qwen3.5-2B), [Qwen3.5-0.8B](https://huggingface.co/Qwen/Qwen3.5-0.8B). The app uses pinned vision-enabled INT8 conversions from [LiteRT Community 2B](https://huggingface.co/litert-community/Qwen3.5-2B) and [0.8B](https://huggingface.co/litert-community/Qwen3.5-0.8B). Bundled attribution is in `licenses/Qwen-models-NOTICE.txt`; the full Apache-2.0 text is bundled. Weights are excluded from the APK and source archive.

Pix2Text MFR v1 encoder, decoder and tokenizer are optional pinned downloads from [breezedeus/pix2text-mfr](https://huggingface.co/breezedeus/pix2text-mfr), whose model card declares MIT. The app downloads the upstream encoder and tokenizer, plus a key/value-cache re-export of the same decoder (`p2t-cross.onnx`, `p2t-step.onnx`) from [jjteoh01/pix2text-mfr-kv](https://huggingface.co/jjteoh01/pix2text-mfr-kv). That export is made from the upstream decoder weights without retraining, is redistributed under the same MIT licence, and credits Breezedeus. Phones that installed the original decoder keep it as a fallback. Project attribution, MIT text and ONNX Runtime MIT text are bundled in `licenses/FormulaOCR-NOTICE.txt`, `licenses/Pix2Text-LICENSE.txt`, and `licenses/ONNXRuntime-LICENSE.txt`. Weights are excluded from the APK and source archive.

Mixed-page OCR optionally downloads the official [PP-OCRv6 Small detector](https://huggingface.co/PaddlePaddle/PP-OCRv6_small_det_onnx), [PP-OCRv6 Small recogniser and character dictionary](https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx), whose model cards declare Apache-2.0, plus the [Pix2Text formula detector](https://huggingface.co/breezedeus/pix2text-mfd). The formula detector's model card declares MIT, while its pinned ONNX metadata declares AGPL-3.0 and credits Ultralytics; these conflicting upstream declarations are recorded, not resolved into a blanket MIT claim. Attribution and pinned file identities are bundled in `licenses/MixedOCR-NOTICE.txt`, alongside existing Apache/MIT texts and the official `licenses/AGPL-3.0.txt`. The app uses independent Kotlin inference code without adding Python or Ultralytics runtime dependencies. None of these model weights are bundled or redistributed in the APK/source archive. Clarify the detector's upstream license before separately redistributing its weights.

The optional Page layout download adds the official [PP-DocLayoutV3](https://huggingface.co/PaddlePaddle/PP-DocLayoutV3_onnx) layout model and the [PP-LCNet page-orientation model](https://huggingface.co/PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx), both declared Apache-2.0 on their model cards. Pinned revisions, sizes and SHA-256 hashes are in `licenses/MixedOCR-NOTICE.txt`. They are downloaded only on request and are not bundled in the APK or source archive.

The optional Gemini provider calls Google's Gemini API (`generativelanguage.googleapis.com`) directly with the user's own API key. No Google SDK or other code is added; use of the service is governed by the [Gemini API terms](https://ai.google.dev/gemini-api/terms) between the user and Google.
