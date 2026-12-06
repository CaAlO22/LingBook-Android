package com.lingji.app.data.phone

import com.lingji.app.data.phone.ScreenRecordingPolicy.RecorderState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「设备操作录制」决策层的纯 JVM 单测。
 *
 * 这里能算对的东西，就不该留给真机一遍遍试：1GB 上限按实际写入字节判定、
 * 默认关时一律不起录、单文件不切段、编码尺寸必须取偶、探针的 PTS 对账——
 * 每一条都是现场很难复现、但一错就直接影响用户能不能拿到录屏的边界。
 */
class ScreenRecordingPolicyTest {

    // ------------------------------------------------------------ 起停判定

    @Test
    fun `总开关关闭时任何状态都不起录`() {
        listOf(RecorderState.IDLE, RecorderState.FINISHED, RecorderState.STOPPING).forEach { state ->
            assertFalse(
                "$state 也不该起录",
                ScreenRecordingPolicy.shouldStartRecording(
                    ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = false, state = state)
                )
            )
        }
    }

    @Test
    fun `开关打开且空闲时起录，已在起或已在录时忽略`() {
        assertTrue(
            ScreenRecordingPolicy.shouldStartRecording(
                ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = true, state = RecorderState.IDLE)
            )
        )
        assertTrue(
            ScreenRecordingPolicy.shouldStartRecording(
                ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = true, state = RecorderState.FINISHED)
            )
        )
        assertFalse(
            "同一时刻只能有一路在录，否则两条虚拟屏抢同一个投影",
            ScreenRecordingPolicy.shouldStartRecording(
                ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = true, state = RecorderState.RUNNING)
            )
        )
        assertFalse(
            ScreenRecordingPolicy.shouldStartRecording(
                ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = true, state = RecorderState.STARTING)
            )
        )
    }

    @Test
    fun `上一路正在收尾时允许新会话接着录`() {
        // 通知栏停止后立刻重新授权（接管路径）：旧那路还在等 EOS，
        // 若此时拒绝起录就会出现「授权成功却整场没录」。
        assertTrue(
            ScreenRecordingPolicy.shouldStartRecording(
                ScreenRecordingPolicy.RecorderSnapshot(masterEnabled = true, state = RecorderState.STOPPING)
            )
        )
    }

    @Test
    fun `停止只对正在起或正在录的状态有效`() {
        assertTrue(ScreenRecordingPolicy.shouldStopRecording(RecorderState.STARTING))
        assertTrue(ScreenRecordingPolicy.shouldStopRecording(RecorderState.RUNNING))
        assertFalse("重复调用 stop 必须无副作用", ScreenRecordingPolicy.shouldStopRecording(RecorderState.STOPPING))
        assertFalse(ScreenRecordingPolicy.shouldStopRecording(RecorderState.FINISHED))
        assertFalse(ScreenRecordingPolicy.shouldStopRecording(RecorderState.IDLE))
    }

    // ------------------------------------------------------------ 1GB 上限

    @Test
    fun `上限按实际写入字节判定，差一字节都不算触顶`() {
        assertFalse(ScreenRecordingPolicy.isSizeCapReached(ScreenRecordingPolicy.MAX_OUTPUT_BYTES - 1))
        assertTrue(ScreenRecordingPolicy.isSizeCapReached(ScreenRecordingPolicy.MAX_OUTPUT_BYTES))
        assertTrue(ScreenRecordingPolicy.isSizeCapReached(ScreenRecordingPolicy.MAX_OUTPUT_BYTES + 9_999))
    }

    @Test
    fun `上限就是一吉字节，不做时长上限也不切段`() {
        assertEquals(1_073_741_824L, ScreenRecordingPolicy.MAX_OUTPUT_BYTES)
        // 统一链路后录制只是共享帧源的订阅者：采集换绑 Surface 时它跟着换来路，
        // 编码几何与文件都不动，所以「继续写同一个文件」不再等于「切段」。
        assertTrue(
            "录制必须跟着那条唯一的显示走，绝不允许自己再建一条",
            ScreenRecordingPolicy.followsSharedFrameSource()
        )
    }

    @Test
    fun `异常样本长度不会污染体积累计`() {
        assertEquals(0L, ScreenRecordingPolicy.sampleBytes(-1))
        assertEquals(0L, ScreenRecordingPolicy.sampleBytes(0))
        assertEquals(4096L, ScreenRecordingPolicy.sampleBytes(4096))
    }

    @Test
    fun `剩余体积不会给出负数`() {
        assertEquals(ScreenRecordingPolicy.MAX_OUTPUT_BYTES, ScreenRecordingPolicy.remainingBytes(0L))
        assertEquals(0L, ScreenRecordingPolicy.remainingBytes(ScreenRecordingPolicy.MAX_OUTPUT_BYTES * 2))
    }

    // ------------------------------------------------------------ 编码尺寸

    @Test
    fun `短边不超过上限且长宽都是偶数`() {
        val cases = listOf(
            720 to 1280, 1280 to 720, 1080 to 2400, 2403 to 1081, 600 to 400, 1 to 1, 1440 to 3200
        )
        cases.forEach { (width, height) ->
            val size = ScreenRecordingPolicy.encoderSize(width, height)
            assertTrue("$width x $height 宽度必须为偶：$size", size.width % 2 == 0)
            assertTrue("$width x $height 高度必须为偶：$size", size.height % 2 == 0)
            assertTrue("$width x $height 不得小于 2：$size", size.width >= 2 && size.height >= 2)
            assertTrue(
                "$width x $height 短边必须收到 ${ScreenRecordingPolicy.MAX_ENCODE_SHORT_EDGE} 以内：$size",
                minOf(size.width, size.height) <= ScreenRecordingPolicy.MAX_ENCODE_SHORT_EDGE
            )
            // 不放大：短边本就没超上限时原样保留。
            // 奇数或小于 2 的输入例外——编码器不接受，只能凑到最近的合法偶数值。
            val alreadyLegal = width % 2 == 0 && height % 2 == 0 && width >= 2 && height >= 2
            if (alreadyLegal && minOf(width, height) <= ScreenRecordingPolicy.MAX_ENCODE_SHORT_EDGE) {
                assertEquals(width, size.width)
                assertEquals(height, size.height)
            }
        }
    }

    @Test
    fun `缩放保持宽高比`() {
        // 短边 1080 → 720，等比缩放后长边 2400 → 1600
        val size = ScreenRecordingPolicy.encoderSize(1080, 2400)
        assertEquals(720, size.width)
        assertEquals(1600, size.height)
    }

    @Test
    fun `I420 帧长等于 stride 乘 sliceHeight 乘三除二`() {
        assertEquals(345_600L, ScreenRecordingPolicy.i420FrameSize(640, 360))
        assertEquals(0L, ScreenRecordingPolicy.i420FrameSize(0, 360))
        assertEquals(0L, ScreenRecordingPolicy.i420FrameSize(640, -1))
    }

    // ------------------------------------------------------------ 帧几何与编码几何

    /** 统一链路后不再给录制单独 resize 显示：编码几何钉死，尺寸对不上时自己判断要不要摆位。 */
    @Test
    fun `帧几何与编码几何一致时不重采样`() {
        assertFalse(ScreenRecordingPolicy.needsFit(720, 1280, 720, 1280))
        // 旋转把宽高对调了，必须摆位，否则整段画面都是躺着的
        assertTrue(ScreenRecordingPolicy.needsFit(720, 1280, 1280, 720))
        assertTrue(ScreenRecordingPolicy.needsFit(720, 1280, 720, 1282))
    }

    @Test
    fun `旋转后的帧等比居中摆进固定画布`() {
        val fit = ScreenRecordingPolicy.fitForFrameSize(720, 1280, 1280, 720)
        // 缩放比 = min(720/1280, 1280/720) = 0.5625 → 内容 720x405，上下各留黑边
        assertEquals(720, fit.width)
        assertEquals(405, fit.height)
        assertEquals(0, fit.x)
        assertEquals(437, fit.y)
        assertTrue(fit.x >= 0 && fit.y >= 0)
        assertTrue("内容不能溢出画布", fit.x + fit.width <= 720 && fit.y + fit.height <= 1280)
        assertFalse("留了黑边就不算铺满", fit.covers(720, 1280))
        // 尺寸一致时就是原样铺满，一条像素都不用重采样
        assertTrue(ScreenRecordingPolicy.fitForFrameSize(720, 1280, 720, 1280).covers(720, 1280))
    }

    @Test
    fun `非法尺寸退化成整块画布，由填充色兜底`() {
        val noFrame = ScreenRecordingPolicy.fitForFrameSize(720, 1280, 0, 0)
        assertEquals(0, noFrame.x)
        assertEquals(0, noFrame.y)
        assertEquals(720, noFrame.width)
        assertEquals(1280, noFrame.height)
        // 摆位不可能是负数或零内容，否则录制会写出一个纯色文件还以为在录
        val tiny = ScreenRecordingPolicy.fitForFrameSize(4, 4, 1080, 2400)
        assertTrue(tiny.width in 1..4 && tiny.height in 1..4)
    }

    @Test
    fun `极小屏幕也凑得出编码器接受的尺寸`() {
        // 1x1 没有合法的偶数尺寸可取（0 会被编码器拒掉），只能向上兜到 2
        assertEquals(2, ScreenRecordingPolicy.encoderSize(1, 1).width)
        assertEquals(2, ScreenRecordingPolicy.encoderSize(1, 1).height)
        // 奇数边长向下取偶，不放大
        val odd = ScreenRecordingPolicy.encoderSize(1081, 2403)
        assertEquals(odd.width % 2, 0)
        assertEquals(odd.height % 2, 0)
        assertTrue(odd.width <= 1081 && odd.height <= 2403)
    }

    // ------------------------------------------------------------ 文件名与落盘位置

    @Test
    fun `落盘目录是 Movies 下的灵记`() {
        assertEquals("Movies/灵记/", ScreenRecordingPolicy.MOVIES_RELATIVE_PATH)
    }

    @Test
    fun `文件名带时间戳且不会掺入路径分隔符`() {
        assertEquals("lingji_screen_20261205_181201.mp4", ScreenRecordingPolicy.displayName("20261205_181201"))
        assertEquals(
            "lingji_screen_20261205181201.mp4",
            ScreenRecordingPolicy.displayName("2026-12/05 18:12:01")
        )
        assertEquals("lingji_screen_record.mp4", ScreenRecordingPolicy.displayName(""))
        // 路径分隔符与标点一律剔除，剔除后为空则用固定兜底名，避免出现非法路径
        assertEquals("lingji_screen_record.mp4", ScreenRecordingPolicy.displayName("../../"))
    }

    // ------------------------------------------------------------ 断流探针

    @Test
    fun `PTS 跨度与真实时间一致时判定为正常喂帧`() {
        val probe = ScreenRecordingPolicy.buildProbe(
            firstPtsUs = 1_000_000L,
            lastPtsUs = 11_000_000L,
            startedAtMs = 100L,
            nowMs = 10_100L,
            lastSampleAtMs = 10_090L,
            framesMuxed = 150,
            writtenBytes = 2L * 1024 * 1024
        )
        assertEquals(10_000L, probe.ptsSpanMs)
        assertEquals(10_000L, probe.wallSpanMs)
        assertEquals(0L, probe.driftMs)
        assertFalse(probe.stalled)
        assertEquals(150, probe.frames)
        assertTrue(probe.logText().contains("frames=150"))
        assertFalse("正常时不打印 stalled", probe.logText().contains("stalled"))
    }

    @Test
    fun `PTS 落后于真实时间说明镜像有一段时间没排新帧`() {
        // 编码器只吐了 2 秒画面，真实时间已经过了 30 秒：这就是「画面冻住」的特征。
        val probe = ScreenRecordingPolicy.buildProbe(
            firstPtsUs = 0L,
            lastPtsUs = 2_000_000L,
            startedAtMs = 0L,
            nowMs = 30_000L,
            lastSampleAtMs = 5_000L,
            framesMuxed = 30,
            writtenBytes = 100L
        )
        assertEquals(28_000L, probe.driftMs)
        assertEquals(25_000L, probe.idleMs)
        assertTrue(probe.stalled)
        assertTrue(probe.logText().contains("stalled=true"))
    }

    @Test
    fun `一个样本都没写出来时直接判定断流`() {
        val probe = ScreenRecordingPolicy.buildProbe(
            firstPtsUs = -1L,
            lastPtsUs = -1L,
            startedAtMs = 0L,
            nowMs = 12_000L,
            lastSampleAtMs = null,
            framesMuxed = 0,
            writtenBytes = 0L
        )
        assertEquals(0L, probe.ptsSpanMs)
        assertEquals(12_000L, probe.wallSpanMs)
        assertTrue(probe.stalled)
    }

    @Test
    fun `还没有第一帧时不会算出负的 PTS 跨度`() {
        val probe = ScreenRecordingPolicy.buildProbe(
            firstPtsUs = 0L,
            lastPtsUs = 0L,
            startedAtMs = 0L,
            nowMs = 1_000L,
            lastSampleAtMs = 0L,
            framesMuxed = 1,
            writtenBytes = 1L
        )
        assertEquals(0L, probe.ptsSpanMs)
        assertFalse(probe.stalled)
    }

    // ------------------------------------------------------------ 样本 PTS

    /**
     * 配置帧的原始 PTS 恒为 0，绝不能当基线。
     *
     * 一旦拿它归零，真实帧就按「开机以来的单调时钟」原值写进文件，时长直接变成几十小时
     * ——模拟器实测：probe 打出 ptsSpanMs=26042068。
     */
    @Test
    fun `配置帧不设定 PTS 基线`() {
        assertTrue(ScreenRecordingPolicy.shouldSetPtsBase(isCodecConfig = false, basePtsUs = -1L))
        assertFalse(ScreenRecordingPolicy.shouldSetPtsBase(isCodecConfig = true, basePtsUs = -1L))
        assertFalse(ScreenRecordingPolicy.shouldSetPtsBase(isCodecConfig = false, basePtsUs = 123L))
    }

    @Test
    fun `配置帧固定写零，视频帧归零后不早于第一微秒`() {
        assertEquals(0L, ScreenRecordingPolicy.muxSamplePtsUs(0L, 0L, isCodecConfig = true))
        // csd 与首帧都到 0 会撞车，所以视频帧最低压到 1µs
        assertEquals(1L, ScreenRecordingPolicy.muxSamplePtsUs(5_000L, 5_000L, isCodecConfig = false))
        assertEquals(66_666L, ScreenRecordingPolicy.muxSamplePtsUs(71_666L, 5_000L, isCodecConfig = false))
    }

    /** 通知文案里的体积：几 KB 的短录制不能显示成「0MB」。 */
    @Test
    fun `通知体积不足 1MB 时用 KB`() {
        assertEquals("0KB", formatHumanSize(0L))
        assertEquals("1KB", formatHumanSize(1L))
        // 30,937B 是模拟器那一段录制的真实体积，按 MB 取整只会印成「0MB」
        assertEquals("31KB", formatHumanSize(30_937L))
        assertEquals("1024KB", formatHumanSize(1_048_575L))
        assertEquals("1.0MB", formatHumanSize(1_048_576L))
        assertEquals("1024.0MB", formatHumanSize(ScreenRecordingPolicy.MAX_OUTPUT_BYTES))
    }

    @Test
    fun `探针里的体积保留一位小数`() {
        assertEquals("0.0", formatProbeMb(0L))
        assertEquals("1.0", formatProbeMb(1024L * 1024L))
        assertEquals("1.5", formatProbeMb(1_572_864L))
        // 不足 0.1MB 就显示 0.0，但不给负数
        assertEquals("0.0", formatProbeMb(4096L))
    }
}
