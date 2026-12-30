package dev.lethewind.omniread

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import dev.lethewind.omniread.omnipack.PackRefused
import dev.lethewind.omniread.library.format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Credentials

val Engine.title get() = when (this) {
    Engine.OFFLINE -> "离线词典与摘要"
    Engine.OPENAI -> "OpenAI 兼容视觉模型"
    Engine.HOMEWIN -> "HomeWin 翻译桥"
}

val Protocol.title get() = when (this) {
    Protocol.HTTP -> "HTTP 目录"
    Protocol.WEBDAV -> "WebDAV"
    Protocol.OPDS -> "OPDS"
}

/** Every configuration and choice uses the same drawer. */
class DeskDialogs(
    private val context: Context,
    private val scope: CoroutineScope,
    private val store: ReadingStore,
    private val ai: VisionBridge,
    private val library: Library,
    private val drawer: Drawer,
    private val changed: () -> Unit,
    private val imported: (Book) -> Unit,
    private val removed: (Book) -> Unit,
) {
    private val credentials = mutableMapOf<Source, String>()

    fun close() = drawer.close()

    private fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    private fun cancel() = context.action("取消", tap = drawer::close)

    fun importBook(file: () -> Unit, tree: () -> Unit) {
        fun pick(action: () -> Unit) {
            drawer.close()
            action()
        }
        drawer.open("导入图书", "图书会复制到应用私有目录，原文件不受影响。", context.column().apply {
            stack(context.option(R.drawable.ic_file, "选择文件", "PDF、CBZ、ZIP 或单张图片") { pick(file) })
            stack(context.option(R.drawable.ic_folder, "选择目录", "一组漫画图片，或存放多本图书的文件夹") { pick(tree) })
        })
    }

    fun rescueNotes(save: () -> Unit, discard: () -> Unit, keep: () -> Unit) {
        fun choose(action: () -> Unit) {
            drawer.close()
            action()
        }
        drawer.open("上次导出留下的原批注包", "一次导出中断或未能写回，应用内保留了目标文件原来的内容。", context.column().apply {
            stack(context.option(R.drawable.ic_file, "另存原批注包", "选择位置保存，之后再次导出") { choose(save) })
            stack(context.option(R.drawable.ic_folder, "保留并继续导出", "原批注包留在应用内，下次导出时再询问") { choose(keep) })
            stack(context.option(R.drawable.ic_close, "丢弃并继续导出", "永久删除应用内的这份原批注包") { choose(discard) })
        })
    }

    fun bookmarks(progress: Progress, goTo: (Int) -> Unit) {
        val pages = progress.bookmarks.sorted()
        if (pages.isEmpty()) {
            message("点「加书签」标记当前页")
            return
        }
        drawer.open("书签", "共 ${pages.size} 处，点选即可跳转。", context.column().apply {
            for (page in pages) {
                val place = if (page == progress.page) "当前阅读位置" else "全书 ${100 * (page + 1) / progress.total.coerceAtLeast(1)}%"
                stack(context.option(R.drawable.ic_bookmark, "第 ${page + 1} 页", place) {
                    drawer.close()
                    goTo(page)
                }, 10)
            }
        })
    }

    private fun mark(card: View, active: Boolean) {
        card.isSelected = active
        card.background = if (active) context.surface(0x38FFFFFF, 20) else context.surface(Glass.fill, 20)
    }

    fun settings() {
        val current = store.state.endpoint
        // The switch acts at once, so leaving the drawer without saving has to put it back.
        val packsBefore = store.omniPack
        var saved = false
        var engine = current.engine
        val url = Field(context, "Base URL", "模型基址或桥接完整地址", current.url)
        val model = Field(context, "Model Name", "伴读模型名", current.model)
        val vision = Field(context, "Vision Model", "选填，默认使用伴读模型", current.visionModel)
        val hasKey = current.sealedKey.isNotEmpty()
        val token = Field(context, "API Key", if (hasKey) "••••••••  同一地址留空沿用" else "选填，本机加密保存", password = true)
        var clearKey = false
        var saving: Job? = null
        val forget = context.action("清除已存密钥") {
            clearKey = true
            token.input.text.clear()
            token.input.hint = "保存后清除，可重新填写"
        }
        val privacy = context.label("", 13, Ink.muted).apply { setLineSpacing(context.dp(4).toFloat(), 1f) }
        val cards = mutableMapOf<Engine, View>()
        fun choose(next: Engine) {
            engine = next
            cards.forEach { (key, card) -> mark(card, key == next) }
            val remote = next != Engine.OFFLINE
            listOf(url, model, token).forEach { it.visibility = if (remote) View.VISIBLE else View.GONE }
            vision.visibility = if (next == Engine.OPENAI) View.VISIBLE else View.GONE
            forget.visibility = if (remote && hasKey) View.VISIBLE else View.GONE
            privacy.text = if (remote) "提问时发送当前页及相关段落，框选与翻译只发送选区内容。密钥在本机加密保存，更换地址需重新填写。"
                else "词典与摘要都在设备上处理，不发送任何内容。"
        }
        val form = context.column().apply {
            fun engine(value: Engine, icon: Int, detail: String) {
                val card = context.option(icon, value.title, detail) { choose(value) }
                cards[value] = card
                stack(card, 10)
            }
            engine(Engine.OFFLINE, R.drawable.ic_offline, "默认，无需网络")
            engine(Engine.OPENAI, R.drawable.ic_spark, "图文问答与气泡翻译")
            engine(Engine.HOMEWIN, R.drawable.ic_network, "连接自建的翻译服务")
            stack(url, 22)
            stack(model)
            stack(vision)
            stack(token)
            stack(forget, 8)
            stack(privacy, 18)
            val packs = context.option(R.drawable.ic_contents, "OmniPack 论文包",
                "关闭后不导入新包，已导入的按 PDF 打开；保存后重开书籍生效") { card ->
                store.update { it.copy(omniPack = !it.omniPack) }
                mark(card, store.omniPack)
            }
            mark(packs, store.omniPack)
            stack(packs, 22)
        }
        choose(engine)
        drawer.open("阅读与 AI 设置", "", form) {
            saving?.cancel()
            token.input.text.clear()
            if (!saved && store.omniPack != packsBefore) store.update { it.copy(omniPack = packsBefore) }
        }
        drawer.footer(cancel(), context.action("保存", primary = true) {
            if (saving?.isActive == true) return@action
            url.accept()
            model.accept()
            token.accept()
            if (engine != Engine.OFFLINE && serverAddress(url.value) == null) {
                url.reject("填写 HTTP(S) 地址，认证请用访问令牌")
                return@action
            }
            if (engine == Engine.OPENAI && model.value.isBlank()) {
                model.reject("请填写服务提供的模型名")
                return@action
            }
            fun activate(endpoint: Endpoint, value: String) {
                saved = true
                store.update { it.copy(endpoint = endpoint) }
                ai.configure(endpoint, value)
                drawer.close()
                changed()
            }
            if (engine == Engine.OFFLINE) {
                activate(current.copy(engine = engine), "")
                return@action
            }
            val replacement = token.value
            if (replacement.length > 4096 || replacement.any { it.code !in 33..126 }) {
                token.reject("请检查密钥长度、空格和特殊字符")
                return@action
            }
            val endpoint = Endpoint(engine, url.value, model.value, vision.value)
            val keep = hasKey && !clearKey && endpoint.url == current.url && replacement.isEmpty()
            if (!keep && replacement.isEmpty()) {
                activate(endpoint, "")
                return@action
            }
            saving = scope.launch {
                try {
                    val (saved, value) = withContext(Dispatchers.IO) {
                        val keys = ServiceKeys()
                        val encrypted = if (keep) current.sealedKey else keys.seal(endpoint.url, replacement)
                        val saved = endpoint.copy(sealedKey = encrypted)
                        saved to keys.read(saved)
                    }
                    activate(saved, value)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    token.reject("本机密钥库不可用，请重新填写或清除密钥")
                }
            }
        })
    }

    fun manage(books: List<Book>) {
        drawer.open("管理图书", "选择要从书架删除的本地图书。", context.column().apply {
            for (book in books) {
                val state = book.damage?.title ?: "${book.pageCount} 页"
                stack(context.option(R.drawable.ic_trash, book.title, "${book.format} · $state") { remove(book) })
            }
        })
    }

    /** Nothing is removed until the reader says so. */
    fun damaged(book: Book, again: () -> Unit) {
        val damage = book.damage ?: return
        val notes = store.state.reading(book.id).notes.size
        val kept = if (notes == 0) "阅读记录仍保留" else "阅读记录和 $notes 条批注仍保留"
        val next = if (book.sample) "内置示例会在下次启动时自动恢复。" else "其他图书不受影响。"
        drawer.open("「${book.title}」${damage.title}", "应用内的副本无法打开，$kept。$next", context.column().apply {
            if (!book.sample) {
                stack(context.option(R.drawable.ic_file, "重新导入", "选择同一份原文件，恢复后沿用现有记录") {
                    drawer.close()
                    again()
                })
                stack(context.option(R.drawable.ic_trash, "从书架移除", "将同时删除本书的阅读记录和批注，需再次确认") { remove(book) })
            }
        })
        drawer.footer(context.action("暂时保留", tap = drawer::close))
    }

    fun remove(book: Book) {
        if (book.sample) return
        drawer.open("删除「${book.title}」？", "将删除本机副本、阅读记录、译文和笔记。原文件仍保留在导入位置。", View(context))
        drawer.footer(cancel(), context.action("删除图书") {
            drawer.close()
            removed(book)
        }.apply { setTextColor(Ink.alert) })
    }

    fun remove(source: Source) {
        drawer.open("移除「${source.name}」？", "已缓存的图书仍保留在书架。", View(context))
        drawer.footer(cancel(), context.action("移除书源") {
            credentials.remove(source)
            store.update { it.copy(sources = it.sources - source) }
            drawer.close()
            changed()
        }.apply { setTextColor(Ink.alert) })
    }

    fun edit(before: Source?, suggested: Protocol = Protocol.HTTP) {
        var protocol = before?.protocol ?: suggested
        val title = Field(context, "名称", "选填，默认使用主机名", before?.name.orEmpty())
        val url = Field(context, "地址", "HTTP(S) 目录或订阅地址", before?.url.orEmpty())
        val user = Field(context, "用户名", "选填")
        val password = Field(context, "密码", "仅保留在本次会话", password = true)
        val tabs = mutableMapOf<Protocol, TextView>()
        fun choose(next: Protocol) {
            protocol = next
            tabs.forEach { (key, tab) -> tab.select(key == next) }
        }
        val form = context.column().apply {
            stack(context.row().apply {
                val inset = context.dp(4)
                setPadding(inset, inset, inset, inset)
                background = context.rounded(Glass.well, PILL)
                for (entry in Protocol.entries) {
                    val tab = context.action(entry.title) { choose(entry) }
                    tabs[entry] = tab
                    addView(tab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
            })
            stack(url, 20)
            stack(title)
            stack(user)
            stack(password)
        }
        choose(protocol)
        drawer.open(if (before == null) "添加书源" else "编辑书源", "连接局域网或公网上的图书目录。", form)
        drawer.footer(cancel(), context.action("保存并浏览", primary = true) {
            val address = serverAddress(url.value)
            if (address == null) {
                url.reject("请填写不含账号、查询参数或片段的 HTTP(S) 地址")
                return@action
            }
            val source = Source(title.value.ifBlank { address.host }, address.toString(), protocol)
            val saved = store.state.sources.filterNot { it == before || it == source }
            store.update { it.copy(sources = saved + source) }
            if (before != null) credentials.remove(before)
            if (user.value.isNotEmpty()) {
                credentials[source] = Credentials.basic(
                    user.input.text.toString(), password.input.text.toString(), Charsets.UTF_8,
                )
            }
            changed()
            browse(source)
        })
    }

    fun browse(source: Source) {
        val list = ListView(context).apply {
            divider = null
            dividerHeight = context.dp(8)
            isVerticalScrollBarEnabled = false
            selector = context.rounded(0)
        }
        val history = mutableListOf(Entry(source.name, source.url, true))
        var job: Job? = null
        drawer.open(source.name, "", list, scroll = false) { job?.cancel() }
        lateinit var up: TextView
        fun ready(value: Boolean) {
            list.isEnabled = value
            list.alpha = if (value) 1f else .5f
            up.isEnabled = history.size > 1
            up.alpha = if (up.isEnabled) 1f else .4f
        }

        fun loadFolder() {
            val folder = history.last()
            drawer.title(folder.title)
            drawer.describe("正在读取…")
            ready(false)
            job?.cancel()
            job = scope.launch {
                val entries = try {
                    library.browse(source, folder.url, credentials[source])
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    drawer.describe("读取失败，请检查书源地址与登录信息")
                    list.adapter = null
                    return@launch
                }
                drawer.describe(if (entries.isEmpty()) "目录中没有支持的文件" else "${source.protocol.title} · ${entries.size} 项")
                list.adapter = EntryList(entries)
                ready(true)
                list.setOnItemClickListener { _, _, index, _ ->
                    val item = entries[index]
                    if (item.directory) {
                        history.add(item)
                        loadFolder()
                    } else {
                        drawer.describe("正在缓存 · ${item.title}")
                        ready(false)
                        up.isEnabled = false
                        job = scope.launch {
                            try {
                                val notices = mutableListOf<String>()
                                val book = library.download(source, item, credentials[source], notices::add)
                                notices.forEach(::message)
                                drawer.close()
                                imported(book)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (refused: PackRefused) {
                                drawer.describe(refused.message.orEmpty())
                                ready(true)
                            } catch (_: Exception) {
                                drawer.describe("下载失败，点选文件重试")
                                ready(true)
                            }
                        }
                    }
                }
            }
        }
        up = context.action("上级目录", icon = R.drawable.ic_back) {
            if (history.size > 1) history.removeAt(history.lastIndex)
            loadFolder()
        }
        drawer.footer(up, context.action("编辑书源", icon = R.drawable.ic_edit) { edit(source) })
        loadFolder()
    }

    private inner class EntryList(private val entries: List<Entry>) : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val entry = entries[position]
            val image = if (entry.directory) R.drawable.ic_folder else R.drawable.ic_download
            return context.option(image, entry.title, if (entry.directory) "目录" else "下载到书架") {}.apply {
                // The list owns selection, including for a remote or keyboard.
                setOnClickListener(null)
                isClickable = false
                isFocusable = false
            }
        }
    }
}
