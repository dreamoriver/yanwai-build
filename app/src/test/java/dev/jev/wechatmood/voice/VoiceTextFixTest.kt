package dev.jev.wechatmood.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTextFixTest {
    @Test fun fixesWrongWordsThatAreNeverValidChinese() {
        assertEquals("那就再见吧", VoiceTextFix.apply("那就在见吧"))
        assertEquals("我昨天去过", VoiceTextFix.apply("我做天去过"))
        assertEquals("已经好了", VoiceTextFix.apply("以经好了"))
        assertEquals("应该有吧", VoiceTextFix.apply("因该有吧"))
    }

    @Test fun collapsesOnlyTheDoubledParticlesThatAreNeverRight() {
        assertEquals("我的书", VoiceTextFix.apply("我的的书"))
        assertEquals("他走了", VoiceTextFix.apply("他走了了"))
    }

    @Test fun keepsNormalRepetition() {
        // 「好好好」「哈哈哈」是正常表达，改了就不再是人话。
        assertEquals("好好好", VoiceTextFix.apply("好好好"))
        assertEquals("哈哈哈哈", VoiceTextFix.apply("哈哈哈哈"))
        assertEquals("是是是你说得对", VoiceTextFix.apply("是是是你说得对"))
    }

    @Test fun squeezesAsrSpacesButKeepsSingleOnes() {
        assertEquals("我想问 这个包", VoiceTextFix.apply("  我想问   这个包  "))
    }

    @Test fun leavesCleanTextUntouched() {
        val text = "明天下午三点在老地方见，记得带伞"
        assertEquals(text, VoiceTextFix.apply(text))
    }
}
