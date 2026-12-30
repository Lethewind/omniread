# OmniRead Spatial 1.3

面向空间计算头显（PICO OS 6.4 Spatial）与常规大屏/兼容 Android 设备（Android 12L+）的离线优先漫画与论文阅读应用。应用在同一套核心阅读代码之上提供 `spatial` 与 `compat3d` 两个构建变体，开箱自带离线漫画与英文双栏论文样本，支持本地书库、网络书源下载、漫画微弧阅读与原位气泡翻译、偏头翻页、PDF 高清分块缩放、多张撕页对照卡及伴读笔记导出。

> 架构契约、双变体隔离、数据流、IO/缓存及测试边界详见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

---

## 1. 开箱离线演示样本

首次打开书架时，书库管理模块（`app/src/main/java/dev/lethewind/omniread/library/BookStore.kt`）会自动将随包内置的两份离线样本从 `app/src/main/assets/samples/` 拷贝到应用私有书库目录（`filesDir/library/`），无需联网或手动导入即可体验全部核心流程：

| 样本 | 书架显示标题 | 随包资产路径 | 结构与内容说明 | 可立即体验的能力 |
| --- | --- | --- | --- | --- |
| 日漫样本 (`sample-comic-2`) | `星降る図書館` | `app/src/main/assets/samples/comic.cbz`<br>`app/src/main/assets/samples/comic.json` | 5 页手绘日漫，每页 1200×1600：封面，以及由两幅跨页原画从中缝裁开的 4 页内页（右起顺序：跨页 1 右、左，跨页 2 右、左）；配套 8 条归一化气泡坐标（JSON 页码从 0 开始，封面无气泡）与 `ja`/`zh` 双语台词 | 微弧渲染、默认右起与封面单显、直接点选气泡离线原位覆盖中文译文、切换原图/译文与横排/竖排、偏头翻页、书签记录 |
| 论文样本 (`sample-paper`) | `Offline Reading on Spatial Devices` | `app/src/main/assets/samples/paper.pdf`<br>`app/src/main/assets/samples/paper.json` | 3 页双栏英文技术论文，包含摘要、系统架构矢量图、公式、数据表及 Appendix A/B；配套每页 1 条 `{title, text}` 可提取正文清单 | 分块高清缩放与纸色主题、框选区域或全页「撕左/撕右」固定对照卡、跨页保留并回跳原区域、离线伴读概括与关键词跨页检索、保存笔记与导出含内联图片的 Markdown |

从旧版升级时，书库会移除已停用的旧示例漫画（`sample-comic`）并放入新示例。两者使用不同 ID，旧示例的书签和译文不会错位到新画面上，用户导入的图书不受影响。

漫画由打包脚本从原画裁切并实测气泡坐标，论文由脚本生成。脚本与本地校验方式见 `tools/samples/README.md`（`tools/samples/pack_comic.py`、`tools/samples/generate_paper.py`；校验脚本：`tools/samples/verify_samples.py`）。

---

## 2. 全量操作与交互指南

下表操作标签均与真实源码中的按钮文案、提示与按键映射保持一致。

### 2.1 书架与全局入口

来源：`app/src/main/java/dev/lethewind/omniread/Shelf.kt`、`DeskDialogs.kt`、`ReadingBar.kt`

- **自适应布局**：左侧为悬浮导航窄轨。视口宽度 `< 960dp` 时窄轨只显示图标；高度 `≥ 640dp` 且宽度 `≥ 620dp` 时，书墙上方显示「继续阅读」卡片。
- **书架分类筛选**：`全部`、`最近阅读`（按最近打开/操作时间倒序）、`漫画`、`论文与文档`、`论文包`、`我的书签`。
- **书架排序**：点 `排序` 在最近阅读、标题、格式之间切换，应用会记住选择。卡片显示阅读百分比、批注数和书签数。
- **文件缺失或损坏**：卡片会标出，点开后可重新导入同一份文件恢复，或确认后移除。移除前阅读记录和批注一直保留。
- **书架操作按钮**：
  - `＋ 导入图书`：弹出「导入图书」对话框，提供两项选择：
    - `文件  ·  PDF、CBZ、ZIP 或图片`（调用系统 SAF `OpenDocument` 导入单本）
    - `目录  ·  漫画图片或文档`（调用系统 SAF `OpenDocumentTree` 递归导入；同目录图片按自然排序打包为单本 CBZ）
  - `网络书源`：若无已保存书源直接进入「连接书源」表单；已有书源时列出所有书源及 `＋ 添加书源`，点选书源可执行 `浏览目录`、`编辑与登录`、`移除书源`。
  - `管理` 或长按导入的书目，确认删除本机副本、索引、译文和阅读记录。内置样本单独保留。
  - `设置` 或阅读顶栏的设置按钮可打开「阅读与 AI 设置」。
- **PicoDrop 打开文档**。两个变体都接收 `ACTION_VIEW`，支持 `application/pdf`、`application/vnd.comicbook+zip`、`application/zip`。可直接指定数据 URI，也可用 `omniread://open` 的 `uri` 参数（对完整文档 URI 编码一次）、`ClipData` 或 `EXTRA_STREAM`。发送 `content://` 时附带 `FLAG_GRANT_READ_URI_PERMISSION`，参数或附加字段中的 URI 同时放入 `ClipData` 供系统授权。`file://` 需要系统允许读取的普通文件。应用校验内容并复制入库，随即进入对应阅读舱。
- **阅读顶部栏（`ReadingBar`）**：
  - 返回图标（`返回书架`）：关闭当前阅读会话并返回书架。
  - 页码指示：显示 `当前页 / 总页数`（界面 1 起始，持久化数据 0 起始）。
  - `加书签` / `移除书签`：切换当前页书签状态。
  - 书签列表图标（有书签时显示数量）：打开「书签」对话框，按页码列出已标记页面（`第 X 页`），点击直接跳转。
  - 设置图标（`伴读与翻译设置`）：阅读中随时切换离线/联网推理模式。

### 2.2 漫画阅读器

来源：`app/src/main/java/dev/lethewind/omniread/comic/ComicReader.kt`、`ComicSurface.kt`

#### 常规阅读工具栏

底部只有一个悬浮胶囊：翻页、页码、`看原图`/`看译文`、`版式` 和 `译气泡`。排版、方向、封面与偏头设置收在 `版式` 展开的托盘里，点画面或按返回键收起。纯图标按钮悬停时显示名称。

| 按钮标签 | 功能说明 |
| --- | --- |
| `上一页` / `下一页` | 按逻辑页序向后或向前翻页（条漫模式下滚动约 88% 视口高度） |
| `版式` → `双页` / `单页` / `条漫` | 切换排版模式；`双页` 模式下宽页（宽高比 `> 1`）自动单独居中展示 |
| `版式` → `右起` / `左起` | 切换阅读与翻页方向（默认 `右起`，即传统日漫 RTL 顺序） |
| `版式` → `封面单显` / `封面配对` | 仅在 `双页` 模式显示；控制第 1 页封面是否单独占一屏（默认 `封面单显`） |
| `译气泡` | 进入气泡选框与翻译编辑态（此时自动暂停偏头传感器监听） |
| `看原图` / `看译文` | 仅在当前书存在已保存译文时显示，一键切换整书所有译文覆盖层的显隐 |
| `版式` → `偏头 关` / `偏头 15°` / `偏头 20°` / `偏头 25°` / `偏头 10°` | 开关偏头翻页并循环切换触发角度阈值 |

#### 气泡编辑态与文字输入态

点击 `译气泡` 或在漫画页面长按即可进入编辑态：

| 状态 | 按钮 / 提示 | 功能说明 |
| --- | --- | --- |
| 编辑态（未选中气泡） | `完成`、提示 `点选气泡，长按可手动框选` | 短按亮区尝试自动检测气泡框（未命中时按 `0.28 × 0.20` 比例生成默认选框）；长按强制创建手动选框 |
| 编辑态（已选中气泡） | `翻译`（离线）或 `联网翻译`（已配置在线端点） | 调用当前推理引擎翻译所选气泡并原位渲染；离线失败时提示微调选框或输入文字 |
| 编辑态（已选中气泡） | `输入文字` | 打开单行输入框（提示 `日文查词或输入中文`），提供 `查词`（查询内置日漫词典）、`贴上中文`（直接覆盖自定义译文）、`取消` |
| 编辑态（该气泡已有译文） | `看原图` / `看译文`、`横排` / `竖排` | 切换当前单个气泡的原文/译文；切换全局译文排版方向（横排居中 / 竖排右起） |
| 编辑态拖拽提示 | `拖框移动 · 拖角缩放` | 拖动选框内部移动位置，拖动四角圆点手柄缩放（命中半径 `22dp`，最小选框 `0.03 × 0.025`） |

#### 触控、滚轮与实体按键

- **常规态点击**：命中已译气泡时切换该气泡原图/译文；命中内置样本气泡时立即套用样本译文；命中空白区域时，双页/单页按横向比例（条漫按纵向比例）：`< 32%` 与 `> 68%` 触发翻页（横向遵循 `右起`/`左起`），中间 `32%–68%` 同步显隐顶部阅读栏与底部工具栏。
- **条漫滚动**：支持单指上下拖动以及鼠标/触控板纵向滚轮（`AXIS_VSCROLL`，每步 `64dp`）。重新打开漫画时会恢复排版模式、阅读方向、封面对齐和条漫页内位置。
- **实体按键（非文字输入态）**：
  - `DPAD_LEFT` / `DPAD_RIGHT`：遵循 `右起`/`左起` 映射翻页
  - 下一页：`PAGE_DOWN`、`DPAD_DOWN`、`SPACE`、`BUTTON_R1`、`VOLUME_DOWN`
  - 上一页：`PAGE_UP`、`DPAD_UP`、`BUTTON_L1`、`VOLUME_UP`
- **返回键优先级**：关闭文字输入框 → 退出气泡编辑态 → 收起版式托盘 → 关闭阅读器返回书架。

### 2.3 PDF 研读阅读器与对照面板

来源：`app/src/main/java/dev/lethewind/omniread/study/StudyReader.kt`、`StudyPageView.kt`、`StudySidebar.kt`、`panels/PinCard.kt`、`panels/FloatingPanels.kt`

#### 底部研读工具栏

| 按钮标签 | 功能说明 |
| --- | --- |
| `目录` | 打开「目录与缩略图」侧栏，支持输入 `页码（1–N）` 点 `跳转` 或在缩略图列表中点选任意页。`目录`、`检索`、`书签` 在侧栏顶部互相切换 |
| `检索` | 输入关键词后点 `查找`，按页列出命中次数与一处原文片段（优先取正文），点选跳转并短暂高亮命中的文字。不区分大小写，能识别换行与行尾连字符。窗口宽度 `≥ 960dp` 时跳转后列表保留在页面旁。没有文字的页面会单独计数，不会当作未命中 |
| `书签` | 收藏或取消收藏当前页，在缩略图列表中跳转或移除。与顶部阅读栏的书签是同一份记录 |
| `上页` / `下页` | 切换上一页或下一页 |
| `框选` / `取消框选` / `清除选区` | 进入页面矩形拖拽框选态（最小有效边长 `8dp`），或取消/清除当前高亮选区 |
| `全页撕左` / `选区撕左`、`全页撕右` / `选区撕右` | 按是否已有选区动态切换文案；将全页或选区保存为高分辨率 PNG（长边 2048 px）并固定到左侧或右侧对照面板（每书最多同时固定 **4 张**） |
| `伴读` | 打开「伴读」侧栏（若通过对照卡触发则锁定该卡来源）：显示来源缩略图与 `定位原页`、提问输入框、`概括`、`提问`、可复制回答文本与 `存为笔记` 按钮，顶部可切至 `笔记` 或 `关闭` |
| `笔记` | 打开「笔记与摘录」侧栏：包含来源缩略图与 `定位原页`、`记录想法…` 输入框、`摘录`（保存当前来源提取文本或「图像摘录」）、`保存笔记`、存在笔记时按时间倒序列出，并提供三种导出：`复制纯文字`（到剪贴板）、`导出纯文字`（按章节和页码排列，含来源、选区坐标、引文与批注，不含图片）、`导出 Markdown · N 条`（内嵌全部原图） |
| `收起侧栏` / `展开侧栏` | 侧栏右上角一键收起，页面取回全部宽度。草稿、回答和滚动位置保留，点工具栏的 `展开侧栏` 继续。跳转和翻页时侧栏自动收起，`关闭` 则结束该侧栏 |
| `显示` → `−` / `100%` / `+` | 缩小（×0.8）、重置为适合页面（动态显示当前百分比）、放大（×1.25），缩放范围 `100%–1600%` |
| `显示` → `原色` / `暖纸` / `护眼深色` | 直接选择页面纸色（原色、柔和米白、反色低眩光） |

#### 对照卡操作（空间独立窗口 / 悬浮卡片）

每张对照卡（`PinCard`）顶部为半透明标题条，显示 `第 X 页` 与操作图标，下方是裁切预览图：

- `回跳`：主阅读器跳转至对应页并高亮聚焦原框选区域。
- `伴读`：以该对照卡（页码、选区及裁切图）为上下文打开伴读侧栏。
- `收纳`：从当前活动面板移除该对照卡（已关联保存的笔记仍保留在笔记列表并可正常导出）。
- 在悬浮卡片形态下（`compat3d` 变体或 `spatial` 降级回退态），拖动卡片本体可自由移动，拖动右下角的弧形把手可调整尺寸（最小 `192dp × 152dp`，自动约束在视口内）。

#### 触控、滚轮与实体按键

- **页面手势**：单击同步切换顶部阅读栏与底部工具栏显隐；双击在 100% 与以点击处为中心的 200% 之间切换；双指捏合缩放（100%–1600%）；放大后单指平移；水平轻扫（横向位移 `≥ 48dp` 且大于纵向位移）翻页，放大后需先移到页面该侧边缘再轻扫；捏合结束时低于 105% 自动回到适合页面；滚轮纵向滚动以光标为中心按 ×1.25 / ×0.8 缩放。
- **实体按键（非输入态）**：`DPAD_LEFT` / `DPAD_UP` / `PAGE_UP` 上页，`DPAD_RIGHT` / `DPAD_DOWN` / `PAGE_DOWN` 下页，`PLUS` / `EQUALS` 放大，`MINUS` 缩小。目录打开或焦点在侧栏内时，上下键用于侧栏导航。
- **返回键优先级**：关闭侧栏 → 收起显示托盘 → 取消框选或清除选区 → 缩放重置为 100% → 关闭阅读器返回书架。

---

### 2.4 OmniPack 论文包与批注包

格式与跨应用约定见 [docs/OMNIPACK_CONTRACT.md](docs/OMNIPACK_CONTRACT.md)。

- **导入**：`.omnipack` 与 PDF 走同一入口（文件选择、目录导入、网络书源、外部 `ACTION_VIEW`）。同一篇 PDF 再次导入会更新版面结构与知识简报，书签、摘录和笔记不变。拒收时不保存任何内容并提示原因。
- **开关**：设置中的「OmniPack 论文包」默认开启。关闭后不导入新包；已导入的包按普通 PDF 打开。点「保存」后生效（取消则还原），重新打开书籍后应用。导入目录时，被拒收的包会跳过并提示，其它图书照常导入。
- **知识简报**：包内带简报时，底栏出现「简报」；点引用跳到对应页面区域，并短暂高亮原文位置。
- **批注包**：笔记页的「导出批注包」「导入批注包」读写 `.omninotes.zip`。导入要求是同一篇 PDF，重复导入不会产生重复条目：位置和文字相同的跳过，同一条批注取较晚导出的内容，没有文字的摘录由有文字的补全，完成后提示新增、合并和跳过的条数。通过系统文件选择器覆盖已有文件时无法原子替换：读不出原内容时不写入；写入失败会写回原内容，写回也失败时保留备份并提示另存。原内容读不出但确认为空文件时照常写入。导出被中断或未能写回而留下备份时，下次导出会询问另存、保留并继续导出，或丢弃。
- 清单文件只用于发现损坏与不一致，没有签名，不能证明来源。

---

## 3. 偏头翻页阈值与防误触冷却

来源：`app/src/main/java/dev/lethewind/omniread/comic/HeadTurn.kt`、`ComicReader.kt`

- **角度阈值**：默认关闭（`0°`），每次点击工具栏按钮按以下顺序循环：`关 (0°) → 15° → 20° → 25° → 10° → 关 (0°)`。
- **传感器选择优先级**（采样率 `SENSOR_DELAY_GAME`）：
  1. `TYPE_GAME_ROTATION_VECTOR`
  2. `TYPE_ROTATION_VECTOR`
  3. `TYPE_GYROSCOPE`，对绕视线轴的角速度积分，忽略绝对值在 0.03 rad/s 以内的微小动作，采样中断超过 250 ms 时重新校准。
  4. `TYPE_GRAVITY`
  5. `TYPE_ACCELEROMETER`
  - 旋转矢量传感器通过 `RelativeRoll` 计算相对初始参考姿态绕视线轴的滚转角，支持直立与仰躺等姿势并忽略点头（视线轴夹角余弦 `< 0.5` 时忽略）；重力/加速度传感器在平面投影过小（`x² + y² < 0.09`）时忽略样本。无可用传感器时自动重置为关并提示「当前设备无法使用偏头翻页」。
- **防误触状态机（`TiltGate`）**：
  - **持续触发时间**：相对中心角偏移达到阈值（`±threshold`）并持续 **220 ms** 后才触发翻页（方向按 `右起`/`左起` 映射）。
  - **冷却期**：每次触发后进入 **900 ms** 冷却窗口，冷却期内不再触发。
  - **回中复臂**：触发后必须先回到阈值 **45%** 以内（`|delta| ≤ threshold × 0.45`）并稳定保持 **150 ms** 才能重新复臂，避免单次歪头连续翻页。
  - **断流重置**：传感器时间戳回退或相邻事件间隔超过 **500 ms** 时重置参考中心角与状态机。
- **自动暂停机制**：进入气泡编辑态、窗口失焦、视图不可见、脱离窗口、页面 `Lifecycle` 低于 `RESUMED` 或关闭阅读器时均会自动注销传感器监听。

---

## 4. 网络书源与认证

来源：`app/src/main/java/dev/lethewind/omniread/DeskDialogs.kt`、`library/RemoteBooks.kt`、`library/Catalog.kt`

- **支持协议**：
  - `HTTP`（界面标签：`HTTP 目录`）：解析 HTML 目录索引页中的 `<a>` 链接，自动识别子目录与支持文件，过滤隐藏名（`.` 开头与 `__MACOSX`）及上级回链。
  - `WEBDAV`（界面标签：`WebDAV`）：发送 `PROPFIND`（`Depth: 1`），请求 `displayname`、`resourcetype`、`getcontenttype`，解析 `200`/`207` `multistatus` XML。
  - `OPDS`（界面标签：`OPDS`）：同时支持 OPDS 1.x Atom XML（`<feed>`）与 OPDS 2.0 JSON，识别导航分组、出版物获取链接以及 `rel="next"` 分页（「下一页」）。
- **地址校验规则（`serverAddress`）**：
  - 仅接受标准 `http://` 或 `https://` 地址（例如 `https://example.com/books/`）。
  - 拒绝在 URL 中内嵌用户名/密码（userinfo）、查询参数（`?`）或片段（`#`）。
- **会话级认证与重定向安全**：
  - 书源名称、协议与地址保存在应用私有 `filesDir/reading.json`；用户名与密码编码为 UTF-8 HTTP Basic 认证头，**仅保存在当前会话内存中**，密码输入框禁用自动保存与自动填充，进程退出或视图销毁后即清除，不落盘。
  - 浏览与下载最多手动跟随 **5 次** HTTP 重定向；一旦目录链接或重定向目标跨越源站（scheme、host 或 port 任一变化），自动清除 `Authorization` 请求头，避免凭据泄露。
  - 拒绝带 `<!DOCTYPE` 声明的 XML 目录且关闭实体引用展开。
  - 从书源点选文件后会下载至应用私有书库并执行格式校验（单书上限 `512 MiB`，目录响应上限 `2 MiB`，单目录最多 `5,000` 条）；移除书源不会删除已下载到书架的离线副本。

---

## 5. 伴读与翻译端点协议

来源：`app/src/main/java/dev/lethewind/omniread/VisionBridge.kt`、`DeskDialogs.kt`、`comic/Translation.kt`、`study/Companion.kt`

通过「伴读与翻译」/「伴读设置」可在三种模式间切换：

1. **离线词典与摘要（`OFFLINE`，默认）**：不发起任何网络请求，全部在端侧处理。
2. **OpenAI 兼容视觉模型（`OPENAI`）**：
   - 填写 `Base URL` 和 `Model Name`。根地址自动补全 `/v1/chat/completions`，自定义前缀（如 `https://example.com/v1`）追加 `chat/completions`，完整端点直接使用。`Vision Model` 留空时沿用主模型。
   - 整页文字问答按页分段，使用 BM25 检索相关段落。扫描页、选区与漫画裁片发给视觉模型。点回答下的 `[P.x]` 回到引用页，点「存为 Markdown」直接保存本条问答，或点「存为笔记」纳入整书摘录。
   - 请求方式：`POST`，`Content-Type: application/json; charset=utf-8`。
   - 图文请求示例如下，纯文本请求的 `content` 为字符串。
     ```json
     {
       "model": "<model-name>",
       "messages": [
         {
           "role": "user",
           "content": [
             { "type": "text", "text": "<prompt>" },
             {
               "type": "image_url",
               "image_url": { "url": "data:image/jpeg;base64,<jpeg-base64>" }
             }
           ]
         }
       ]
     }
     ```
3. **HomeWin 翻译桥（`HOMEWIN`）**：
   - 必填桥接完整地址（如 `https://example.com/translate`），直接向该地址发起 `POST`（不改写路径）；模型名选填。
   - 请求体示例（无图时省略 `image` 字段）：
     ```json
     {
       "model": "<model-name>",
       "prompt": "<prompt>",
       "image": "<jpeg-base64>"
     }
     ```

**通用传输约定**：
- **鉴权头**。填写 API Key 后附加 `Authorization: Bearer <token>`。密钥框遮盖输入，保存时用 Android Keystore 中的 AES 密钥进行 GCM 加密，密文绑定服务地址。同一地址留空沿用，点「清除已存密钥」后保存即可移除。
- **图像预处理**：输入位图等比缩放至长边 `≤ 1536 px`（不放大），以 JPEG 质量 `90` 压缩并做无换行 Base64 编码。
- **响应解析**：从 JSON 响应中按顺序取第一个非空字符串字段：`choices[0].message.content` → `translation` → `answer` → `text`。响应体上限 `1 MiB`（超过直接丢弃）。
- **超时与回退**。连接超时 4 秒，总预算 25 秒。OpenAI 兼容服务发生临时故障时退避 300 毫秒，最多重试一次。连续三次调用失败暂停 30 秒，再放行探测请求。失败时显示本地摘要、词典匹配或内置译文。

---

## 6. 离线能力汇总

- **私有离线书库**：支持 PDF、CBZ、ZIP 以及 JPG/JPEG/PNG/WEBP/GIF/BMP/HEIC/HEIF/AVIF 图片导入；导入目录时按自然排序将图片封装为无压缩 CBZ；采用内容 SHA-256 去重与临时目录校验后原子发布。
- **漫画离线翻译与原位渲染**：
  - 内置样本直接读取 `samples/comic.json` 实现 8 处气泡零延迟原位覆盖；
  - 任意漫画可在编辑态通过亮区连通域自动检测气泡（`BrightBubbles`）或手动框选微调；
  - 内置 `JapaneseDictionary`（封闭高频日漫词表），支持 24×24 笔画密度网格模板识别（横/竖排单行字形，距离阈值 `< 0.29`）、手动输入日文查词及直接贴上中文；
  - 译文采样气泡周边纸色底纹覆盖原字，支持横/竖排切换与原图对比，每本书缓存最近 160 条自动译文。手工贴字、查词与调框后的译文单独保留。
- **PDF 离线研读与伴读**：
  - 本地 `PdfRenderer` 512×512 分块渲染与三档纸色滤镜；
  - 内置论文样本离线读取 `samples/paper.json`；普通 PDF 在 Android 15+（API 35+）使用系统 `PdfRenderer.Page` 文本提取与区域选词；
  - 框选按行取字：一行有至少 65% 的面积在框内即整行保留，另有 2pt 边缘容差。自动识别双栏并锁定框选所在的栏，跨两栏框选时先左后右。孤立的页眉、页脚和页码会略去，单独框选它们时除外；
  - 全文关键词检索在设备上完成；
  - 离线伴读（`localAnswer`）支持中英文分词、停用词过滤、优先从摘要段抽取至多 3 条核心段落，并跨全书页面与已有笔记检索至多 3 条相关摘录；无法提取文字时输出图像分辨率与深色像素分布摘要；
  - 支持最多 4 张对照卡、笔记记录以及带内嵌原图或纯文字两种 Markdown 导出。

---

## 7. 隐私保护与当前验证限制

### 7.1 隐私保护机制

- **禁用系统云备份与设备迁移**：`app/src/main/AndroidManifest.xml` 声明 `android:allowBackup="false"`，并配合 `app/src/main/res/xml/data_extraction_rules.xml` 全域排除云备份与设备迁移。
- **按需最小化外发**：点击提问或翻译时锁定该次服务配置。切换配置后，待发送的旧请求会在本地回退。在线模式只向所选服务发送问题、相关来源信息和选定图像或页面内容。局部框选附带裁图，以及面积至少 65% 落在框内的整行文字，因此边缘处的一行可能比裁图多出少许字词。另一栏的文字不会附带，读不到文字时仅用裁图。
- **凭据保护**。书源账号密码只保留在当前会话内存中，AI 配置随阅读记录保存密文。密码框关闭状态保存、自动填充和内容捕获。推理客户端禁用重定向。
- **明文传输提示**：为兼容局域网或自建 HTTP 书源与桥接服务，主清单开启了 `android:usesCleartextTraffic="true"`；经公网访问时应优先使用 HTTPS 地址。
- **静态边界检查**：仓库提供 `tools/check-boundaries.py`，可对 git 跟踪文本文件及构建产物 APK 的 DEX/AXML 字符串池执行个人路径、非占位邮箱、非公网 IPv4、明文凭据及跨变体硬引用扫描。

### 7.2 当前验证限制

以下限制基于当前代码与测试架构客观说明：

- **真机与头显未纳入自动化测试**：现有自动化测试基于桌面 JVM 与 Robolectric（API 35 / API 32），不包含 PICO OS 6.4 头显或 Android 12L 真机的实机运行、性能测速、帧率或人体工学实测数据。
- **空间多窗口运行时依赖设备环境**：`spatial` 变体的 `WindowContainer` 独立空间窗口仅在 `SpatialBuild.isSpatialPlatform()` 成立的头显系统中启用；JVM 单测仅验证 `WindowPanels` 的槽位映射、超时回退（5000 ms）与防串台逻辑，实际空间摆放与手势交互需真机验证。
- **JVM 测试中原生 PDFium 由 Shadow 替代**：桌面 JDK 缺少原生 PDFium 与 API 35 `PdfProcessor` 依赖，因此单测使用 `PageProcessor`（合成页）与 `SamplePdfShadow`（预栅格化 72 dpi 样本图 `app/src/test/resources/paper/page-{0,1,2}.png`）；真实复杂 PDF 渲染、加密 PDF 及 API 35 原生文本抽取需在实机上验证。
- **分栏识别的范围**：识别针对常见双栏论文。若 PDF 把左右两栏的同一行合并为一个文字框，单栏框选会改用图像摘录，不会混入另一栏。整页摘录沿用 PDF 自身的文字顺序。
- **兼容版文本能力**。API 32–34 支持 S 扩展 13 时使用 `PdfRendererPreV` 索引整页文字。系统缺少提取能力或文档为扫描图像时，联网伴读使用渲染图，离线显示图像分布摘要和已有笔记。
- **离线漫画图像识别范围有限**：`JapaneseDictionary.recognize()` 仅面向内置封闭高频词表中的清晰单行日文，手写体、复杂背景或长句需使用联网视觉模型或「输入文字」功能。

---

## 8. SDK、离线测试与打包命令

### 8.1 构建工具与双变体 SDK 配置

源自 `gradle/wrapper/gradle-wrapper.properties`、`build.gradle`、`settings.gradle`、`app/build.gradle`：

- **构建工具链**：Gradle `9.8.2`、Android Gradle Plugin `9.5.0`、Kotlin / Compose Compiler / Kotlin Serialization `2.4.21`、构建使用 JDK `21`，Java 编译目标 `17`。
- **Android SDK**：`compileSdk 37`、`buildToolsVersion 37.0.0`、`targetSdk 35`。
- **产品变体（`flavorDimensions = "mode"`）**：
  - `spatial`：`applicationId = dev.lethewind.omniread`，`minSdk 35`，ABI 仅 `arm64-v8a`，引入 `com.pico.spatial:bom:6.3.4`。
  - `compat3d`：`applicationId = dev.lethewind.omniread.compat3d`，`minSdk 32`，零引用 PICO Spatial SDK。
- **测试工具**：Robolectric `4.17`、JUnit `4.13.2`、OkHttp MockWebServer `4.12.0`、`kotlinx-coroutines-test 1.11.0`。在 `--offline` 模式下，`app/build.gradle` 会自动将 `robolectric.dependency.repo.url` 指向本地用户目录的 `.m2/repository`。

**公开构建**

安装上述工具链后，`compat3d` 只需要 Google Maven 和 Maven Central 的公开依赖。在仓库根目录执行以下命令即可测试、检查和打包。

```bash
./gradlew :app:testCompat3dDebugUnitTest :app:lintCompat3dDebug :app:assembleCompat3dDebug
```

**空间构建**

`spatial` 依赖专有 PICO Spatial SDK，需取得使用授权和对应 Maven 仓库的访问权限。按以下优先级读取第一个非空地址，仅向该源请求 `com.pico.*`。省略全部配置时 Gradle 跳过此源。

1. Gradle 命令行参数 `-PpicoSpatialMavenUrl=<授权仓库地址>`。
2. 环境变量 `PICO_SPATIAL_MAVEN_URL`。
3. 未跟踪的根目录 `local.properties` 中的 `pico.spatial.maven.url=<授权仓库地址>`。

下方涉及 `spatial` 或汇总两个变体的命令需要上述配置。地址与凭据请保留在本机。

**开源预检**

在仓库根目录运行 `python3 -B tools/oss_preflight.py`（Python 3.10+、Git，离线）。退出码 0 表示通过，1 表示发现待处理项，2 表示检查未完成。`INFO-` 开头的规则提醒核对历史和本地引用。首次公开前在独立发布副本执行 `python3 -B tools/oss_preflight.py --release`，严格检查待发布历史。

可追加 `--compat-apk <兼容版 APK 路径>` 检查打包后的空间 SDK 引用，或用 `--denylist <仓外文件>` 补充本机敏感词，每行一项。

项目原创部分采用 [MIT 许可](LICENSE)。参见[依赖与素材授权](THIRD_PARTY_NOTICES.md)、[版本记录](CHANGELOG.md)及[安全报告方式](SECURITY.md)。

### 8.2 离线测试与校验命令

以下所有命令均在仓库根目录执行（离线模式前提为本机已备齐 Gradle 与 Maven 本地缓存）：

```bash
# 运行双变体全部单元测试（含 DeskVisualTest 视觉快照输出）
./gradlew --offline testSpatialDebugUnitTest testCompat3dDebugUnitTest
./gradlew --offline lintDebug

# 校验内置离线样本完整性与坐标契约
python3 tools/samples/verify_samples.py

# 扫描仓库内隐私边界与跨变体硬引用
python3 tools/check-boundaries.py
```

`DeskVisualTest` 在以下目录为每个变体生成界面快照和一份经文件选择器测试导出的 `architecture.md`。其中包含页码、坐标、中文笔记和内嵌的裁图。

- `app/build/visual-checks/testSpatialDebugUnitTest/`
- `app/build/visual-checks/testCompat3dDebugUnitTest/`

### 8.3 离线打包命令与 APK 相对路径

```bash
# 离线打包双变体 Debug APK
./gradlew --offline assembleSpatialDebug assembleCompat3dDebug

# 对构建产出的 APK 执行字符串池边界检查
python3 tools/check-boundaries.py --compat-apk app/build/outputs/apk/compat3d/debug/app-compat3d-debug.apk
python3 tools/check-boundaries.py --spatial-apk app/build/outputs/apk/spatial/debug/app-spatial-debug.apk
```

对应 APK 产物相对路径：

| 变体与构建类型 | APK 相对路径 |
| --- | --- |
| `spatial` Debug | `app/build/outputs/apk/spatial/debug/app-spatial-debug.apk` |
| `compat3d` Debug | `app/build/outputs/apk/compat3d/debug/app-compat3d-debug.apk` |
