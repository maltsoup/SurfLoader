package dev.surfloader.manager.ui.activity

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.app.ActivityCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.ui.screen.home.HomeScreen
import dev.surfloader.manager.ui.screen.installer.InstallerScreen
import dev.surfloader.manager.ui.theme.RevengeManagerTheme
import dev.surfloader.manager.utils.Intents
import dev.surfloader.manager.utils.SubwayVersion
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.transitions.SlideTransition

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val version = intent.getStringExtra(Intents.Extras.VERSION)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                0
            )
        }

        val screen = if (intent.action == Intents.Actions.INSTALL && !version.isNullOrBlank()) {
            InstallerScreen(SubwayVersion(version))
        } else {
            HomeScreen()
        }

        setContent {
            RevengeManagerTheme {
                Navigator(screen) {
                    SlideTransition(it)
                }
            }
        }
    }
}
