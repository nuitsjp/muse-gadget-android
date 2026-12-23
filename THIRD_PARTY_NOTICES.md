# Third-party notices

The Kotlin library, JNI bridges and build tooling incorporate adaptations of
[echo-muse](https://github.com/nuitsjp/echo-muse), copyright (c) 2026 Atsushi Nakamura,
under the [MIT License](LICENSE). Each AAR includes notices under
`assets/muse-gadget-android/<module>/`. The license files below are in
`licenses/` in this repository and beside this document in the respective AAR.

## Meta Muse Gadget SDK

Copyright (c) Meta Platforms, Inc. and affiliates.
[meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk) is distributed
under the Apache License 2.0 (see `Apache-2.0.txt`). Android adaptations include
BLE pairing, Device API, Noise, Link, command validation, chat handling, RTC
and the wake-word runner. Linux host commands and device administration are omitted.
The conformance tests include copies of `link_pairing_v5.json` and
`vm-select-v1.json`. Other test vectors are read from the checked-out SDK
during verification and are not packaged into the AARs.

## media-rtc

`libmuse_opus.so` for armeabi-v7a and arm64-v8a incorporates
[Xiph.Org Opus 1.5.2](https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz).
See `media-rtc/Opus.txt` for its BSD 3-Clause terms, copyright notices and
patent license references.

## wakeword

`libmuse_wakeword.so` for armeabi-v7a and arm64-v8a incorporates the SDK's
runner, resampler and unmodified `hey_muse.pte`. See
`wakeword/ATTRIBUTION.md` for the model training data credits.

* [ExecuTorch](https://github.com/pytorch/executorch) 1.6.0-dev.20261112
  (ESP Component Registry) with [PyTorch 2.14.0](https://github.com/pytorch/pytorch/blob/v2.14.0/LICENSE)
  c10 headers, BSD 3-Clause. See `wakeword/ExecuTorch.txt`,
  `wakeword/PyTorch.txt`, `wakeword/LLVM.txt` (Apache-2.0 with LLVM
  exceptions and University of Illinois/NCSA), and `wakeword/musl.txt` (MIT).
* FlatBuffers headers, copyright Google Inc., Apache-2.0.
* [ESP-NN](https://github.com/espressif/esp-nn) 1.5.0,
  copyright Espressif Systems (Shanghai) CO LTD, Apache-2.0.
* [ESPHome esp-micro-speech-features](https://github.com/esphome/esp-micro-speech-features)
  1.2.3, including TensorFlow Lite Microfrontend, copyright 2018 The TensorFlow
  Authors, modifications copyright 2024 Kevin Ahrendt, Apache-2.0.
* Kiss FFT in the speech frontend, copyright 2003-2010 and 2003-2004
  Mark Borgerding, BSD 3-Clause. See `wakeword/KissFFT.txt`.
* The NDK C++ runtime is statically linked. See the LLVM terms in `wakeword/LLVM.txt`.

## Maven dependencies

Kotlin standard library, kotlinx.coroutines, Gson, OkHttp and Okio (Apache-2.0)
and Bouncy Castle Provider (Bouncy Castle licence) are resolved by Gradle.
They are not bundled into the three AARs.
