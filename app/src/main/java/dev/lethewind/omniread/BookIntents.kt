package dev.lethewind.omniread

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.lethewind.omniread.omnipack.OmniPack
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

/** Wait for both the spatial window and the private library, including on a cold launch. */
internal class BookIntents : ViewModel() {
    val requests = Channel<Intent>(Channel.BUFFERED)

    fun receive(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) requests.trySend(intent)
    }

    override fun onCleared() {
        requests.close()
    }
}

internal val ComponentActivity.bookIntents get() = ViewModelProvider(this)[BookIntents::class.java]

internal fun ComponentActivity.receiveBooks(state: Bundle?) {
    val inbox = bookIntents
    addOnNewIntentListener(inbox::receive)
    if (state == null) intent?.let(inbox::receive)
}

private val extensions = setOf("pdf", "cbz", "zip", "omnipack")

/** Resolve only documents. No nested intents, arbitrary schemes or app-private file paths. */
internal fun Context.bookUri(intent: Intent): Uri? = try {
    require(intent.action == Intent.ACTION_VIEW)
    val data = intent.data
    val direct = if (data?.scheme == "omniread") {
        require(data.encodedAuthority == "open" && data.path.orEmpty() in listOf("", "/"))
        val query = data.getQueryParameters("uri")
        require(query.size <= 1)
        query.singleOrNull()?.toUri()
    } else data
    val clip = intent.clipData
    val uri = direct ?: clip?.let { items ->
        (0 until items.itemCount).firstNotNullOfOrNull { items.getItemAt(it).uri }
    } ?: IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
    requireNotNull(uri)
    require(uri.isHierarchical && !uri.path.isNullOrBlank() && uri.fragment == null)
    require('\u0000' !in uri.path.orEmpty())
    when (uri.scheme) {
        "content" -> {
            require(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            require(!uri.authority.isNullOrBlank() && uri.userInfo == null)
            require(uri.authority != packageName && !uri.authority.orEmpty().startsWith("$packageName."))
            uri
        }
        "file" -> {
            require(uri.authority.isNullOrEmpty() && uri.query == null)
            val file = File(requireNotNull(uri.path)).canonicalFile
            require(file.isFile && file.canRead() && file.extension.lowercase() in extensions)
            val privateRoots = listOf(dataDir, createDeviceProtectedStorageContext().dataDir)
            require(privateRoots.none { file.toPath().startsWith(it.canonicalFile.toPath()) })
            Uri.fromFile(file)
        }
        else -> null
    }
} catch (_: Exception) {
    null
}

/** The whole external path: resolve the document, then hold it to the hash the sender declared. */
internal suspend fun Library.importIntent(context: Context, intent: Intent, notice: (String) -> Unit): Book {
    val uri = withContext(Dispatchers.IO) { context.bookUri(intent) }
    return importFile(requireNotNull(uri), true, intent.getStringExtra(OmniPack.EXTRA_SHA256), notice)
}
