package dev.surfloader.manager.installer

import dev.surfloader.manager.ManagerApplication
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.utils.SubwayVersion
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ManagerApplication::class)
class InstallPermissionFlowTest {
    @Test
    fun requestAwaitAndCompletePermissionContinuation() {
        val runner = StepRunner(SubwayVersion("3.73.1"))

        assertFalse(runner.hasPendingInstallPermissionRequest())
        assertFalse(runner.awaitingInstallPermission)
        assertEquals(0, runner.installPermissionPrompt)

        val granted = runner.requestInstallPermission()
        assertTrue(runner.hasPendingInstallPermissionRequest())
        assertTrue(runner.awaitingInstallPermission)
        assertEquals(1, runner.installPermissionPrompt)

        runner.completeInstallPermission(true)
        assertFalse(runner.hasPendingInstallPermissionRequest())
        assertFalse(runner.awaitingInstallPermission)
        assertTrue(runBlocking { granted.await() })

        // Clearing (cancel/timeout path) resumes the waiting coroutine with false.
        val denied = runner.requestInstallPermission()
        assertEquals(2, runner.installPermissionPrompt)
        runner.clearPendingInstallPermission()
        assertFalse(runner.hasPendingInstallPermissionRequest())
        assertFalse(runner.awaitingInstallPermission)
        assertFalse(runBlocking { denied.await() })

        // A new request supersedes any still-pending one.
        val first = runner.requestInstallPermission()
        val second = runner.requestInstallPermission()
        assertFalse(runBlocking { first.await() })
        assertTrue(runner.hasPendingInstallPermissionRequest())
        runner.completeInstallPermission(true)
        assertTrue(runBlocking { second.await() })
    }
}
