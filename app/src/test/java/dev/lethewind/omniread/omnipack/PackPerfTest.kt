package dev.lethewind.omniread.omnipack

import dev.lethewind.omniread.Region
import dev.lethewind.omniread.SamplePageShadow
import dev.lethewind.omniread.SamplePdfShadow
import dev.lethewind.omniread.library.BookStore
import dev.lethewind.omniread.library.MAX_BOOK_BYTES
import dev.lethewind.omniread.library.copyChecked
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The JDK's management beans are not on the Android compile classpath. */
private object Jvm {
    private val factory = Class.forName("java.lang.management.ManagementFactory")
    private val pools = (factory.getMethod("getMemoryPoolMXBeans").invoke(null) as List<*>).map { it!! }
    private val pool = Class.forName("java.lang.management.MemoryPoolMXBean")
    private val usage = Class.forName("java.lang.management.MemoryUsage")
    private val heap = pools.filter { pool.getMethod("getType").invoke(it).toString() == "Heap memory" }
    private val threads = factory.getMethod("getThreadMXBean").invoke(null)!!
    private val allocated = Class.forName("com.sun.management.ThreadMXBean")
        .getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)

    private fun used(method: String) = heap.sumOf {
        usage.getMethod("getUsed").invoke(pool.getMethod(method).invoke(it)) as Long
    }

    fun allocatedBytes() = allocated.invoke(threads, Thread.currentThread().id) as Long

    fun peakDelta(block: () -> Unit): Long {
        System.gc()
        heap.forEach { pool.getMethod("resetPeakUsage").invoke(it) }
        val before = used("getUsage")
        block()
        return maxOf(0, used("getPeakUsage") - before)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [SamplePdfShadow::class, SamplePageShadow::class])
class PackPerfTest {
    @get:Rule val temp = TemporaryFolder()

    private fun measure(action: () -> Unit): JsonObject {
        repeat(2) { action() }
        var peak = 0L
        var allocated = 0L
        val times = (1..7).map {
            var millis = 0.0
            peak = maxOf(peak, Jvm.peakDelta {
                val bytes = Jvm.allocatedBytes()
                val started = System.nanoTime()
                action()
                millis = (System.nanoTime() - started) / 1e6
                allocated = maxOf(allocated, Jvm.allocatedBytes() - bytes)
            })
            millis
        }.sorted()
        return buildJsonObject {
            put("medianMillis", times[times.size / 2])
            put("maxMillis", times.last())
            put("runs", times.size)
            put("peakHeapDeltaBytes", peak)
            put("threadAllocatedBytes", allocated)
        }
    }

    @Test fun recordsValidationAndImportCostsAndKeepsHeapFarBelowThePayload() {
        val paper = temp.newFile("paper.omnipack").apply { writeBytes(Sample.bytes) }
        val large = temp.newFile("large.omnipack")
        val payload = 101L shl 20
        largePack(large, payload)
        val heaps = HashMap<String, List<Long>>()
        val cases = buildJsonObject {
            for ((case, file) in listOf("paper" to paper, "large" to large)) {
                val validate = measure { OmniPack.read(file) }
                val root = temp.newFolder("library-$case")
                val import = measure {
                    root.deleteRecursively()
                    val book = BookStore(root).importBooks {
                        add(case, pack = true) { out -> file.inputStream().use { it.copyChecked(out, MAX_BOOK_BYTES) } }
                    }.single()
                    val layout = PackStore.load(book.file.parentFile!!, book.id).layout!!
                    check(layout.pages.mapNotNull { PackText.read(it, Region(0f, 0f, 1f, 1f)) }.isNotEmpty())
                }
                heaps[case] = listOf(validate, import).map { it.getValue("peakHeapDeltaBytes").toString().toLong() }
                put(case, buildJsonObject {
                    put("fileBytes", file.length())
                    put("validate", validate)
                    put("importAndReadText", import)
                })
            }
        }
        File(Exchange.directory, "metrics/pico-omniread.json").apply { parentFile!!.mkdirs() }.writeText(
            buildJsonObject {
                put("app", "pico-omniread")
                put("jvm", System.getProperty("java.version"))
                put("largePayloadBytes", payload)
                put("cases", cases)
            }.toString(),
        )
        assertTrue("$heaps", heaps.getValue("large").all { it < payload / 2 })
    }
}
