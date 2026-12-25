package com.dkapp.mt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChineseMtPreNormalizerTest {

    private val da = HyMt3PromptBuilder.TARGET_DANISH

    @Test
    fun `converts danish kroner currency expression`() {
        assertEquals("价格是94丹麦克朗。", ChineseMtPreNormalizer.normalizeForMt("价格是九十四丹麦克朗。", da))
    }

    @Test
    fun `converts iso week expressions from chinese numerals to arabic digits`() {
        assertEquals("我们第42周见面。", ChineseMtPreNormalizer.normalizeForMt("我们第四十二周见面。", da))
        assertEquals("第12周和第5周及第20周。", ChineseMtPreNormalizer.normalizeForMt("第十二周和第五周及第二十周。", da))
        assertEquals("第1周至第53周有效。", ChineseMtPreNormalizer.normalizeForMt("第一周至第五十三周有效。", da))
    }

    @Test
    fun `leaves out of range iso week untouched`() {
        assertEquals("第五十四周和第零周。", ChineseMtPreNormalizer.normalizeForMt("第五十四周和第零周。", da))
    }

    @Test
    fun `converts multi digit cardinal numerals 0 to 99999`() {
        assertEquals(0, ChineseMtPreNormalizer.parseChineseCardinal("零"))
        assertEquals(10, ChineseMtPreNormalizer.parseChineseCardinal("十"))
        assertEquals(12, ChineseMtPreNormalizer.parseChineseCardinal("十二"))
        assertEquals(94, ChineseMtPreNormalizer.parseChineseCardinal("九十四"))
        assertEquals(105, ChineseMtPreNormalizer.parseChineseCardinal("一百零五"))
        assertEquals(270, ChineseMtPreNormalizer.parseChineseCardinal("二百七十"))
        assertEquals(1500, ChineseMtPreNormalizer.parseChineseCardinal("一千五百"))
        assertEquals(1520, ChineseMtPreNormalizer.parseChineseCardinal("一千五百二十"))
        assertEquals(10050, ChineseMtPreNormalizer.parseChineseCardinal("一万零五十"))
        assertEquals(99999, ChineseMtPreNormalizer.parseChineseCardinal("九万九千九百九十九"))
    }

    @Test
    fun `rejects invalid or out of range cardinals`() {
        assertNull(ChineseMtPreNormalizer.parseChineseCardinal("十十"))
        assertNull(ChineseMtPreNormalizer.parseChineseCardinal("百百"))
        assertNull(ChineseMtPreNormalizer.parseChineseCardinal("二三四"))
        assertNull(ChineseMtPreNormalizer.parseChineseCardinal("十万"))
        assertNull(ChineseMtPreNormalizer.parseChineseCardinal(""))
    }

    @Test
    fun `converts distance and weight measures`() {
        assertEquals("距离270公里。", ChineseMtPreNormalizer.normalizeForMt("距离二百七十公里。", da))
        assertEquals("重量1520克。", ChineseMtPreNormalizer.normalizeForMt("重量一千五百二十克。", da))
        assertEquals("大约3厘米和2升与500毫升。", ChineseMtPreNormalizer.normalizeForMt("大约三厘米和两升与五百毫升。", da))
    }

    @Test
    fun `converts standalone cardinals greater or equal to 10`() {
        assertEquals("数量是94，备选270，总计1500。", ChineseMtPreNormalizer.normalizeForMt("数量是九十四，备选二百七十，总计一千五百。", da))
    }

    @Test
    fun `converts single digit with explicit units`() {
        assertEquals("3天，2小时，5个人，8欧元。", ChineseMtPreNormalizer.normalizeForMt("三天，两小时，五个人，八欧元。", da))
        assertEquals("打9折，翻3倍，共50%。", ChineseMtPreNormalizer.normalizeForMt("打九折，翻三倍，共五十%。", da))
    }

    @Test
    fun `converts shifen zhong as 10 minutes while protecting idiom shifen`() {
        assertEquals("等待10分钟，我十分满意。", ChineseMtPreNormalizer.normalizeForMt("等待十分钟，我十分满意。", da))
    }

    @Test
    fun `protects chinese clock expressions like san dian ban`() {
        assertEquals("三点半和十二点一刻见面。", ChineseMtPreNormalizer.normalizeForMt("三点半和十二点一刻见面。", da))
        assertEquals("两点十分出发。", ChineseMtPreNormalizer.normalizeForMt("两点十分出发。", da))
    }

    @Test
    fun `protects high frequency fixed words and idioms batch 1`() {
        val text = "一共一点一起一下一样一些一直一般一定，我们都统一且唯一。"
        assertEquals(text, ChineseMtPreNormalizer.normalizeForMt(text, da))
    }

    @Test
    fun `protects high frequency fixed words and idioms batch 2`() {
        val text = "千万别忘了一切，万一出错百货百年千方百计也没用，万岁。"
        assertEquals(text, ChineseMtPreNormalizer.normalizeForMt(text, da))
    }

    @Test
    fun `protects yi fixed expressions`() {
        val text = "第一名一次一遍一会儿一天一路一生一时一度一再一向一贯一举。"
        assertEquals(text, ChineseMtPreNormalizer.normalizeForMt(text, da))
    }

    @Test
    fun `protects yikuai meaning together while converting yikuai qian`() {
        assertEquals("我们一块去，只要1块钱。", ChineseMtPreNormalizer.normalizeForMt("我们一块去，只要一块钱。", da))
    }

    @Test
    fun `converts cardinal right next to protected word`() {
        assertEquals("一共94丹麦克朗，请等一下。", ChineseMtPreNormalizer.normalizeForMt("一共九十四丹麦克朗，请等一下。", da))
    }

    @Test
    fun `protects non week ordinals and weekday names`() {
        val text = "星期三和礼拜五的第十二名，周一见。"
        assertEquals(text, ChineseMtPreNormalizer.normalizeForMt(text, da))
    }

    @Test
    fun `passthrough when target language is not danish`() {
        val src = "第四十二周价格九十四丹麦克朗。"
        assertEquals(src, ChineseMtPreNormalizer.normalizeForMt(src, HyMt3PromptBuilder.TARGET_CHINESE))
        assertEquals(src, ChineseMtPreNormalizer.normalizeForMt(src, HyMt3PromptBuilder.TARGET_ENGLISH))
    }

    @Test
    fun `supports english target alias Danish`() {
        assertEquals("第42周，94丹麦克朗。", ChineseMtPreNormalizer.normalizeForMt("第四十二周，九十四丹麦克朗。", "Danish"))
    }

    @Test
    fun `handles percent unit and baifenzhi prefix safely`() {
        assertEquals("优惠25百分比，比例百分之30。", ChineseMtPreNormalizer.normalizeForMt("优惠二十五百分比，比例百分之三十。", da))
    }

    @Test
    fun `preserves qianke unit boundary instead of turning into 5000g`() {
        assertEquals("购买5千克面粉和1500千克钢材。", ChineseMtPreNormalizer.normalizeForMt("购买五千克面粉和一千五百千克钢材。", da))
    }

    @Test
    fun `handles empty string cleanly`() {
        assertEquals("", ChineseMtPreNormalizer.normalizeForMt("", da))
    }

    @Test
    fun `normalizes chinese street addresses to danish street number order`() {
        assertEquals("地址是松林路 24。", ChineseMtPreNormalizer.normalizeForMt("地址是松林路24号。", da))
        assertEquals("住在松林路 24B。", ChineseMtPreNormalizer.normalizeForMt("住在24B号松林路。", da))
        assertEquals("前往青石街 12。", ChineseMtPreNormalizer.normalizeForMt("前往青石街十二号。", da))
        assertEquals("从12号改为南湾巷 8。", ChineseMtPreNormalizer.normalizeForMt("从十二号改为八号南湾巷。", da))
        // Guard: non-street noun after date/number stays untouched
        assertEquals("在12号之前去松林路。", ChineseMtPreNormalizer.normalizeForMt("在12号之前去松林路。", da))
        // Context-swapped pair: forward and reversed normalize identically
        val forward = ChineseMtPreNormalizer.normalizeForMt("在东湖大道108号集合。", da)
        val reversed = ChineseMtPreNormalizer.normalizeForMt("在108号东湖大道集合。", da)
        assertEquals(forward, reversed)
        assertEquals("在东湖大道 108 集合。", forward)
        assertEquals("宽街 8 门前见。", ChineseMtPreNormalizer.normalizeForMt("宽街8号门前见。", da))
    }

    @Test
    fun `preserves floor delimiter after street number and leaves non streets untouched`() {
        assertEquals("在北苑街 15号3楼见面。", ChineseMtPreNormalizer.normalizeForMt("在北苑街15号3楼见面。", da))
        assertEquals("在马路24号等我。", ChineseMtPreNormalizer.normalizeForMt("在马路24号等我。", da))
        assertEquals("松林路24号。", ChineseMtPreNormalizer.normalizeForMt("松林路24号。", HyMt3PromptBuilder.TARGET_CHINESE))
    }
}
