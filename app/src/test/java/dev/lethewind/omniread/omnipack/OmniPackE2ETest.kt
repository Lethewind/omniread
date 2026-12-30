package dev.lethewind.omniread.omnipack

import android.content.Intent
import android.net.Uri
import dev.lethewind.omniread.SamplePageShadow
import dev.lethewind.omniread.SamplePdfShadow
import dev.lethewind.omniread.bookUri
import dev.lethewind.omniread.importIntent
import dev.lethewind.omniread.library.BookLibrary
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Where the three parties of the end-to-end check meet. */
internal object Exchange {
    private val configured = System.getProperty("omnipack.exchange").orEmpty()
    val directory = File(configured.ifEmpty { "build/omnipack-exchange" }).absoluteFile

    fun inputs(): Map<String, File> {
        if (configured.isEmpty()) {
            val bundled = File(directory, "in/paper.omnipack")
            bundled.parentFile!!.mkdirs()
            bundled.writeBytes(Sample.bytes)
            return mapOf("paper" to bundled)
        }
        val found = File(directory, "in").listFiles().orEmpty().filter { it.name.endsWith(".omnipack") }
        check(found.isNotEmpty()) { "no inputs in $directory/in" }
        return found.sortedBy { it.name }.associateBy { it.name.removeSuffix(".omnipack") }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [SamplePdfShadow::class, SamplePageShadow::class])
class OmniPackE2ETest {
    private val app get() = RuntimeEnvironment.getApplication()

    /** The intent PicoDrop recorded, with the bytes it really read back behind its content URI. */
    private fun delivered(case: String): Intent? {
        val handoff = File(Exchange.directory, "handoff/$case")
        val record = File(handoff, "handoff.json")
        if (!record.isFile) return null
        val json = Json.parseToJsonElement(record.readText()).jsonObject
        if (!json.getValue("delivered").jsonPrimitive.boolean) return null
        fun text(name: String) = json.getValue(name).jsonPrimitive.content
        val intent = Intent(text("action"), Uri.parse(text("data")))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (intent.data?.scheme == "content") intent.setDataAndType(intent.data, text("mime"))
        val extras = json.getValue("extras").jsonObject
        intent.putExtra(OmniPack.EXTRA_CONTRACT, extras.getValue("contract").jsonPrimitive.content.toInt())
        intent.putExtra(OmniPack.EXTRA_SHA256, extras.getValue("sha256").jsonPrimitive.content)
        val content = checkNotNull(app.bookUri(intent)) { "$case: unusable intent" }
        shadowOf(app.contentResolver).registerInputStreamSupplier(content) {
            FileInputStream(File(handoff, "payload.bin"))
        }
        return intent
    }

    @Test fun importsWhatWasHandedOverAndRecordsWhatWasPersisted() = runBlocking {
        val library = BookLibrary(app)
        val root = File(app.filesDir, "library")
        for ((case, input) in Exchange.inputs()) {
            root.deleteRecursively()
            val intent = delivered(case) ?: Intent(Intent.ACTION_VIEW, Uri.fromFile(input))
            val output = File(Exchange.directory, "omniread/$case").apply {
                deleteRecursively()
                check(mkdirs())
            }
            val notices = mutableListOf<String>()
            var code: String? = null
            val started = System.nanoTime()
            val book = try {
                library.importIntent(app, intent, notices::add)
            } catch (refused: PackRefused) {
                code = refused.code
                null
            }
            val millis = (System.nanoTime() - started) / 1_000_000.0
            val status = when {
                book == null -> "rejected"
                notices.isNotEmpty() -> "degraded"
                else -> "ok"
            }
            if (book != null) {
                val sidecars = PackStore.load(book.file.parentFile!!, book.id)
                val persisted = OmniPack.Pack(book.id, book.file.length(), sidecars.layout, sidecars.brief, emptyList())
                File(output, "canonical.txt").writeBytes(OmniPack.canonical(persisted).toByteArray())
            } else {
                assertTrue("$case left files", root.listFiles().orEmpty().isEmpty())
            }
            File(output, "result.json").writeText(buildJsonObject {
                put("case", case)
                put("status", status)
                put("code", code)
                put("bookId", book?.id)
                put("importMillis", millis)
            }.toString())
            if (case == "paper") assertEquals("ok", status)
        }
    }
}
