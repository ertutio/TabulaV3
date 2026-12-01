# PP-OCRv5 Mobile Android experiment sources

This candidate uses the official PaddleOCR Android example's DB text-line detection and CTC recognition pipeline, with the official Chinese/English PP-OCRv5 mobile detection and recognition ONNX models. The app creates ONNX Runtime sessions with the CPU provider and four intra-op threads. The experiment does not change production engine selection.

The vendored Android SDK sources are from [PaddleOCR dab3fe35379033fdcb2d0e9572fac0b36c9a9ebf](https://github.com/PaddlePaddle/PaddleOCR/tree/dab3fe35379033fdcb2d0e9572fac0b36c9a9ebf/deploy/ppocr-android/ppocr-sdk/src/main/java/com/paddle/ocr). The 24 files in the app's experiment source set are byte-for-byte those Git blobs. The Tabula adapter calls the synchronous SDK engine and owns its lifecycle. The SDK's suspend façade and its façade result type are unused. See the [Android deployment instructions](https://github.com/PaddlePaddle/PaddleOCR/blob/dab3fe35379033fdcb2d0e9572fac0b36c9a9ebf/docs/version3.x/inference_deployment/cross_platform/android_deployment.en.md).

## Model inputs

Run the fetcher on the build machine with Bash, curl, GNU-compatible tar and sha256sum.

    bash tools/fetch-ppocr-experiment-models.sh <generated-android-assets-root>

The fetcher verifies the archive and extracted files. It streams only the three listed members and publishes them under the APK asset directory ppocr-experiment/models. The Android OCR sessions read the models directly from the packaged assets. No files are downloaded or extracted to Android storage when the candidate runs.

| Official input | Bytes | SHA-256 |
| --- | ---: | --- |
| [Detection archive](https://paddle-model-ecology.bj.bcebos.com/paddlex/official_inference_model/paddle3.0.0/PP-OCRv5_mobile_det_onnx_infer.tar) | 4,843,520 | 781056046c9ed77a15c94681605db6a0f62317c2e9cce6931c71da2478d4bc30 |
| det/inference.onnx | 4,826,518 | a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d |
| [Recognition archive](https://paddle-model-ecology.bj.bcebos.com/paddlex/official_inference_model/paddle3.0.0/PP-OCRv5_mobile_rec_onnx_infer.tar) | 16,701,440 | f7e792bc836f36e7ef895ad47c426d75b0b75b1650caa6d63fe9418441ffba8c |
| rec/inference.onnx | 16,534,782 | da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092 |
| rec/inference.yml (also contains character_dict) | 148,345 | 5dfeb2777f6d0db8177d8128a8acfcf6e6276dc4ac73ea3bf0dc06d6a5e85d8e |

The upstream SDK and PaddlePaddle's PP-OCRv5 mobile [detection](https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_det_onnx) and [recognition](https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec_onnx) models use Apache-2.0. The SDK parses the dictionary from the official recognition configuration, preserving its documented index order.

## Android libraries

The upstream demo POM uses QuickBird OpenCV 4.5.3. On the API 36 x86_64 emulator, that AAR installed but failed to load because its libopencv_java4.so requires the unresolved __lttf2 symbol. This experiment keeps the same PaddleOCR sources, ONNX Runtime and models, and uses the [official OpenCV Android AAR](https://opencv.org/opencv4android-usage-models/). See the [first offline smoke evidence](https://github.com/ertutio/TabulaV3/actions/runs/46675978938/artifacts/15503882460).

| Maven AAR | License | Bytes | SHA-256 |
| --- | --- | ---: | --- |
| [com.microsoft.onnxruntime:onnxruntime-android:1.21.1](https://central.sonatype.com/artifact/com.microsoft.onnxruntime/onnxruntime-android/1.21.1) | MIT | 27,944,395 | 30e594a4b9246fe3ca25768570e90f71e6d33ceb7b7dd72f92dcd7c267611d3f |
| [org.opencv:opencv:4.12.0](https://central.sonatype.com/artifact/org.opencv/opencv/4.12.0) | Apache-2.0 | 117,745,028 | f71846a313388d9da667a59be1e921669fcf792d1ba264b3898253ca789bc3f0 |

The SHA-256 values were computed over the downloaded AAR bytes from the Aliyun Maven Central mirror. Both AARs contain JNI binaries for arm64-v8a, armeabi-v7a, x86 and x86_64. ONNX Runtime supplies libonnxruntime.so and libonnxruntime4j_jni.so. OpenCV supplies libopencv_java4.so and libc++_shared.so. The existing Tesseract4Android 4.8.0 AAR has no shared object with a colliding filename. License texts are packaged in ppocr-experiment/licenses. The [ONNX Runtime license](https://github.com/microsoft/onnxruntime/blob/v1.21.1/LICENSE), [ONNX Runtime third-party notices](https://github.com/microsoft/onnxruntime/blob/v1.21.1/ThirdPartyNotices.txt) and [OpenCV license](https://github.com/opencv/opencv/blob/4.12.0/LICENSE) come from their corresponding upstream versions.

The adapter passes all nonblank decoded lines to the existing protection rules. It supplies the lowest decoded line confidence, with blank or invalid-confidence lines treated as zero. This keeps a weak line from being masked by a strong average and allows the existing protection checks to inspect any available text. Empty recognition and engine failures retain the existing conservative result categories. Trace logs record initialization and extraction timings, counts and result states.
