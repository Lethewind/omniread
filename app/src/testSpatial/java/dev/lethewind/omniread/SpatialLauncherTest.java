package dev.lethewind.omniread;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import androidx.activity.ComponentActivity;
import com.pico.spatial.core.container.Form;
import com.pico.spatial.core.container.LengthUnit;
import com.pico.spatial.core.container.ManifestContainerSize;
import com.pico.spatial.core.container.WorldScaleType;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class SpatialLauncherTest {
    @Test
    public void picoSdkReadsTwoMeterMainWindowFromTheMergedManifest()
            throws PackageManager.NameNotFoundException {
        Application app = RuntimeEnvironment.getApplication();
        assertEquals("dev.lethewind.omniread", app.getPackageName());
        assertTrue(ComponentActivity.class.isAssignableFrom(MainActivity.class));
        // Robolectric implements the integer flag overload for merged manifest lookup.
        @SuppressWarnings("deprecation")
        ActivityInfo info = app.getPackageManager().getActivityInfo(
                new ComponentName(app, MainActivity.class), PackageManager.GET_META_DATA);
        Bundle metadata = info.metaData;
        ManifestContainerSize size = ManifestContainerSize.Companion.fromBundle(metadata, Form.PLANAR);
        assertEquals("omniread.main", metadata.getString("pico.spatial.windowcontainer.id"));
        assertEquals(LengthUnit.METERS, size.getUnit());
        assertEquals(2f, size.getWidth(), 0f);
        assertEquals(1.2f, size.getHeight(), 0f);
        assertEquals(WorldScaleType.FIXED.getValue(), metadata.getInt("pico.spatial.windowcontainer.worldscaletype"));
    }
}
