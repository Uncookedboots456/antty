package dev.antty.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HostExecutorTest {
    private val executor = HostExecutor(dev.antty.priv.HostRouter(emptyList()))

    @Test fun suAcceptsOneCommandAfterDashC() {
        assertNull(executor.validate("su", listOf("-c", "id; whoami")))
        assertNull(executor.validate("su", listOf("id")))
        assertNull(executor.validate("su", listOf("ls", "-l", "/data")))
    }

    @Test fun suRejectsExtraArgsAfterDashC() {
        // 拼起来会变成 `ls ; reboot`，和批准卡片上看到的不是一回事
        assertNotNull(executor.validate("su", listOf("-c", "ls", "; reboot")))
        assertNotNull(executor.validate("su", listOf("-c")))
        assertEquals("su_args", executor.validate("su", listOf("-c"))!!.code)
    }

    @Test fun suRejectsInteractiveAndOptions() {
        assertNotNull(executor.validate("su", emptyList()))
        assertNotNull(executor.validate("su", listOf("-l")))
        assertNotNull(executor.validate("su", listOf("-", "root")))
    }
}
