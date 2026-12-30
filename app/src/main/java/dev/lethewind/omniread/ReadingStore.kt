package dev.lethewind.omniread

import android.content.Context
import android.util.AtomicFile
import dev.lethewind.omniread.library.ShelfSort
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Endpoint(
    val engine: Engine = Engine.OFFLINE,
    val url: String = "",
    val model: String = "",
    val visionModel: String = "",
    val sealedKey: String = "",
)

@Serializable
data class ShelfState(
    val progress: Map<String, Progress> = emptyMap(),
    val sources: List<Source> = emptyList(),
    val endpoint: Endpoint = Endpoint(),
    val spatialCore: Boolean = false,
    val omniPack: Boolean = true,
    val shelfSort: ShelfSort = ShelfSort.RECENT,
) {
    fun reading(id: String): Progress = progress[id] ?: Progress()
}

/** One writer per app, surviving view disposal. Only complete snapshots can supersede pending saves. */
class ReadingStore(private val root: () -> File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val initialLoad = Mutex()
    private val saves = Channel<ShelfState>(Channel.CONFLATED)
    private val failures = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file by lazy { AtomicFile(File(root(), "reading.json")) }
    private var loaded: ShelfState? = null
    val writeErrors = failures.asSharedFlow()
    var recovered = false
        private set
    val state: ShelfState get() = checkNotNull(loaded)
    /** On until the reader turns it off. */
    val omniPack: Boolean get() = loaded?.omniPack ?: true

    suspend fun load(): ShelfState = initialLoad.withLock {
        loaded?.let { return it }
        val snapshot = withContext(Dispatchers.IO) {
            try {
                json.decodeFromString<ShelfState>(file.readFully().decodeToString())
            } catch (_: FileNotFoundException) {
                ShelfState()
            } catch (_: IllegalArgumentException) {
                // Leave the damaged snapshot available for recovery and still open the library.
                val archive = File(root(), "reading-damaged-${System.currentTimeMillis()}.json")
                if (!file.baseFile.renameTo(archive)) throw IOException("无法保留损坏的阅读记录")
                recovered = true
                ShelfState()
            }
        }
        loaded = snapshot
        scope.launch {
            for (next in saves) {
                try {
                    save(next)
                } catch (_: IOException) {
                    failures.emit(Unit)
                }
            }
        }
        snapshot
    }

    private fun save(next: ShelfState) {
        val bytes = json.encodeToString(next).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (failure: IOException) {
            file.failWrite(stream)
            throw failure
        }
    }

    fun update(transform: (ShelfState) -> ShelfState) {
        val next = transform(state)
        loaded = next
        saves.trySend(next)
    }

    fun changeBook(id: String, transform: (Progress) -> Progress) {
        update {
            val next = transform(it.reading(id)).copy(updated = System.currentTimeMillis())
            it.copy(progress = it.progress + (id to next))
        }
    }

    companion object {
        private var application: Context? = null
        private var instance: ReadingStore? = null
        @Synchronized
        fun shared(context: Context): ReadingStore {
            val app = context.applicationContext
            if (application !== app) {
                instance?.scope?.cancel()
                application = app
                instance = ReadingStore { app.filesDir }
            }
            return checkNotNull(instance)
        }
    }
}
