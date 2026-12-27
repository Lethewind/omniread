package dev.lethewind.omniread

import android.annotation.SuppressLint
import android.app.Application
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import dev.lethewind.omniread.panels.registerPinWindows

class MainActivity : SpatialLaunchActivity() {
    // Lint inherits AndroidX Core's class restriction on this public Activity callback.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        dispatchPageKey(event) || super.dispatchKeyEvent(event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        dispatchPageKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        dispatchPageKey(event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        receiveBooks(savedInstanceState)
    }
}

class SpatialApp : Application() {
    override fun onCreate() {
        super.onCreate()
        launch {
            registerPinWindows()
            DefaultWindowContainer {
                AndroidView(factory = { ReadingDesk(it) }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
