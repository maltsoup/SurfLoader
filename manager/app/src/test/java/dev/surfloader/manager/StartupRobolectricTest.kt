package dev.surfloader.manager

import android.os.Looper
import androidx.core.content.res.ResourcesCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import dev.surfloader.manager.ui.activity.MainActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 30, 31, 33, 34], application = ManagerApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupRobolectricTest {
    @Test
    fun realApplicationAndMainActivityStart() {
        val app = ApplicationProvider.getApplicationContext<ManagerApplication>()
        assertNotNull(app)
        // WorkManager transitively requires Guava's ListenableFuture; excluding that
        // artifact used to crash the real app before the first frame.
        assertNotNull(Class.forName("com.google.common.util.concurrent.ListenableFuture"))
        assertNotNull(WorkManager.getInstance(app))
        assertNotNull(ResourcesCompat.getDrawable(app.resources, R.drawable.ic_launcher_background, null))
        assertNotNull(ResourcesCompat.getDrawable(app.resources, R.drawable.ic_launcher_foreground, null))

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity)
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(50)
        }
        assertFalse(activity.isFinishing)
        controller.pause().stop().destroy()
    }
}
