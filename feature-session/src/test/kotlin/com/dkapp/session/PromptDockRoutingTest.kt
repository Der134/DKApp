package com.dkapp.session

import com.dkapp.mt.SpokenLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptDockRoutingTest {

    @Test
    fun `danish source or target binds prompt dock to Danish`() {
        assertEquals(SpokenLanguage.DA, resolvePromptDockAction(SpokenLanguage.DA, SpokenLanguage.ZH).targetLang)
        assertEquals("Da", resolvePromptDockAction(SpokenLanguage.DA, SpokenLanguage.ZH).glyphText)

        assertEquals(SpokenLanguage.DA, resolvePromptDockAction(SpokenLanguage.ZH, SpokenLanguage.DA).targetLang)
        assertEquals(SpokenLanguage.DA, resolvePromptDockAction(SpokenLanguage.EN, SpokenLanguage.DA).targetLang)
        assertEquals(SpokenLanguage.DA, resolvePromptDockAction(SpokenLanguage.ZH_EN_AUTO, SpokenLanguage.DA).targetLang)
    }

    @Test
    fun `english and zh-en auto routes bind prompt dock to English`() {
        val enToZh = resolvePromptDockAction(SpokenLanguage.EN, SpokenLanguage.ZH)
        assertEquals(SpokenLanguage.EN, enToZh.targetLang)
        assertEquals("En", enToZh.glyphText)

        val autoToZh = resolvePromptDockAction(SpokenLanguage.ZH_EN_AUTO, SpokenLanguage.ZH)
        assertEquals(SpokenLanguage.EN, autoToZh.targetLang)

        val zhToEn = resolvePromptDockAction(SpokenLanguage.ZH, SpokenLanguage.EN)
        assertEquals(SpokenLanguage.EN, zhToEn.targetLang)
    }
}
