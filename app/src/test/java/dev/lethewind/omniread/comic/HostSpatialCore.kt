package dev.lethewind.omniread.comic

import java.io.File
import org.junit.Assume.assumeTrue

/** Loads the Linux build of the kernel. Each Robolectric class loader needs its own copy of the file. */
internal object HostSpatialCore {
    private val library by lazy {
        val built = File(checkNotNull(System.getProperty("omniread.spatialcore.hostLib")) { "host kernel not built" })
        val copy = File.createTempFile("spatialcore", ".so").apply { deleteOnExit() }
        built.copyTo(copy, overwrite = true)
        System.load(copy.absolutePath)
    }
    private val packaged = SpatialCore.loader

    fun install() {
        assumeTrue("host kernel is built on Linux only", System.getProperty("omniread.spatialcore.hostLib") != null)
        packaged.hashCode() // Capture the shipped loader before replacing it.
        SpatialCore.loader = { library }
        SpatialCore.reset()
    }

    fun restore() {
        SpatialCore.loader = packaged
        SpatialCore.reset()
    }
}
