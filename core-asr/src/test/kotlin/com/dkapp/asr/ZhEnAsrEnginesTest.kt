package com.dkapp.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ZhEnAsrEnginesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `XAsr resolveModelFiles prefers int8 encoder and joiner alongside decoder onnx`() {
        val dir = tempFolder.newFolder("asr_xasr_zh_en_int8")
        File(dir, "encoder.onnx").writeText("fp32")
        File(dir, "encoder.int8.onnx").writeText("int8")
        File(dir, "decoder.onnx").writeText("dec")
        File(dir, "joiner.int8.onnx").writeText("jn")
        File(dir, "tokens.txt").writeText("<blk> 0")

        val mf = XAsrStreamingEngine.resolveModelFiles(dir)
        assertNotNull(mf)
        assertEquals("encoder.int8.onnx", mf!!.encoder.name)
        assertEquals("decoder.onnx", mf.decoder.name)
        assertEquals("joiner.int8.onnx", mf.joiner.name)
    }

    @Test
    fun `SenseVoice resolveModelFiles finds model int8 onnx and tokens`() {
        val dir = tempFolder.newFolder("asr_sensevoice_int8")
        File(dir, "model.int8.onnx").writeText("sv")
        File(dir, "tokens.txt").writeText("<unk> 0")

        val mf = SenseVoiceAsrEngine.resolveModelFiles(dir)
        assertNotNull(mf)
        assertEquals("model.int8.onnx", mf!!.model.name)

        File(dir, "tokens.txt").delete()
        assertNull(SenseVoiceAsrEngine.resolveModelFiles(dir))
    }

    @Test
    fun `splitStableAndProvisional keeps English words intact and commits on punctuation`() {
        assertEquals(
            "你好" to "世界",
            ZhEnStreamFormatter.splitStableAndProvisional("你好世界", isFinal = false, holdbackChars = 2)
        )
        assertEquals(
            "Hello " to "world",
            ZhEnStreamFormatter.splitStableAndProvisional("Hello world", isFinal = false, holdbackChars = 2)
        )
        assertEquals(
            "Hello world." to "",
            ZhEnStreamFormatter.splitStableAndProvisional("Hello world.", isFinal = false, holdbackChars = 2)
        )
        assertEquals(
            "测试结束" to "",
            ZhEnStreamFormatter.splitStableAndProvisional("测试结束", isFinal = true, holdbackChars = 2)
        )
    }

    @Test
    fun `cleanSenseVoiceText strips emotion and language tags`() {
        assertEquals(
            "欢迎使用离线语音识别",
            ZhEnStreamFormatter.cleanSenseVoiceText("<|zh|><|NEUTRAL|><|Speech|>欢迎使用离线语音识别")
        )
    }
}
