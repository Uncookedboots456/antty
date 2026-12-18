package dev.antty.bridge

import dev.antty.bridge.ApprovalCenter.Risk
import dev.antty.priv.Identity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FacadeTest {
    private fun op(target: String, vararg argv: String) = (Facades.parse(target, argv.toList()) as Parsed.Op).op
    private fun usage(target: String, vararg argv: String) = (Facades.parse(target, argv.toList()) as Parsed.Usage).code
    private fun risk(vararg argv: String) = RiskRules.classify(op("adb", *argv))

    @Test fun suForms() {
        assertEquals("id; whoami", op("su", "-c", "id; whoami").command)
        assertEquals("ls -l '/data x'", op("su", "ls", "-l", "/data x").command)
        assertEquals(Identity.ROOT, op("su", "id").identity)
        // -c 后面多出来的参数不能拼进命令（su -c ls '; reboot'）
        assertEquals("su_args", usage("su", "-c", "ls", "; reboot"))
        assertEquals("su_args", usage("su", "-c"))
        assertEquals("su_interactive", usage("su"))
        assertEquals("su_option", usage("su", "-l"))
        assertEquals("su_option", usage("su", "-", "root"))
    }

    @Test fun adbShellJoinsArgumentsLikeRealAdb() {
        val a = op("adb", "shell", "pm", "list", "packages")
        assertEquals(Operation.Kind.SHELL, a.kind)
        assertEquals(Identity.SHELL, a.identity)
        assertEquals("pm list packages", a.command)
        assertEquals(a.display, op("adb", "shell", "pm list packages").display)
        assertEquals(a.display, op("adb", "-s", "antty", "-d", "shell", "-T", "-x", "pm", "list", "packages").display)
        assertTrue(op("adb", "shell", "-n", "id").noStdin)
        assertEquals("-la", op("adb", "shell", "--", "-la").command)
        assertEquals(Operation.Kind.EXEC_OUT, op("adb", "exec-out", "screencap", "-p").kind)
    }

    @Test fun adbLocalAnswers() {
        val devices = Facades.parse("adb", listOf("devices")) as Parsed.Local
        assertEquals("List of devices attached\nantty\tdevice\n\n", devices.text)
        val l = Facades.parse("adb", listOf("devices", "-l"), AdbFacade.Device("p", "Pad Pro", "d")) as Parsed.Local
        assertTrue(l.text.contains("model:Pad_Pro"))
        assertEquals("antty\n", (Facades.parse("adb", listOf("get-serialno")) as Parsed.Local).text)
        assertEquals("device\n", (Facades.parse("adb", listOf("-s", "antty", "get-state")) as Parsed.Local).text)
    }

    @Test fun adbUsageErrors() {
        assertEquals("adb_shell_interactive", usage("adb", "shell"))
        assertEquals("adb_shell_interactive", usage("adb", "shell", "-T"))
        assertEquals("adb_shell_pty", usage("adb", "shell", "-t", "top"))
        assertEquals("adb_other_device", usage("adb", "-s", "emulator-5554", "devices"))
        assertEquals("adb_other_device", usage("adb", "-e", "shell", "id"))
        assertEquals("adb_option", usage("adb", "-H", "host", "shell", "id"))
        assertEquals("adb_unsupported", usage("adb", "root"))
        assertEquals("adb_unsupported", usage("adb", "forward", "tcp:1", "tcp:2"))
        assertEquals("adb_unknown_command", usage("adb", "frobnicate"))
        assertEquals("adb_no_command", usage("adb"))
        assertEquals("adb_install_args", usage("adb", "install", "a.apk", "b.apk"))
        assertEquals("adb_install_option", usage("adb", "install", "--instant", "a.apk"))
        assertEquals("adb_uninstall_args", usage("adb", "uninstall", "not a package"))
        assertEquals("adb_push_args", usage("adb", "push", "a"))
        assertEquals("adb_push_args", usage("adb", "push", "--sync", "a", "/sdcard/"))
        assertEquals("adb_pull_args", usage("adb", "pull", "-a", "/sdcard/x"))
        assertEquals("adb_args", usage("adb", "reboot", "now"))
    }

    @Test fun adbFileArguments() {
        // 下标是 adb 之后的参数里的位置，antty.c 找文件参数的规则要和这里一致
        val install = op("adb", "-s", "antty", "install", "-r", "-g", "app.apk")
        assertEquals(Operation.FileUse(5, "r"), install.file)
        assertEquals(listOf("/system/bin/pm", "install", "-r", "-g"), install.hostArgv)
        val push = op("adb", "push", "dir/a.txt", "/sdcard/")
        assertEquals(Operation.FileUse(1, "r"), push.file)
        assertEquals(listOf("/system/bin/sh", "-c", AdbFacade.PUSH_SCRIPT, "sh", "/sdcard/", "a.txt"), push.hostArgv)
        assertEquals(Operation.FileUse(2, "w"), op("adb", "pull", "/sdcard/x", "out/").file)
        // 没给本地路径：文件参数就是设备路径那个（antty 在当前目录建同名文件）
        assertEquals(Operation.FileUse(1, "w"), op("adb", "pull", "/sdcard/x").file)
        assertEquals(listOf("/system/bin/cat", "--", "/sdcard/x"), op("adb", "pull", "/sdcard/x").hostArgv)
        assertEquals(listOf("/system/bin/pm", "uninstall", "-k", "com.example.app"), op("adb", "uninstall", "-k", "com.example.app").hostArgv)
        assertNull(op("adb", "logcat", "-d").file)
        assertEquals(listOf("/system/bin/svc", "power", "reboot", "recovery"), op("adb", "reboot", "recovery").hostArgv)
    }

    @Test fun riskTableForSimpleCommands() {
        assertEquals(Risk.READ, risk("shell", "pm", "list", "packages").risk)
        assertEquals(Risk.READ, risk("shell", "settings", "get", "global", "adb_enabled").risk)
        assertEquals(Risk.READ, risk("shell", "getprop", "ro.product.model").risk)
        assertEquals(Risk.READ, risk("shell", "cmd", "package", "list", "packages").risk)
        assertEquals(Risk.READ, risk("shell", "wm", "size").risk)
        assertEquals(Risk.READ, risk("logcat", "-d").risk)
        assertEquals(Risk.READ, risk("exec-out", "screencap", "-p").risk)
        assertEquals(Risk.NORMAL, risk("shell", "touch", "/sdcard/x").risk)
        assertEquals(Risk.NORMAL, risk("shell", "wm", "size", "1080x1920").risk)
        assertEquals(Risk.NORMAL, risk("push", "a", "/sdcard/a").risk)
        assertEquals("change_system_settings", risk("shell", "settings", "put", "global", "x", "1").code)
        assertEquals("uninstall_app", risk("shell", "cmd", "package", "uninstall", "com.x").code)
        assertEquals("clear_app_data", risk("shell", "pm", "clear", "com.x").code)
        assertEquals("manage_packages", risk("shell", "pm", "frob").code)
        assertEquals("stop_app", risk("shell", "am", "force-stop", "com.x").code)
        assertEquals("simulate_input", risk("shell", "input", "tap", "1", "2").code)
        assertEquals("delete_files", risk("shell", "toybox", "rm", "/sdcard/x").code)
        assertEquals("control_system_service", risk("shell", "cmd", "wifi", "set-wifi-enabled", "disabled").code)
        assertEquals(Risk.READ, risk("shell", "cmd", "wifi", "get-country-code").risk)
        assertEquals("control_system_service", risk("shell", "cmd", "wifi", "status").code)
        assertEquals("clear_logs", risk("logcat", "-c").code)
        assertEquals("install_app", risk("install", "a.apk").code)
        assertEquals("uninstall_app", risk("uninstall", "com.x").code)
        assertEquals("reboot_device", risk("reboot").code)
        assertEquals("run_as_root", RiskRules.classify(op("su", "-c", "id")).code)
    }

    @Test fun riskFallsBackToWordScan() {
        // 不是简单命令（有 ; | $ 引号…）：全文找词，宁可多标高
        assertEquals("delete_files", risk("shell", "ls; rm x").code)
        assertEquals("uninstall_app", risk("shell", "pm uninstall com.x | cat").code)
        assertEquals("change_system_settings", risk("shell", "settings get global x | cat").code)
        assertEquals(Risk.NORMAL, risk("shell", "dumpsys battery | grep level").risk)
        // 外壳命令后面跟的才是真正要跑的，查表看不出来
        assertEquals("delete_files", risk("shell", "sh", "-c", "rm", "/sdcard/x").code)
        assertEquals("delete_files", risk("shell", "find", "/sdcard", "-name", "x", "-exec", "rm", "{}", ";").code)
        // 第一段带 = 是变量赋值，不算简单命令
        assertEquals("delete_files", risk("shell", "X=1", "rm", "y").code)
        assertNull(RiskRules.simpleWords("FOO=1 ls"))
        assertEquals(listOf("ls", "-l"), RiskRules.simpleWords(" ls  -l "))
    }

    @Test fun readCommandsWithWritingArgumentsAreHighRisk() {
        assertEquals(Risk.READ, risk("exec-out", "screencap", "-p").risk)
        assertEquals("write_files", risk("shell", "screencap", "/sdcard/x.png").code)
        assertEquals("write_files", risk("shell", "logcat", "-f", "/sdcard/x").code)
        assertEquals("write_files", risk("logcat", "-f", "/sdcard/x").code)
        assertEquals("clear_logs", risk("shell", "logcat", "-c").code)
        assertEquals(Risk.READ, risk("shell", "logcat", "-d", "-v", "color").risk)
        assertEquals(Risk.READ, risk("shell", "dumpsys", "package", "com.android.settings").risk)
        assertEquals(Risk.HIGH, risk("shell", "dumpsys", "battery", "set", "level", "1").risk)
        assertEquals(Risk.HIGH, risk("shell", "dumpsys", "deviceidle", "whitelist", "+com.x").risk)
        assertEquals(Risk.READ, risk("shell", "date", "+%s").risk)
        assertEquals(Risk.HIGH, risk("shell", "date", "-s", "20260101").risk)
        assertEquals(Risk.HIGH, risk("shell", "date", "010112002026").risk)
        assertEquals(Risk.READ, risk("shell", "am", "stack", "list").risk)
        assertEquals(Risk.HIGH, risk("shell", "am", "stack", "remove", "5").risk)
    }
}
