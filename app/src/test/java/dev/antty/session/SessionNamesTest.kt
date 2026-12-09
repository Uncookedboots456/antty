package dev.antty.session

import dev.antty.sandbox.RootfsInstaller
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionNamesTest {
    private fun next(vararg taken: String) = SessionNames.next("Debian", taken.toList())

    @Test fun firstIsBareName() {
        assertEquals("Debian", next())
        assertEquals("Debian", RootfsInstaller.DISTRO_NAME)
    }

    @Test fun thenNumbersFromTwo() {
        assertEquals("Debian 2", next("Debian"))
        assertEquals("Debian 3", next("Debian", "Debian 2"))
    }

    @Test fun reusesLowestFreeNumber() {
        // 关掉「Debian 2」后再新建，还是「Debian 2」
        assertEquals("Debian 2", next("Debian", "Debian 3"))
        // 关掉第一个，新的拿回不带编号的名字
        assertEquals("Debian", next("Debian 2", "Debian 3"))
        // 顺序无关、别的名字不占号
        assertEquals("Debian 4", next("Debian 3", "SSH", "Debian", "Debian 2"))
    }
}
