# Bundled offline receipt recognition

PlayAuto uses the unmodified upstream artifacts below. The runtime does not require network access, an account or paid APIs. The language models are bundled under `assets/tessdata` and installed on first OCR use into the application's private `noBackupFilesDir`.

| Artifact | Source | License |
|---|---|---|
| Tesseract4Android Standard 4.9.0 | [Upstream release source](https://github.com/adaptech-cz/Tesseract4Android/tree/4.9.0), [JitPack artifact](https://jitpack.io/cz/adaptech/tesseract4android/tesseract4android/4.9.0/tesseract4android-4.9.0.aar) | Apache 2.0 (`Tesseract4Android-LICENSE`) |
| Tesseract OCR 5.5.1 | [Upstream](https://github.com/tesseract-ocr/tesseract/tree/5.5.1) | Apache 2.0 (`Tesseract-LICENSE`) |
| Leptonica 1.85.0 | [Upstream](https://github.com/DanBloomberg/leptonica/tree/1.85.0) | BSD-style (`Leptonica-LICENSE`) |
| libjpeg 9f | [Upstream](https://www.ijg.org/files/jpegsrc.v9f.tar.gz) | IJG terms (`libjpeg-README`) |
| libpng 1.6.48 | [Upstream](https://github.com/pnggroup/libpng/tree/v1.6.48) | PNG reference library license (`libpng-LICENSE`) |
| `ukr.traineddata`, `eng.traineddata` (tessdata_fast 4.1.0) | [Upstream release](https://github.com/tesseract-ocr/tessdata_fast/tree/4.1.0), [language support](https://tesseract-ocr.github.io/tessdoc/Data-Files-in-different-versions.html) | Apache 2.0 (`tessdata_fast-LICENSE`) |

This software is based in part on the work of the Independent JPEG Group.

SHA-256 of upstream artifacts retrieved on 2026-12-07:

```text
bce5d6413a1a5ae3d7240033fbbc851ba3217d0a08d9769400e17a077f42cb2a  tesseract4android-4.9.0.aar
d59e53e2bded32f4445f124b4b00240fcac7e8044c003ab822ccb94f0b3db59b  ukr.traineddata
7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2  eng.traineddata
```

The dependency supports Android API 21+ and packages arm64-v8a, armeabi-v7a, x86 and x86_64. The app's minimum SDK remains 29. The single-threaded Standard variant and `tessdata_fast` integer LSTM models bound concurrent native processing and package size. `LocalReceiptOcr` executes on an I/O dispatcher, serializes recognition across instances and scales decoded images to no more than 4 megapixels / 4096 pixels per edge. OCR proposals remain subject to manual confirmation.
