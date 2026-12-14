# ALAC 解码读法回归测试

本目录存放 host 端（x86）可复跑的 ALAC 解码回归测试，**不参与 APK 构建**。

## 背景

- **5.4.2**：修复了 ALAC magic cookie 的字节序 bug（`EndianPortable.c` 补 arm/arm64 分支）。
- **5.4.3**：修复了 24bit 播放为噪声的 bug。Apple `ALACDecoder` 对 20/24bit 输出的是
  **每样本 3 字节 packed 交错流**（`matrix_dec.c: copyPredictorTo20/24`），而
  `builtin_decoder.cpp` 误按 int32 读（`pcm32[i] >> 8`），样本边界完全错位 → 噪声。
  16bit（int16）和 32bit（int32）本身是定长，未受影响。

## 测试 1：布局回归（layout_test.cpp）

纯逻辑，不依赖编码器，忠实复刻 Apple 库写入布局，验证新读法零误差、旧读法显著错误。

```bash
cd tools/alac_regression
g++ -O2 -Wall layout_test.cpp -o layout_test && ./layout_test
```

期望输出：`NEW_READER_PASS` / `OLD_READER_IS_WRONG`，退出码 0。

## 测试 2：真实解码器端到端（需要 ALAC 编码器 object 文件）

用真实 Apple 编码器 → 解码器 → `decodeAlacFrame` 同款读法规避 round-trip。
编码器源码在 `alac-master/codec/`，历史编译产物在临时目录，属一次性验证手段；
日常回归跑测试 1 即可。

## 何时重跑

只要改动以下任一文件，必须重跑测试 1：

- `app/src/main/cpp/builtin_decoder.cpp`（`decodeAlacFrame`）
- `app/src/main/cpp/third_party/alac/`（解码器库）

## 真机验证不可替代

host 测试只能验证「读法逻辑」。字节序、AudioTrack 输出、实际听感仍需在 arm 真机上
用 `test_alac_24bit_48k.m4a` / `test_alac_16bit_44k1.m4a` 验证。
