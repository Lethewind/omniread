# OmniRead Spatial 架构说明

本文档基于仓库当前提交中的真实源码撰写，描述 OmniRead Spatial 的模块契约、双变体（`spatial` / `compat3d`）隔离与生命周期、核心数据流、IO 与缓存策略、对照面板机制以及单元与视觉测试边界。

---

## 1. 模块划分与核心契约

应用采用单 Gradle 模块（`:app`）内按职责分包与双 Product Flavor 源码集并行的组织方式：

| 包 / 源码集相对路径 | 核心职责 | 关键文件 |
| --- | --- | --- |
| `app/src/main/java/dev/lethewind/omniread/` | 宿主容器、书架、顶栏、对话框、SAF 文件编排、全局持久化、视觉推理桥接与跨模块接口契约 | `Books.kt`、`Reader.kt`、`ReadingDesk.kt`、`ReadingBar.kt`、`Shelf.kt`、`DeskDialogs.kt`、`Documents.kt`、`ReadingStore.kt`、`VisionBridge.kt`、`DeskStyle.kt`（配色与烟熏玻璃面板）、`Backdrops.kt`（环境光与书封）、`Ornament.kt`（悬浮胶囊与托盘） |
| `app/src/main/java/dev/lethewind/omniread/library/` | 私有离线书库、SAF 单文件/目录导入、格式与完整性校验、漫画分页解码、PDF 封面与远端书源目录/下载 | `BookLibrary.kt`、`BookStore.kt`、`Documents.kt`、`Pages.kt`、`Catalog.kt`、`RemoteBooks.kt`、`Names.kt` |
| `app/src/main/java/dev/lethewind/omniread/comic/` | 漫画微弧布局、页码配对、异步解码缓存、原位气泡翻译、亮区气泡检测、本地词典与偏头翻页 | `ComicReader.kt`、`ComicSurface.kt`、`ComicImages.kt`、`ComicLayout.kt`、`PagePainter.kt`、`Bubbles.kt`、`Translation.kt`、`HeadTurn.kt` |
| `app/src/main/java/dev/lethewind/omniread/study/` | PDF 锁控渲染、视口与 512×512 分块调度、纸色滤镜、框选撕页、侧栏目录/伴读/笔记与 Markdown 导出 | `StudyReader.kt`、`StudyPageView.kt`、`StudySidebar.kt`、`StudyDocument.kt`、`PageGeometry.kt`、`TextLayout.kt`（分栏与框选取字）、`StudySearch.kt`、`StudyNotes.kt`、`Companion.kt` |
| `app/src/main/java/dev/lethewind/omniread/panels/` | 对照卡集合调度、卡片渲染、视口内可拖拽悬浮卡与多窗口绑定/超时降级状态机 | `PanelSet.kt`、`PinCard.kt`、`FloatingPanels.kt`、`WindowPanels.kt` |
| `app/src/spatial/java/dev/lethewind/omniread/` | PICO Spatial 入口与独立空间子窗口容器注册 | `MainActivity.kt`、`panels/PinPanels.kt` |
| `app/src/compat3d/java/dev/lethewind/omniread/` | 常规 Android 入口与视口内悬浮对照卡适配 | `MainActivity.kt`、`panels/PinPanels.kt` |

### 1.1 关键接口与数据契约

1. **书库契约（`Books.kt`）**
   - `Book(id, title, kind, file, sample, pageCount)` 代表已落盘到私有目录的完整副本。`Kind` 为 `COMIC` 或 `PDF`，内部页码从 0 开始，界面与导出文件从 1 开始。
   - `Library`：所有 `suspend` 方法（`books`、`importFile`、`importTree`、`browse`、`download`、`cover`、`openComic`）必须将阻塞 IO 调度离主线程（`BookLibrary` 统一使用 `runInterruptible(Dispatchers.IO)`）。
   - `ComicPages : Closeable`：由 `ComicReader` 持有并负责关闭；`count`、`size(page)`、`decode(page, maxEdge)`、`decodeBand(page, top, bottom)` 仅在 IO 调度器上调用。

2. **阅读器与宿主会话契约（`Reader.kt`）**
   - `Reader(context) : FrameLayout, Closeable`：统一对外暴露 `goTo(page)`、`handleKey(event)`、`onBack()` 与 `close()`，供 `ReadingDesk` 屏蔽漫画与 PDF 阅读器差异。
   - `ReaderSession`：宿主向阅读器注入的唯一通信边界，包含 `book`、`progress`、`directory`（该书专属研读目录）、`scope`、`ai`、`panels`，以及全部限定在主线程触发的回调：`report(page, total, comic)`、`updateStudy(pins, notes)`、`toggleBookmark(page)`、`updateCaptions(captions)`、`toggleChrome()`、`message(text)`、`export(name, markdown)`。
   - `Inference`：暴露当前 `engine`（`OFFLINE` / `OPENAI` / `HOMEWIN`）与 `suspend fun ask(prompt, image): String?`。约定不可用或离线时返回 `null`，由各阅读器按领域自行回退本地逻辑。
   - `Panels : Closeable`：约定平台变体拥有悬浮视图/独立窗口的生命周期，阅读器拥有 `Pin` 数据集合；每次 `show(directory, pins, jump, dismiss, select)` 传入完整当前快照。

3. **持久化模型契约（`Reader.kt`、`Books.kt`、`ReadingStore.kt`）**
   - `Region(left, top, right, bottom)`：构造时强制校验 `0 <= left < right <= 1` 且 `0 <= top < bottom <= 1`，始终锚定原页归一化坐标，独立于缩放比例、纸色主题与漫画微弧形变。
   - `Progress`：`page`、`total`、`updated`、`bookmarks`、`pins`、`notes`、`captions`、`comic`，全部字段具默认值。`ComicView` 保留排版模式、方向、封面设置与页内相对偏移。
   - `ShelfState`：聚合 `progress: Map<String, Progress>`、`sources: List<Source>`、`endpoint: Endpoint`；序列化使用 `kotlinx.serialization.json.Json { ignoreUnknownKeys = true }`，保证旧版缺失字段取默认值、新版新增未知字段可向后兼容忽略。

---

## 2. 双变体隔离与生命周期

### 2.1 编译、清单与边界隔离

在 `app/build.gradle` 中通过 `flavorDimensions += 'mode'` 划分 `spatial` 与 `compat3d` 两个变体：

| 维度 | `spatial` 变体 | `compat3d` 变体 |
| --- | --- | --- |
| 包名 / `minSdk` / ABI | `dev.lethewind.omniread` / API 35 / `arm64-v8a` | `dev.lethewind.omniread.compat3d` / API 32 / 全默认 ABI |
| 空间 SDK 依赖 | `com.pico.spatial:bom:6.3.4`（`foundation`、`core`、`ui:platform`、`ui:foundation`、`ui:design`）+ `activity-compose` | 无任何 `com.pico.spatial.*` 依赖；仅引入 `androidx.compose.runtime:runtime-android` 供 Compose 编译插件使用 |
| 依赖冲突排除 | `configurations.configureEach` 对所有含 `spatial` 的配置排除 `androidx.compose.ui:{ui,ui-graphics,ui-text}` 与 `androidx.compose.foundation:foundation` | 不做该排除 |
| 清单配置 | `app/src/spatial/AndroidManifest.xml`：要求 `android.hardware.vr.headtracking`；声明 `SpatialApp`、`SpatialLaunchActivity` 子类 `MainActivity` 及 `pico.spatial.windowcontainer.*` 元数据（主容器 ID `omniread.main`，默认 `2.0x1.2 meters`） | `app/src/compat3d/AndroidManifest.xml`：标准 `ComponentActivity` 子类 `MainActivity`，声明 `<layout android:defaultWidth="1360dp" android:defaultHeight="820dp" />` |
| 入口承载方式 | `SpatialApp.onCreate()` 调用 `launch { registerPinWindows(); DefaultWindowContainer { AndroidView(factory = { ReadingDesk(it) }) } }` | `MainActivity.onCreate()` 直接 `setContentView(ReadingDesk(this))` |
| 对照面板桥接 | `app/src/spatial/java/dev/lethewind/omniread/panels/PinPanels.kt`：优先走 `WindowPanels`（4 个预注册 `WindowContainer`），未注册/异常/超时时自动降级 `FloatingPanels` | `app/src/compat3d/java/dev/lethewind/omniread/panels/PinPanels.kt`：直接委托 `PanelSet(FloatingPanels(overlay)::render)` |

**机械隔离门禁（`tools/check-boundaries.py`）**：
- `app/src/main/` 禁止出现 `com.pico.spatial` 与 `compat3d` 标识；
- `app/src/spatial/` 禁止出现 `compat3d` 标识；
- `app/src/compat3d/` 源码及 `--compat-apk` 产物的 DEX `string_ids` 与二进制 `AndroidManifest.xml` 字符串池均禁止出现 `com.pico.spatial` 或 `pico.spatial`（零硬引用门禁）。

### 2.2 生命周期与协程作用域层级

```mermaid
flowchart TD
    A["进程级 / Application：ReadingStore.shared (IO SupervisorJob)，spatial 另在 SpatialApp.launch 注册 4 个 PinWindow"] --> B["视图宿主 ReadingDesk：onAttachedToWindow 创建 MainScope，注册 BackCallback 与 Documents (SAF)"]
    B --> C["阅读会话 ReadingDesk.Session：子 SupervisorJob + PinPanels(overlay)"]
    C --> D["ComicReader：LifecycleObserver 控制 HeadTurn，ComicImages 独立 IO 排队释放 ComicPages"]
    C --> E["StudyReader：子 SupervisorJob + StudyDocument(PdfRenderer)，finally 在 NonCancellable+IO 关闭"]
    E --> F["StudySidebar：每次切换面板创建可取消子 Job"]
```

关键生命周期约束：
- **`ReadingStore` 穿越视图销毁**：按 `applicationContext` 单例持有独立 IO 作用域，确保最后一次阅读进度写盘不会因 Activity 重建或视图卸载而截断。
- **`ReadingDesk` 挂载与卸载**：`onAttachedToWindow` 装配 `DeskDialogs`、`Shelf`、`Documents`、返回回调并收集 `store.writeErrors`；`onDetachedFromWindow` 依次关闭对话框、移除返回回调、注销三个 SAF `ActivityResultRegistry` 通道（`omniread.file`、`omniread.tree`、`omniread.create`）、调用 `closeReader()` 并取消 `MainScope`。
- **SAF 导出跨重建续接（`Documents.kt`）**：点击导出 Markdown 时，内容先写入 `cacheDir/pending-excerpt.md` 再启动 `CreateDocument` 选择器；即使系统选择器拉起期间宿主重建，返回 URI 后仍能将暂存文件写入目标位置并清理暂存文件。
- **漫画安全关闭（`ComicReader` & `ComicImages`）**：`ComicReader.close()` 取消渲染与翻译协程后，通过 `ComicImages.close()` 在独立 `CoroutineScope(Dispatchers.IO)` 上排队获取 `mutex`，等待正在进行中的解码完成后再清空缓存并关闭底层 `ZipFile`/文件流，既避免在解码中途关闭句柄，也避免阻塞主线程。
- **传感器精确启停（`ComicReader`）**：通过 `findViewTreeLifecycleOwner()?.lifecycle` 监听 `onResume`/`onPause`，结合 `onWindowFocusChanged`、`onVisibilityAggregated`、`onDetachedFromWindow` 及气泡编辑态 `editing` 标志统一判定是否监听传感器。
- **PDF 安全关闭（`StudyReader` & `StudyDocument`）**：初始化协程在 `document.open()` 后调用 `awaitCancellation()`，在 `finally` 块中于 `NonCancellable + Dispatchers.IO` 下持 `StudyDocument.lock` 关闭 `PdfRenderer`，保证不会与在途分块渲染或文本抽取并发访问同一 `PdfRenderer` 实例。

---

## 3. 核心数据流

### 3.1 书库加载、导入与远端下载

```mermaid
flowchart LR
    S1["内置 Assets 样本：samples/comic.cbz 与 paper.pdf"] --> BS["BookStore：临时目录 .import-* + SHA-256 + 校验"]
    S2["SAF 文件 / 目录：Documents -> DocumentTree"] --> BS
    S3["HTTP / WebDAV / OPDS：RemoteBooks + Catalog"] --> BS
    BS -- "同文件系统 renameTo 原子发布" --> LIB["私有书库：filesDir/library/bookId/"]
    LIB --> RD["ReadingDesk"]
    RD --> SH["Shelf 网格与 20 MiB 封面 LRU"]
```

- 首次列出书库时，若私有目录中尚无 `sample-comic-2` / `sample-paper`，自动从 APK assets 拷贝落盘。
- 两个入口 Activity 通过 `BookIntents` 接收首次和后续打开请求。书架就绪后依次校验 URI、复制和打开，内容校验通过才切换阅读器。
- `BookIndex` 在发布前生成封面、页数及按页文本或漫画文件名索引。升级时扫描并补建旧书索引。列出书架时只检查文件是否存在和文件头，打开失败后由 `BookStore.inspect` 用内容 SHA-256 判定是否损坏；损坏的副本保留在书架上，重新导入同一文件时原位替换。删除操作校验书库 ID 和实际副本路径后先移出可见书架，再清理阅读记录和每书缓存。
- 目录导入（`DocumentTree`）将同目录下的支持图片按 `naturalOrder` 排序打包为无压缩 CBZ（文件名为 5 位零填充序号，屏蔽不同存储提供方枚举顺序与重名干扰），并递归导入子目录内的 PDF/CBZ/ZIP。
- 所有导入与下载均先在 `.import-*` 临时目录写入并做头魔数校验、ZIP 全页 CRC32 与尺寸校验（或非内置 PDF 首页打开校验），再持 `publicationLock` 原子重命名发布，异常时回滚本次新建目录。

### 3.2 漫画微弧渲染、偏头翻页与气泡翻译

```mermaid
flowchart LR
    IN["触控 / 按键 / HeadTurn(TiltGate)"] --> CR["ComicReader"]
    CR --> CI["ComicImages (Mutex 串行 IO)"]
    CI --> CL["ComicLayout：双页配对 / 单页 / 条漫 + Bend 参数"]
    CI --> CP["ComicPages 整页或长图分段解码"]
    CL --> PP["PagePainter：40x12 drawBitmapMesh 微弧变形 + 原位贴字"]
    CP --> PP
    PP --> CS["ComicSurface：绘制成品帧 + 逆向 Bend 命中测试"]
    CR --> CT["ComicTranslator：VisionBridge -> 样本清单 -> JapaneseDictionary"]
    CT --> CR
    CR -- "updateCaptions" --> RS["ReadingStore (AtomicFile)"]
```

- **统一形变与逆向命中**：`Bend` 定义横向抛物线微弧（双页跨页共享同一条连续弧线，条漫相邻页共享垂直位移无裂缝）；`PagePainter.render` 与 `ComicSurface` 命中测试、`BoxDrag` 拖拽缩放共用同一组 `project`/`inverse` 公式，保证触控点、选框手柄与渲染译文像素对齐。
- **翻译降级链**：在编辑态或样本点击触发翻译时，依次执行：① 若允许优先样本且命中 `samples/comic.json` 直接返回；② 检查 `(Bubble, Engine, revision)` 内存缓存；③ 非离线模式调用 点按时捕获的 `Inference.ask(prompt, crop)`，仅上传气泡裁切图；④ 失败或离线时回退 `samples/comic.json` 或 `JapaneseDictionary.recognize(crop)`（24×24 模板匹配）。结果同时写入 `ReadingStore`。自动译文每书保留最近 160 条，手工修改独立保存。更改服务配置会递增版本号，重新翻译时按新版本查询缓存。

### 3.3 PDF 研读、撕页、伴读与笔记导出

```mermaid
flowchart LR
    SD["StudyDocument (Mutex 控 PdfRenderer)"] --> SPV["StudyPageView：预览图 + 512x512 分块 LRU + 纸色滤镜"]
    SPV -- "归一化 Region 框选" --> SR["StudyReader"]
    SR -- "document.save (2048px PNG)" --> DIR["filesDir/study/bookUuid/"]
    SR --> SN["StudyNotes (<=4 Pins + Notes)"]
    SN -- "updateStudy" --> RS["ReadingStore"]
    SN -- "panels.show" --> PN["PinPanels (WindowPanels / FloatingPanels)"]
    SR --> SB["StudySidebar：目录 / 伴读 / 笔记"]
    SB --> AC["askCompanion：VisionBridge -> localAnswer 离线摘要"]
    SB -- "markdown() 内联 Base64 PNG" --> DOC["Documents (SAF CreateDocument)"]
```

- **缩放与高清分块**：`StudyPageView` 先加载长边 `1120 px` 全页预览图，随后按 `Viewport.visibleTiles()`（将缩放分辨率向上取整到 `1/8` 步进以复用微小捏合缓存）经 40 ms 防抖后在 IO 线程逐块渲染 `512×512` 位图；当前页全部清晰后再按翻页方向依次预渲染前后各一页，翻页或缩放会取消尚未开始的任务；纸色主题（原色/暖纸/护眼深色）仅作为绘制阶段的 `ColorMatrixColorFilter`，不影响底层原始位图与摘图保存。
- **跳转高亮**：`StudyReader.show` 对简报引用等带选区的跳转标出目标区域，对检索结果由 `StudyDocument.locate` 按行定位（先查版面结构，再查平台文字）。`StudyPageView.spots` 使用归一化页面坐标，与选区状态分离，每帧按当前 `Viewport` 换算，强度由 `Spotlight` 计算，2.2 秒后清除。
- **伴读文本来源与回退**。`StudyDocument` 读取内置样本清单或导入时的按页索引。API 35 起支持 `PdfRenderer.Page.textContents` 和选区文字。选区由 `TextLayout` 按行判定，阈值集中在 `SelectionRules`。平台只给整页文字时，先选中全部字符取得每行边界，再逐行读取。S 扩展 13 起可用 `PdfRendererPreV` 建立整页索引。`readingContext` 按页切段并使用 BM25 选取正文。局部框选只提供选区内的内容。引用跳转校验材料页码，无法联网时回退到本地摘录、笔记和图像分布摘要。

### 3.4.0 OmniPack 导入与读取

代码在 `omnipack/`。`OmniPackContract.kt` 与 PicoDrop 共用，不在本仓库单独修改。

- 导入在 `BookStore.Batch.add` 中按内容识别：容器先复制到暂存目录并核对发送方声明的 SHA-256，PDF 流式写成 `book.pdf`，书籍 id 为 PDF 的哈希。任何拒收都随暂存目录一起清除。
- 通过校验的 `layout-ast.json`、`memory-brief.json` 存在书籍目录下的 `omnipack-<uuid>/`，由 `omnipack.current` 指针原子切换（`PackStore`）。读取时再次校验。
- `PackText` 从版面结构得到页面文字、框选（面积覆盖至少 65%，并限定主栏）、大纲与引用位置；没有结果时回退到原有提取。
- `NotesArchive` 读写 `.omninotes.zip`（`omnipaper.omninotes.v1`）。`NotesMerge.plan` 决定导入结果：先比位置（坐标取千分位）和文字，再比批注 id 与导出时间。导入的批注在 `Note.origin` 中记录 id 和时间，再次导出沿用原 id。导出时间缺失而内容冲突时两条都保留。
- 开关保存在 `reading.json` 的 `omniPack` 字段，缺省为开。

### 3.4 状态持久化流

`ReadingStore` 采用单写者通道模型：主线程调用 `update` / `changeBook` 后立即更新内存中的 `loaded` 快照并向 `Channel<ShelfState>(Channel.CONFLATED)` 发送完整快照；后台唯一 IO 协程串行读取最新快照并通过 `AtomicFile` 写入 `filesDir/reading.json`（先写临时文件再原子替换），连续快速操作自动合并为最新全量状态；IO 异常通过 `writeErrors` `MutableSharedFlow` 通知 `ReadingDesk` 弹出提示。若读取时发现 JSON 损坏，先将原文件保存在应用私有目录，再重建空记录并告知用户。

---

## 4. IO、存储布局与缓存护栏

### 4.1 私有磁盘布局

| 相对路径（基于应用目录） | 写入方式与内容 | 生命周期 / 清理策略 |
| --- | --- | --- |
| `filesDir/reading.json` | `AtomicFile` 写入进度、书签、图卡、笔记、译文、书源和推理配置。API Key 经 Android Keystore AES-GCM 加密，服务地址作为附加认证数据 | 随应用持久化 |
| `filesDir/library/<id>/index/` | `cover.jpg`、`count`、`pages.json`。PDF 索引限制为每页 24,000 字符、全书 400 万字符 | 随导入书目删除 |
| `filesDir/study/<uuid>/bubbles/` | 裁片像素、尺寸和模型范围的 SHA-256 对应一条译文。命中时直接复用 | 每书 160 条，单条至多 4096 字节 |
| `filesDir/library/<id>/` | `title.txt` + `book.pdf` / `book.cbz` / `page.img`；样本使用固定 ID（`sample-comic-2`、`sample-paper`；已停用的 `sample-comic` 会在列出书库时移除），导入图书使用内容 SHA-256 十六进制作为目录名去重 | 临时目录 `.import-*` 用毕递归清理；发布目录持久化 |
| `filesDir/study/<uuid>/study-<pinId>.png` | `<uuid>` 为 `UUID.nameUUIDFromBytes(book.id)`；存放 2048 px 摘图 PNG | 持久化供对照卡与 Markdown 导出复用；若原图缺失，`imageBytes()` 会按 `(page, region)` 从原 PDF 重渲 |
| `cacheDir/pending-excerpt.md` | 导出 Markdown 的暂存文件 | 写入 SAF 目标或取消选择后立即删除 |

### 4.2 内存缓存与解码约束

| 组件 | 缓存结构与上限 | 解码 / 失效策略 |
| --- | --- | --- |
| `Shelf.covers` | `LruCache<String, Bitmap>` 20 MiB | 封面解码最大边 `800 px` |
| `ComicImages.bitmaps` | `LruCache<Edition, Bitmap>` 64 MiB | 整页解码长边上限 `2560 px`。条漫高度超过 2560 px 且大于两倍宽度时，通过 `BitmapRegionDecoder` 以半页宽为步长对齐可见行区间，单段最多约 4 百万像素。译文和触控坐标均锚定原页。按 `(page, bend, patches, vertical, band)` 缓存成品图，叠加译文复用已弯曲原图。开启精修后翻页先用原有效果，`warm` 在页锁之外绘制精修版并预热下一页；关闭阅读器时 `evictAll()` |
| `ComicImages.detections` | `LruCache<Edition, List<Region>>` 24 页或分段 | 亮区气泡检测先缩至长边 `≤ 720 px` 执行 BFS 连通域扫描 |
| `ComicTranslator.cache` | `LruCache<Request, Speech>` 160 条 | 按 `(Bubble, Engine, revision)` 缓存译文 |
| `PageBitmaps`（`StudyDocument.bitmaps`） | 全页预览 16 MiB，高清分块 48 MiB，均为 LRU | 分块尺寸 `512×512`，最大缩放 `16x`。只保留当前页的当前倍率与适合页面倍率，以及相邻页的适合页面倍率；关闭文档时清空 |
| `StudyDocument.articles` | `LruCache<Int, PageText>` 80 页 | 缓存整页提取文本；关闭文档时 `evictAll()` |
| `PinCard.readPreview` | 无全局缓存，随视图生命周期 | 读取前校验 `canonicalFile` 位于书目录内（防路径穿越），采样至最大边 `1536 px`，视图脱离窗口即清空 drawable |

### 4.3 输入校验与网络上限

- **书库与文件**：单书 `≤ 512 MiB`、单图 `≤ 64 MiB`、单批导入 `≤ 2 GiB`；SAF 目录递归深度 `≤ 32`、条目数 `≤ 20,000`；ZIP 条目 `≤ 20,000`、解压总大小 `≤ 512 MiB`、解码像素上限 `16 Mpx`、解码最大边 `4096 px`。
- **书源网络（`RemoteBooks`）**：目录响应 `≤ 2 MiB`、单目录条目 `≤ 5,000`、最多 `5` 次手动重定向（跨源清除 `Authorization`）、连接 `15s` / 读取 `30s` / 调用 `5m`。
- **推理桥（`VisionBridge`）**。响应体 `≤ 1 MiB`，上传图像长边 `≤ 1536 px`（JPEG Q90），连接 4 秒，总预算 25 秒，禁用重定向。OpenAI 兼容服务临时失败最多重试一次，连续失败三次熔断 30 秒。

---

## 5. 对照面板机制

对照面板通过 `PanelSet`、`PinCard`、`FloatingPanels` 与 `WindowPanels` 四个共享类加两个变体桥接文件实现统一契约下的双形态运行：

1. **槽位分配（`PanelSet.kt`）**
   - 强制每书最多 `MAX_PINS = 4` 张活动对照卡，按 `id` 去重。
   - 按 `pin.leftSide` 分为左右两列并生成 `RailSlot(left, rank)`；`windowIndex` 从数组两端向中心分配（左侧 `0 → 3`，右侧 `3 → 0`），使全放左侧、全放右侧或任意混排均可无冲突占用全部 4 个窗口槽位。
   - 点击「收纳」时先同步更新 `PanelSet` 内部列表并重绘，再触发阅读器回调持久化，避免界面滞后或重复触发。

2. **`compat3d` 悬浮卡片（`FloatingPanels.kt`）**
   - 仅卡片区域消费触摸，覆盖层空白区透传给底层 `StudyPageView`。
   - `onMeasure` 根据当前视口宽高与左右卡片数量计算列数与行高，自动向内折行确保卡片互不重叠且全部落于视口内。
   - 拖拽移动与右下角 `↘` 缩放均由 `Bounds.fit` 夹紧在视口边界内（最小 `192dp × 152dp`）；刷新同侧同书快照时保持用户手动位置与尺寸，仅在换书或切换左右侧时重置。

3. **`spatial` 独立空间窗口与三层自动降级（`spatial/.../PinPanels.kt` & `WindowPanels.kt`）**
   - **注册阶段**：`SpatialApp.onCreate()` 调用 `registerPinWindows()`，在确认 `SpatialBuild.isSpatialPlatform()` 后预注册 4 个 `Form.Planar` `WindowContainer`（ID `omniread.pin.0` 至 `omniread.pin.3`，尺寸 `384dp × 352dp`，`enableMaterialBackground = false`），以主容器 `omniread.main` 为锚点按 `24dp + rank × (384 + 24) dp` 向左或向右排布。
   - **实例防串台**：每次打开槽位生成递增 `tag`（`pin-<generation>`）随 `Bundle` 传递；`PinWindow.attach(tag, card)` 严格比对当前绑定 `tag`，若旧阅读器或超时窗口延迟到达，立即主动调用 `closeWindowContainer` 销毁而不污染新会话。同会话同槽位刷新时直接 `card.bind(item)` 原地更新。
   - **自动降级至 `FloatingPanels`**：满足以下任一条件即无缝切换回视口内 `FloatingPanels` 覆盖层，保证功能可用：
     1. 非空间平台或 `registerPinWindows()` 未成功注册；
     2. `openWindowContainer` 抛出 `RuntimeException` 或 `LinkageError`；
     3. 启动请求发出或已挂载视图释放后 **5000 ms** 内系统未回调挂载子 `PinCard` 视图（`WindowPanels.onTimeout` 关闭已开子窗口并将完整快照交由 `FloatingPanels` 呈现）。

---

## 6. 单元测试与视觉测试边界

### 6.1 单元测试分布

全部自动化测试基于 JUnit 4 与 Robolectric 4.17（默认配置见 `app/src/test/resources/robolectric.properties`：`sdk=35`、`application=android.app.Application`、`graphicsMode=NATIVE`）：

- **契约与边界**：`contracts/ProgressJsonContractTest.kt`（JSON 字段名、默认值、前向/后向兼容）、`contracts/RegionBoundaryTest.kt`（归一化边界校验）、`tools/check-boundaries.py`（隐私与双变体源码/APK 字符串池门禁）。
- **书库、存储与网络**：`library/BookLibraryTest.kt`、`library/CatalogTest.kt`、`library/DocumentsTest.kt`、`library/RemoteBooksTest.kt`、`ReadingStoreTest.kt`、`DocumentsTest.kt`、`BridgeTest.kt`。
- **漫画引擎**：`comic/LayoutAndTiltTest.kt`（封面/跨页/条漫/微弧逆向命中/姿态与冷却状态机）、`comic/PagePaintingTest.kt`（网格变形与贴字）、`comic/ComicReaderTest.kt`（端到端交互、并发翻页、异步关闭与传感器生命周期）。
- **研读引擎**：`study/PageGeometryTest.kt`、`study/TextLayoutTest.kt`、`study/StudySearchTest.kt`、`study/StudyNotesTest.kt`、`study/CompanionTest.kt`、`study/StudyReaderTest.kt`。
- **面板与变体启动**：`panels/PanelSetTest.kt`、`panels/PinPanelsTest.kt`、`panels/WindowPanelsTest.kt`、`testCompat3d/.../CompatLauncherTest.kt`（验证 `compat3d` 在 API 32 无空间运行时下直接启动 `MainActivity` 并加载 `ReadingDesk`）。

### 6.2 视觉测试机制与明确边界

`app/src/test/java/dev/lethewind/omniread/DeskVisualTest.kt` 以原生图形模式（`@GraphicsMode(GraphicsMode.Mode.NATIVE)`）直接挂载真实 `ReadingDesk` 驱动两条离线样本的完整用户路径，并将渲染画面输出到 `app/build/visual-checks/<testTaskName>/`：

- **贴片洁净度**：`allEightBalloonsAreCleanedWithoutResidueOrFrames` 在原始分辨率逐像素检查 8 个气泡，要求原文墨迹清除、墨线保留、椭圆外画面不变。
- **覆盖场景与输出快照**：
  - 宽屏（`1360dp × 860dp`）：`01-shelf`（书架）、`02-comic-cover`（漫画封面）、`03-comic-pair`（右起双页对）、`04-comic-second-pair`（第二组双页）、`12-spread-translated`（4 处译文贴片）、`14b-layout-tray`（版式托盘）、`08-translated`（气泡原位翻译及像素变更校验与恢复原图）、`05-paper`（论文首页）、`09-companion`（离线伴读摘要）、`06-appendix`（附录页）、`10-selection`（框选高亮）、`11-pin-appendix`（跨页重开后对照卡恢复与回跳收纳）、`12-contents`（缩略图目录）、`13-warm`（暖纸）、`14-night`（护眼深色与 125% 缩放）。
  - 紧凑屏（`800dp × 540dp`）：`07-compact`（图标窄轨与漫画/论文筛选）。
- 交互测试模拟文件选择器返回的写入流，验证 `architecture.md` 的第 1 页来源、选区坐标、用户笔记和长边 2048 px 的内嵌 PNG。
- `app/src/testSpatial/java/dev/lethewind/omniread/SpatialLauncherTest.java` 用随包 SDK 的 `ManifestContainerSize` 解析合并清单，验证主窗标识、固定缩放和 2.0 × 1.2 米默认尺寸。
- **测试替身边界**：
  - `DeskVisualTest` 使用 `SamplePdfShadow` 与 `SamplePageShadow`（`app/src/test/java/dev/lethewind/omniread/SamplePdfShadow.kt`）替代原生 `PdfRenderer`，加载 `app/src/test/resources/paper/page-{0,1,2}.png`（72 dpi 栅格图，固定 3 页 `612×792`，`getTextContents()` 返回空列表，由 `samples/paper.json` 提供文本）；
  - `StudyReaderTest` 使用 `PageProcessor` Shadow 替代 `android.graphics.pdf.PdfProcessor` 原生边界，模拟 3 页 `400×400` 矢量绘制与 API 35 文本选区；
  - 所有 Robolectric 测试在 `Application` 类下运行，不启动 `SpatialApp` 与 PICO Spatial 运行时。
- **未覆盖、需真机验证的范围**：
  - PICO OS 6.4 空间窗口合成、独立 `WindowContainer` 空间定位、手势射线交互与头显渲染帧率；
  - 真实设备上的 Android PDFium 矢量/字体栅格化、加密 PDF 错误路径与 API 35 原生 PDF 文本提取；
  - 真机多点触控手感、物理陀螺仪/旋转矢量噪声表现、以及真实系统 SAF 选择器与网络环境表现。
