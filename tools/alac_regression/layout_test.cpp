// ALAC 24bit 样本布局回归测试（host 端，纯逻辑，不依赖编码器）
//
// 背景（5.4.3 修复的 bug）：
//   Apple ALACDecoder 对 20/24bit 输出的是「每样本 3 字节 packed 交错流」
//   （matrix_dec.c 的 copyPredictorTo20/24，op += stride*3），不是 int32。
//   5.4.2 及之前误按 int32 读（pcm32[i] >> 8），样本边界错位导致 24bit 播放为噪声。
//
// 本测试忠实复刻 Apple 库写入布局，再分别用「旧读法」和「新读法」读回：
//   - 新读法（3 字节 packed + 符号扩展）必须零误差
//   - 旧读法（int32 >> 8）必须产生显著误差（防止有人改回去）
//
// 编译运行：
//   g++ -O2 -Wall layout_test.cpp -o layout_test && ./layout_test
//   期望输出 NEW_READER_PASS 且 OLD_READER_IS_WRONG，退出码 0。
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <cstdlib>
#include <vector>

// 小端机器上 matrix_dec.c 定义 LBYTE=0 / MBYTE=1 / HBYTE=2。
// Apple copyPredictorTo24 写：op[2]=val>>16, op[1]=val>>8, op[0]=val。
static void appleWrite24(uint8_t *op, int32_t val) {
    op[2] = (uint8_t)((val >> 16) & 0xff);
    op[1] = (uint8_t)((val >> 8) & 0xff);
    op[0] = (uint8_t)((val >> 0) & 0xff);
}

// 新读法：与 builtin_decoder.cpp decodeAlacFrame 的 bits<=24 分支一致。
static int32_t readNew(const uint8_t *base, int i) {
    const uint8_t *s = base + (size_t)i * 3;
    int32_t v = (int32_t)s[0] | ((int32_t)s[1] << 8) | ((int32_t)s[2] << 16);
    if (v & 0x800000) v |= 0xFF000000;   // 24 -> 32 符号扩展
    return v;
}

// 旧读法（错误）：把 3 字节 packed 流当 int32 数组读再 >>8。
static int32_t readOld(const uint8_t *base, int i) {
    int32_t v;
    memcpy(&v, base + (size_t)i * 4, 4);
    return v >> 8;
}

int main() {
    const int N = 256, CH = 2;
    std::vector<int32_t> ref((size_t)N * CH);
    for (int i = 0; i < N; ++i) {
        ref[i * 2 + 0] = (int32_t)((i % 2 ? 1 : -1) * (4000000 + (i % 100) * 30000));
        ref[i * 2 + 1] = (int32_t)((i % 2 ? -1 : 1) * (2000000 + (i % 100) * 15000));
    }

    // 交错 packed：每声道起始偏移 channel*3，逐样本步进 CH*3（与 Apple 库一致）
    std::vector<uint8_t> buf((size_t)N * CH * 3 + 16, 0);
    for (int c = 0; c < CH; ++c) {
        uint8_t *op = buf.data() + c * 3;
        for (int j = 0; j < N; ++j) {
            appleWrite24(op, ref[j * CH + c]);
            op += CH * 3;
        }
    }

    double errNew = 0, errOld = 0;
    for (int i = 0; i < N * CH; ++i) {
        errNew += std::fabs((double)readNew(buf.data(), i) - ref[i]);
        errOld += std::fabs((double)readOld(buf.data(), i) - ref[i]);
    }
    printf("新读法(3字节packed)累计误差 = %.0f\n", errNew);
    printf("旧读法(int32>>8)累计误差   = %.0f\n", errOld);

    if (errNew != 0) {
        printf("FAIL: 新读法未能零误差还原\n");
        return 1;
    }
    if (errOld < ref.size() * 100000.0) {
        printf("FAIL: 旧读法误差不够大，测试数据不足以暴露 bug\n");
        return 2;
    }
    printf("NEW_READER_PASS\nOLD_READER_IS_WRONG\n");
    return 0;
}
