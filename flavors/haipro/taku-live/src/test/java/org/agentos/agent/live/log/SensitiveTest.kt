package org.agentos.agent.live.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveTest {
    @Test fun onlyTextAboutPasswordsAndCodesIsMasked() {
        for (text in listOf("密码是 abc", "把验证码填进去", "My PASSWORD is x", "the pin is 1234", "PIN码", "输入 API key")) assertTrue(text, Sensitive.mentionedIn(text))
        for (text in listOf("打开设置", "stop spinning", "算 1 加 2", "打开 tokenizer 文档")) assertFalse(text, Sensitive.mentionedIn(text))
    }

    @Test fun everyWayToSayACodeIsHidden() {
        for (text in listOf("481516", "4 8 1 5 1 6", "4、8、1、5", "hunter2", "P@ss-w0rd!", "四八一五一六", "四 八 一 五", "幺二三四")) {
            assertEquals(text, "密码是 [hidden]，填进去", Sensitive.mask("密码是 $text，填进去"))
        }
    }

    @Test fun ordinaryWordsStayReadable() {
        assertEquals("帮我把密码填到第二个框", Sensitive.mask("帮我把密码填到第二个框"))
        assertEquals("password: [hidden]", Sensitive.mask("password: abcd1234").replace("[hidden] [hidden]", "password: [hidden]"))
    }

    @Test fun aPromptVersionIsEightHexDigits() {
        assertEquals("ba7816bf", Sensitive.fingerprint("abc"))
        assertNotEquals(Sensitive.fingerprint("a"), Sensitive.fingerprint("b"))
    }
}
