package dev.lethewind.omniread

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.util.ReflectionHelpers

@Config(shadows = [SpatialContentShadow::class])
class SpatialReaderKeyDispatchTest : ReaderKeyDispatchTest()

// Robolectric lacks the headset's spatial container service. Keep the real activity and AndroidView.
@Implements(
    className = "com.pico.spatial.ui.platform.stub.delegate.SpatialActivityDelegateImpl",
    isInAndroidSdk = false
)
class SpatialContentShadow {
    @RealObject private lateinit var delegate: Any

    @Implementation fun setSpatialContent() {
        val activity = ReflectionHelpers.getField<ComponentActivity>(delegate, "activity")
        activity.setContent {
            AndroidView(factory = { ReadingDesk(it) }, modifier = Modifier.fillMaxSize())
        }
    }
}
