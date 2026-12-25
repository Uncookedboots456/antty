package dev.antty.session

import dev.antty.sandbox.Distros
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class OpenConfigTest {
    private val distros = Distros.parse(File("src/main/assets/distros.json").readText())
    private val path = "/root/.config/antty/settings.json"

    @Test fun installsMissingEditorFirst() {
        assertEquals("command -v vim >/dev/null || { apt update && apt install -y vim; }; vim $path", SessionManager.openConfigCommand("vim", distros.packageManager("apt")))
        // 包名和命令名不一样的发行版
        assertEquals("command -v vim >/dev/null || { dnf install -y vim-enhanced; }; vim $path", SessionManager.openConfigCommand("vim", distros.packageManager("dnf")))
        assertEquals("nano $path", SessionManager.openConfigCommand("nano", null))
    }
}
