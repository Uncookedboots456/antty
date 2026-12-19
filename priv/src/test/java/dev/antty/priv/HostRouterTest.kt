package dev.antty.priv

import android.os.IBinder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HostRouterTest {
    private class FakeHelper(private val uid: Int) : IPrivHelper {
        override fun uid() = uid
        override fun exec(
            argv: Array<String>, asShell: Boolean, stdin: ParcelFileDescriptor, stdout: ParcelFileDescriptor,
            stderr: ParcelFileDescriptor, onExit: IExitCallback, errno: IntArray,
        ): IPrivProcess? = null
        override fun asBinder(): IBinder? = null
    }

    private class FakeSource(
        override val id: String,
        private val ids: Set<Identity>,
        initial: SourceStatus,
        private val helperUid: Int = 0,
        private val failWith: String? = null,
    ) : PrivilegeSource {
        val state = MutableStateFlow(initial)
        override val status = state
        var connects = 0
        val interactiveCalls = mutableListOf<Boolean>()
        override fun identities() = ids
        override fun probe() {}
        override suspend fun connect(interactive: Boolean): IPrivHelper {
            connects++
            interactiveCalls += interactive
            failWith?.let {
                state.value = SourceStatus.Unavailable(it)
                throw SourceUnavailable(it, "no")
            }
            state.value = SourceStatus.Ready(helperUid)
            return FakeHelper(helperUid)
        }
    }

    private fun open(router: HostRouter, id: Identity) = runBlocking { router.open(id) }

    private fun expectFailure(router: HostRouter, id: Identity): SourceUnavailable =
        try {
            open(router, id)
            fail("should not open"); throw AssertionError()
        } catch (e: SourceUnavailable) {
            e
        }

    @Test fun noSourcesMeansNoPrivilegeSource() {
        assertEquals("no_privilege_source", expectFailure(HostRouter(emptyList()), Identity.ROOT).code)
        val shellOnly = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Available, helperUid = 2000)
        assertEquals("no_privilege_source", expectFailure(HostRouter(listOf(shellOnly)), Identity.ROOT).code)
    }

    @Test fun unavailableSourceReportsItsOwnCode() {
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Unavailable("no_root"))
        assertEquals("no_root", expectFailure(HostRouter(listOf(root)), Identity.ROOT).code)
        assertEquals(0, root.connects)
        val denied = FakeSource("root", setOf(Identity.ROOT), SourceStatus.Available, failWith = "root_denied")
        assertEquals("root_denied", expectFailure(HostRouter(listOf(denied)), Identity.ROOT).code)
    }

    @Test fun rootDowngradesForShellButNotForRoot() {
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Available, helperUid = 0)
        val router = HostRouter(listOf(root))
        assertFalse(open(router, Identity.ROOT).asShell)
        assertTrue(open(router, Identity.SHELL).asShell)
    }

    @Test fun shellHelperIsNotDowngradedAndReadyWinsOverOrder() {
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Available, helperUid = 0)
        val shizuku = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Ready(2000), helperUid = 2000)
        // root 在前，但 Shizuku 已经连上：先用连上的，不为了 adb 去弹 su 授权
        val r = open(HostRouter(listOf(root, shizuku)), Identity.SHELL)
        assertSame(shizuku, r.source)
        assertFalse(r.asShell)
        assertEquals(0, root.connects)
    }

    @Test fun fallsBackWhenFirstCandidateFails() {
        val bad = FakeSource("a", setOf(Identity.SHELL), SourceStatus.Available, failWith = "a_down")
        val good = FakeSource("b", setOf(Identity.SHELL), SourceStatus.Available, helperUid = 2000)
        assertSame(good, open(HostRouter(listOf(bad, good)), Identity.SHELL).source)
    }

    @Test fun routerNeverAsksSourcesToPrompt() {
        val shizuku = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Available, helperUid = 2000)
        open(HostRouter(listOf(shizuku)), Identity.SHELL)
        assertEquals(listOf(false), shizuku.interactiveCalls)
    }

    @Test fun notGrantedSourceIsSkippedAndReportsItsOwnMessage() {
        // Shizuku 没授权（Unavailable）：不去连它，root 能给 shell 就用 root 降权
        val shizuku = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Unavailable("shizuku_not_granted"), helperUid = 2000)
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Available, helperUid = 0)
        val r = open(HostRouter(listOf(shizuku, root)), Identity.SHELL)
        assertSame(root, r.source)
        assertTrue(r.asShell)
        assertEquals(0, shizuku.connects)
        // 只有没授权的 Shizuku：用它自己的原因码和文字
        val alone = object : PrivilegeSource by FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Unavailable("shizuku_not_granted")) {
            override fun unavailableMessage(code: String, identity: Identity) = "connect in Settings ($code)"
        }
        val e = expectFailure(HostRouter(listOf(alone)), Identity.SHELL)
        assertEquals("shizuku_not_granted", e.code)
        assertEquals("connect in Settings (shizuku_not_granted)", e.message)
    }

    @Test fun shizukuInShellModeCannotServeSu() {
        // Shizuku 以 shell 跑只给 SHELL；没有 root 来源时 su 是 69（no_privilege_source）
        val shizuku = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Ready(2000), helperUid = 2000)
        assertEquals("no_privilege_source", expectFailure(HostRouter(listOf(shizuku)), Identity.ROOT).code)
        // root 不可用时报 root 的原因
        val noRoot = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Unavailable("no_root"))
        assertEquals("no_root", expectFailure(HostRouter(listOf(shizuku, noRoot)), Identity.ROOT).code)
        // adb 仍走 Shizuku
        assertSame(shizuku, open(HostRouter(listOf(shizuku, noRoot)), Identity.SHELL).source)
    }

    @Test fun childEnvDropsLauncherVariables() {
        val env = PrivHelper.childEnv(
            asShell = true,
            base = mapOf("CLASSPATH" to "/data/x/main.jar", "LIBSU_VERBOSE_LOGGING" to "1", "PATH" to "/sbin", "ANDROID_DATA" to "/data"),
        )
        assertFalse(env.any { it.startsWith("CLASSPATH=") || it.startsWith("LIBSU_") })
        assertTrue(env.contains("PATH=/sbin:/system/bin:/system/xbin"))
        assertTrue(env.contains("ANDROID_DATA=/data") && env.contains("HOME=/") && env.contains("USER=shell"))
        assertFalse(PrivHelper.childEnv(asShell = false, base = emptyMap()).any { it.startsWith("USER=") })
    }

    // ---- 「优先使用」和预告（D6） ----

    @Test fun preferredSourceGoesFirst() {
        val shizuku = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Available, helperUid = 2000)
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Available, helperUid = 0)
        val router = HostRouter(listOf(shizuku, root))
        assertSame(shizuku, open(router, Identity.SHELL).source)
        // 改了下一条就按新的挑，已连上的 Shizuku 也让位
        router.preference = "root"
        val r = open(router, Identity.SHELL)
        assertSame(root, r.source)
        assertTrue(r.asShell)
        router.preference = HostRouter.AUTO
        assertSame(shizuku, open(router, Identity.SHELL).source)
    }

    @Test fun preferredButUnavailableDoesNotFallBack() {
        // 2026-12-19 用户定：选了具体来源就只用它。Shizuku 没在跑 → 69 用 Shizuku 自己的原因，root 一次也不连
        val shizuku = object : PrivilegeSource by FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Unavailable("shizuku_not_running")) {
            override fun unavailableMessage(code: String, identity: Identity) = "start Shizuku ($code)"
        }
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Ready(0))
        val router = HostRouter(listOf(shizuku, root)).apply { preference = "shizuku" }
        val e = expectFailure(router, Identity.SHELL)
        assertEquals("shizuku_not_running", e.code)
        assertEquals("start Shizuku (shizuku_not_running)", e.message)
        assertEquals(0, root.connects)
        // 预告和 AGENTS.md 一致：仍是 Shizuku，标明用不了
        val p = router.preview(Identity.SHELL)!!
        assertSame(shizuku, p.source)
        assertFalse(p.available)
        assertTrue(router.describeRoute(Identity.SHELL).startsWith("unavailable right now: shizuku is the only"))
        // 没在跑的 Shizuku 只报 SHELL：su 那行也要说「没准备好」，不能说成「给不了 root」（真机 AGENTS.md 见过）
        assertTrue(router.describeRoute(Identity.ROOT).endsWith("it is not ready (exit 69; `antty info` shows why)"))
        assertTrue("only shizuku" in router.describe())
        // auto：回退到 root 降权
        router.preference = HostRouter.AUTO
        val r = open(router, Identity.SHELL)
        assertSame(root, r.source)
        assertTrue(r.asShell)
        assertTrue(router.preview(Identity.SHELL)!!.available)
    }

    @Test fun preferredConnectFailureDoesNotFallBack() {
        val bad = FakeSource("a", setOf(Identity.SHELL), SourceStatus.Available, failWith = "a_down")
        val good = FakeSource("b", setOf(Identity.SHELL), SourceStatus.Available, helperUid = 2000)
        val router = HostRouter(listOf(bad, good)).apply { preference = "a" }
        assertEquals("a_down", expectFailure(router, Identity.SHELL).code)
        assertEquals(0, good.connects)
        router.preference = HostRouter.AUTO
        assertSame(good, open(router, Identity.SHELL).source)
    }

    @Test fun preferredSourceWithoutIdentityIs69() {
        // adb 模式的 Shizuku 只给 SHELL：选了它以后 su 不回退到 root
        val shizuku = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Ready(2000), helperUid = 2000)
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Ready(0))
        val router = HostRouter(listOf(shizuku, root)).apply { preference = "shizuku" }
        assertEquals(HostRouter.LACKS_IDENTITY, expectFailure(router, Identity.ROOT).code)
        assertEquals(0, root.connects)
        assertFalse(router.preview(Identity.ROOT)!!.available)
        assertTrue("cannot run commands as root" in router.describeRoute(Identity.ROOT))
        // adb 照常走它，AGENTS.md 说明只有它
        assertSame(shizuku, open(router, Identity.SHELL).source)
        assertTrue(router.describeRoute(Identity.SHELL).endsWith("the only source allowed in antty settings"))
    }

    @Test fun unknownPreferredIdActsLikeAuto() {
        // 设置里存的是 shizuku，但这个包没带 :priv-shizuku：设置页显示「自动」，路由也按自动
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Available)
        val router = HostRouter(listOf(root)).apply { preference = "shizuku" }
        assertEquals(null, router.pinned())
        assertSame(root, open(router, Identity.SHELL).source)
        assertTrue(router.preview(Identity.SHELL)!!.available)
    }

    @Test fun offMeansNothingRuns() {
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Ready(0))
        val router = HostRouter(listOf(root)).apply { preference = HostRouter.OFF }
        assertEquals("sources_off", expectFailure(router, Identity.ROOT).code)
        assertEquals(0, root.connects)
        assertEquals(null, router.preview(Identity.SHELL))
        assertTrue("turned off" in router.describe())
    }

    @Test fun previewTellsDowngrade() {
        val root = FakeSource("root", setOf(Identity.ROOT, Identity.SHELL), SourceStatus.Ready(0))
        val router = HostRouter(listOf(root))
        assertEquals(true, router.preview(Identity.SHELL)?.downgraded)
        assertEquals(false, router.preview(Identity.ROOT)?.downgraded)
        val shell = FakeSource("shizuku", setOf(Identity.SHELL), SourceStatus.Ready(2000))
        assertEquals(false, HostRouter(listOf(shell)).preview(Identity.SHELL)?.downgraded)
        // 没连上、来源也说不准 uid：不知道
        val unknown = FakeSource("x", setOf(Identity.SHELL), SourceStatus.Available)
        assertEquals(null, HostRouter(listOf(unknown)).preview(Identity.SHELL)?.downgraded)
        assertEquals(null, HostRouter(listOf(unknown)).preview(Identity.ROOT))
        assertTrue(HostRouter(listOf(unknown)).describeRoute(Identity.ROOT).startsWith("unavailable"))
        assertTrue("dropped from root" in router.describeRoute(Identity.SHELL))
    }
}
