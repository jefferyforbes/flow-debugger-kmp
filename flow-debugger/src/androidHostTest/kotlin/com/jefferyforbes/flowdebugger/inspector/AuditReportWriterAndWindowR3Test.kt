package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.IBinder
import android.util.Log
import android.view.View
import android.view.Window
import android.view.WindowManager
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class AuditReportWriterAndWindowR3Test {

    @After
    fun tearDown() {
        AuditReportWriter.resetForTesting()
        WindowRootResolver.resetForTesting()
        LayoutAuditor.clearCacheForTesting()
    }

    @Test
    fun `AuditReportWriter covers atomicTempPrefix boundaries, pruning stale req files, chunked logging, and fallback writes`() {
        val dir = createTempDirectory("audit_writer_r3_").toFile()
        try {
            assertThat(AuditReportWriter.atomicTempPrefix("a")).isEqualTo("audit_a.")
            assertThat(AuditReportWriter.atomicTempPrefix("ab")).isEqualTo("ab.")

            val target = File(dir, "layout_audit.json")
            AuditReportWriter.writeAtomicallySafely(target, """{"v":1}""", restrictToOwnerOnly = true, allowFallback = false)
            assertThat(target.readText()).isEqualTo("""{"v":1}""")
            AuditReportWriter.writeAtomicallySafely(target, """{"v":2}""", restrictToOwnerOnly = false, allowFallback = true)
            assertThat(target.readText()).isEqualTo("""{"v":2}""")

            // Pruning stale req files triggered by writeReqScopedAuditFile
            val filesDir = File(dir, "files").apply { mkdirs() }
            val stale = File(filesDir, "fd_audit_req_old.json").apply {
                writeText("{}")
                setLastModified(1_000L)
            }
            val recent = File(filesDir, "fd_audit_req_new.json").apply {
                writeText("{}")
                setLastModified(System.currentTimeMillis())
            }
            val otherExt = File(filesDir, "fd_audit_req_old.txt").apply {
                writeText("{}")
                setLastModified(1_000L)
            }
            val otherPrefix = File(filesDir, "keep_me.json").apply {
                writeText("{}")
                setLastModified(1_000L)
            }
            val ctx = mockk<Context>(relaxed = true).apply {
                every { this@apply.filesDir } returns filesDir
            }
            val writtenReq = AuditReportWriter.writeReqScopedAuditFile(ctx, "req_1", """{"req":1}""")
            assertThat(writtenReq).isNotNull()
            assertThat(writtenReq!!.readText()).isEqualTo("""{"req":1}""")
            assertThat(stale.exists()).isFalse()
            assertThat(recent.exists()).isTrue()
            assertThat(otherExt.exists()).isTrue()
            assertThat(otherPrefix.exists()).isTrue()

            // Dispatch async output writes external/internal files and chunks >3500 char lines across Log.i
            val extDir = File(dir, "ext").apply { mkdirs() }
            val intDir = File(dir, "int").apply { mkdirs() }
            val activity = mockk<Activity>(relaxed = true).apply {
                every { getExternalFilesDir(null) } returns extDir
                every { this@apply.filesDir } returns intDir
            }
            val longPayload = "A".repeat(4000) + "\n" + "B".repeat(100)
            mockkStatic(Log::class)
            try {
                every { Log.i(any(), any()) } returns 0
                AuditReportWriter.dispatchAuditOutputAsync(activity, longPayload, emitLogcat = true)
                AuditReportWriter.awaitAuditIoForTesting()
                verify(atLeast = 3) { Log.i(any(), any()) }
            } finally {
                unmockkStatic(Log::class)
            }
            assertThat(File(extDir, "layout_audit.json").readText()).isEqualTo(longPayload)
            assertThat(File(intDir, "layout_audit.json").readText()).isEqualTo(longPayload)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `WindowRootResolver covers classifyWindowLayer exact thresholds, token matching, cyclic ContextWrapper, and secondary visibility`() {
        assertThat(WindowRootResolver.classifyWindowLayer(null, isPrimary = true)).isEqualTo(WindowLayerInfo.WindowLayer.PRIMARY)
        assertThat(WindowRootResolver.classifyWindowLayer(null, isPrimary = false)).isEqualTo(WindowLayerInfo.WindowLayer.DIALOG)
        assertThat(WindowRootResolver.classifyWindowLayer(WindowManager.LayoutParams().apply { type = WindowManager.LayoutParams.TYPE_INPUT_METHOD }, false))
            .isEqualTo(WindowLayerInfo.WindowLayer.IME)
        assertThat(WindowRootResolver.classifyWindowLayer(WindowManager.LayoutParams().apply { type = WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW }, false))
            .isEqualTo(WindowLayerInfo.WindowLayer.SYSTEM_OVERLAY)
        assertThat(WindowRootResolver.classifyWindowLayer(WindowManager.LayoutParams().apply { type = WindowManager.LayoutParams.FIRST_SUB_WINDOW }, false))
            .isEqualTo(WindowLayerInfo.WindowLayer.POPUP)
        assertThat(WindowRootResolver.classifyWindowLayer(WindowManager.LayoutParams().apply { type = WindowManager.LayoutParams.FIRST_SUB_WINDOW - 1 }, false))
            .isEqualTo(WindowLayerInfo.WindowLayer.DIALOG)

        val appToken = mockk<IBinder>()
        val winToken = mockk<IBinder>()
        val otherToken = mockk<IBinder>()
        val primaryDecor = mockk<View>(relaxed = true).apply {
            every { applicationWindowToken } returns appToken
            every { windowToken } returns winToken
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
        }
        val win = mockk<Window>(relaxed = true).apply { every { decorView } returns primaryDecor }
        val activity = mockk<Activity>(relaxed = true).apply { every { window } returns win }
        val unrelatedCtx = mockk<Context>(relaxed = true)

        val cyclicCtx = object : ContextWrapper(null) {
            override fun getBaseContext(): Context = this
        }
        val candidateByWindowToken = mockk<View>(relaxed = true).apply {
            every { context } returns cyclicCtx
            every { applicationWindowToken } returns null
        }
        val paramsWin = WindowManager.LayoutParams().apply { token = winToken }
        assertThat(WindowRootResolver.isWindowAssociatedWithActivity(candidateByWindowToken, paramsWin, activity, primaryDecor)).isTrue()

        val paramsApp = WindowManager.LayoutParams().apply { token = appToken }
        assertThat(WindowRootResolver.isWindowAssociatedWithActivity(candidateByWindowToken, paramsApp, activity, primaryDecor)).isTrue()

        val paramsOther = WindowManager.LayoutParams().apply { token = otherToken }
        assertThat(WindowRootResolver.isWindowAssociatedWithActivity(candidateByWindowToken, paramsOther, activity, primaryDecor)).isFalse()

        val candidateMatchingAppToken = mockk<View>(relaxed = true).apply {
            every { context } returns unrelatedCtx
            every { applicationWindowToken } returns appToken
        }
        assertThat(WindowRootResolver.isWindowAssociatedWithActivity(candidateMatchingAppToken, null, activity, primaryDecor)).isTrue()

        val hiddenSecondary = mockk<View>(relaxed = true).apply {
            every { context } returns activity
            every { isShown } returns true
            every { visibility } returns View.INVISIBLE
            every { applicationWindowToken } returns appToken
        }
        val visibleOverlaySecondary = mockk<View>(relaxed = true).apply {
            every { context } returns activity
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { tag } returns "TAG_FLOW_DEBUGGER_OVERLAY"
            every { applicationWindowToken } returns appToken
        }
        WindowRootResolver.sdkIntProvider = { 29 }
        WindowRootResolver.windowInspectorViewsProvider = {
            listOf(primaryDecor, hiddenSecondary, visibleOverlaySecondary)
        }
        val roots = WindowRootResolver.resolveActiveRootViews(activity)
        assertThat(roots).containsExactly(primaryDecor)
    }
}
