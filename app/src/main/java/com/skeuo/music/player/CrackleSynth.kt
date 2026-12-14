package com.skeuo.music.player

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/**
 * 唱片表面噪声合成器：擦洗时那种"沙…啪、噼啪"的实时爆豆声。
 *
 * 为什么不采样一段循环音效：
 *  · 循环素材几十 KB，会破坏"零依赖、~170KB"的包体目标；
 *  · 更重要的是**要跟着手走**——擦得快爆豆就密、擦得慢就稀，循环音频做不到。
 *
 * 所以这里做纯合成：高通白噪（唱片底噪）+ 泊松分布的爆豆脉冲（灰尘/划痕）
 * + 随速度变调的摩擦音 + 低频隆隆声。纯函数、无 Android 依赖，便于单测。
 */
class CrackleSynth(seed: Long = 0x5EED_1A7EL) {

    private val rnd = Random(seed)

    /** 平滑后的擦洗速度（0 = 静止，1 = 快速回转） */
    private var speed = 0f

    /** 当前爆豆的包络与衰减系数 */
    private var env = 0f
    private var envDecay = 0.998f
    private var polarity = 1f

    /** 高通/低通状态 */
    private var hpPrev = 0f
    private var hpOut = 0f

    /** 摩擦音与隆隆声的相位 */
    private var rubPhase = 0.0
    private var rubPhase2 = 0.0
    private var rumblePhase = 0.0

    /** 放针/抬针时的一次性闷响 */
    private var thumpEnv = 0f

    fun reset() {
        speed = 0f
        env = 0f
        thumpEnv = 0f
        hpPrev = 0f
        hpOut = 0f
    }

    /** 手动触发一次爆豆（放针、抬针、松手落针） */
    fun pop(strength: Float) {
        val s = strength.coerceIn(0f, 1f)
        env = s
        envDecay = 0.9992f
        thumpEnv = s * 0.9f
        polarity = if (rnd.nextBoolean()) 1f else -1f
    }

    /**
     * 生成 [frames] 个单声道 16bit 采样。
     *
     * @param degPerSec 手指带动唱片的角速度（度/秒），带符号；内部取绝对值
     * @param rate 输出采样率（与当前输出流一致，避免变调）
     */
    fun render(out: ShortArray, frames: Int, degPerSec: Float, rate: Int) {
        if (frames <= 0) return
        val sr = if (rate > 0) rate else 48000
        // 720°/s ≈ 每秒两圈，作为"满速"刻度
        val target = (abs(degPerSec) / 720f).coerceIn(0f, 1f)
        // 约 12ms 时间常数：手一快声音立刻变密，不会拖泥带水
        val k = 1f - kotlin.math.exp(-1f / (0.012f * sr))
        val popRate = 9f + 420f * target          // 每秒爆豆次数
        val popChance = popRate / sr
        val dt = 1.0 / sr

        for (i in 0 until frames) {
            speed += (target - speed) * k
            val sp = speed

            // ---- 底噪：白噪过高通，像针尖蹭过沟槽的沙沙声 ----
            val white = rnd.nextFloat() * 2f - 1f
            hpOut = white - hpPrev + 0.92f * hpOut
            hpPrev = white

            var v = hpOut * (0.006f + 0.055f * sp)

            // ---- 爆豆：随机脉冲 + 指数衰减，快擦时又密又响 ----
            if (rnd.nextFloat() < popChance) {
                env = (0.12f + 0.88f * rnd.nextFloat()) * (0.04f + 0.96f * sp)
                // 衰减到 e^-1 约 0.6~2.4ms，个别划痕更长
                val tauMs = 0.6f + rnd.nextFloat() * 1.8f
                envDecay = kotlin.math.exp(-1f / (tauMs * 0.001f * sr)).coerceIn(0.9f, 0.9995f)
                polarity = if (rnd.nextBoolean()) 1f else -1f
            }
            if (env > 0.0004f) {
                // 起音第一下更"脆"：叠一个交替符号的高频分量
                v += polarity * env * (0.85f + 0.3f * (env * 3f).coerceAtMost(1f))
                env *= envDecay
            }

            // ---- 摩擦音：随速度升高音调的窄带噪声（像手蹭盘面 + 针尖啸叫） ----
            if (sp > 0.02f) {
                val f = 110.0 + 340.0 * sp
                rubPhase += 2.0 * PI * f * dt
                rubPhase2 += 2.0 * PI * (f * 2.71) * dt
                if (rubPhase > 2.0 * PI) rubPhase -= 2.0 * PI
                if (rubPhase2 > 2.0 * PI) rubPhase2 -= 2.0 * PI
                val rub = (sin(rubPhase) * 0.7 + sin(rubPhase2) * 0.3).toFloat()
                v += rub * 0.085f * sp * sp
            }

            // ---- 低频隆隆：转盘与轴承的震动 ----
            if (sp > 0.01f) {
                rumblePhase += 2.0 * PI * (34.0 + 22.0 * sp) * dt
                if (rumblePhase > 2.0 * PI) rumblePhase -= 2.0 * PI
                v += sin(rumblePhase).toFloat() * 0.07f * sp
            }

            // ---- 放针/抬针：一次低沉的"咚" ----
            if (thumpEnv > 0.0005f) {
                rumblePhase += 2.0 * PI * 48.0 * dt
                if (rumblePhase > 2.0 * PI) rumblePhase -= 2.0 * PI
                v += sin(rumblePhase).toFloat() * thumpEnv * 0.5f
                thumpEnv *= 0.9985f
            }

            // 软限幅，避免叠加大爆豆时爆音
            v = tanh(v * 1.6f) * 0.72f
            out[i] = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
    }
}
