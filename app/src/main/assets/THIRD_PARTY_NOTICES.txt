# Third-party notices

SkeuoMusic itself is MIT licensed (see `LICENSE`). The release APK also contains
the following third-party components:

| Component | Location | License |
|---|---|---|
| Apple ALAC decoder | `app/src/main/cpp/third_party/alac/` | Apache License 2.0 |
| stb_vorbis | `app/src/main/cpp/third_party/stb_vorbis.c` | Public domain / MIT (dual) |
| minimp3 | `app/src/main/cpp/third_party/minimp3.h` | CC0 1.0 |
| dr_wav | `app/src/main/cpp/third_party/dr_wav.h` | Public domain / MIT-0 |
| Kotlin standard library | runtime | Apache License 2.0 |

The Apache-2.0 and MIT license texts are available at:

- https://www.apache.org/licenses/LICENSE-2.0
- https://opensource.org/licenses/MIT

This project does not ship any third-party UI framework, network stack, or
image loader; all app code outside `third_party/` is original.
