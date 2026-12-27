# 第三方依赖和素材授权

原创部分版权归 Lethewind（2026）所有。第三方组件按各自上游许可提供。APK 保留依赖携带的许可和声明，同路径文本在打包时合并。

## 构建与直接依赖

版本按 `gradle/wrapper/gradle-wrapper.properties`、根目录及应用模块的 `build.gradle` 记录。构建使用 JDK 21、Android SDK 37 和 Build Tools 37.0.0，工具由使用者按供应方条款自行安装。离线预检使用 Python 3.10+ 标准库（PSF-2.0）和 Git。

| 范围 | 坐标与声明版本 | 许可 |
| --- | --- | --- |
| 构建 | Gradle Wrapper 9.8.2 | Apache-2.0 |
| 构建插件 | `com.android.tools.build:gradle:9.5.0` | Apache-2.0 |
| 构建插件 | `org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21` | Apache-2.0 |
| 构建插件 | `org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.4.21` | Apache-2.0 |
| 构建插件 | `org.jetbrains.kotlin:kotlin-serialization:2.4.21` | Apache-2.0 |
| spatial | `com.pico.spatial:bom:6.3.4` | PICO 专有 SDK |
| spatial | `com.pico.spatial.foundation:foundation:6.3.4` | PICO 专有 SDK |
| spatial | `com.pico.spatial.core:core:6.3.4` | PICO 专有 SDK |
| spatial | `com.pico.spatial.ui:platform:6.3.4` | PICO 专有 SDK |
| spatial | `com.pico.spatial.ui:foundation:6.3.4` | PICO 专有 SDK |
| spatial | `com.pico.spatial.ui:design:6.3.4` | PICO 专有 SDK |
| spatial | `androidx.activity:activity-compose:1.10.1` | Apache-2.0 |
| compat3d | `androidx.compose.runtime:runtime-android:1.10.4` | Apache-2.0 |
| 共用 | `androidx.activity:activity:1.10.1` | Apache-2.0 |
| 共用 | `androidx.savedstate:savedstate:1.3.2` | Apache-2.0 |
| 共用 | `androidx.collection:collection:1.5.0` | Apache-2.0 |
| 共用 | `androidx.core:core-ktx:1.15.0` | Apache-2.0 |
| 共用 | `androidx.documentfile:documentfile:1.0.0` | Apache-2.0 |
| 共用 | `androidx.lifecycle:lifecycle-runtime-ktx:2.10.0` | Apache-2.0 |
| 共用 | `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0` | Apache-2.0 |
| 共用 | `org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0` | Apache-2.0 |
| 共用 | `com.squareup.okhttp3:okhttp:4.12.0` | Apache-2.0 |
| 单测 | `org.robolectric:robolectric:4.17` | MIT |
| 单测 | `junit:junit:4.13.2` | EPL-1.0 |
| 单测 | `org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0` | Apache-2.0 |
| 单测 | `com.squareup.okhttp3:mockwebserver:4.12.0` | Apache-2.0 |

`com.pico.spatial:bom:6.3.4` 为各个直接引用的空间模块选定版本。所有 `com.pico.spatial` 及子组构件均按专有 PICO Spatial SDK 处理，仅供取得授权的 `spatial` 构建使用。SDK 及包含它的二进制产物的分发权须另行向权利人确认。本项目的 MIT 授权仅适用于本项目原创内容。`compat3d` 可使用公共依赖独立构建。

Gradle 实际将 `androidx.savedstate:savedstate:1.3.2` 解析到 1.4.0。`androidx.core:core-ktx` 在两种编译路径及 compat3d 运行时为 1.15.0，在 spatial 运行时和空间单测中为 1.16.0。

Robolectric 离线测试使用 `org.robolectric:android-all-instrumented` 的 `12.1-robolectric-8229987-i7` 和 `15-robolectric-13954326-i7` 平台包，Android 平台组件沿用各自 AOSP 许可。

## 样本工具与素材

`tools/samples/` 使用 Python 3.10+。下表记录本次复现环境中的版本，应用运行时无需安装这些工具。

| 工具 | 版本 | 用途 | 上游许可 |
| --- | --- | --- | --- |
| Pillow | 13.0.0 | 漫画打包及图像校验 | MIT-CMU |
| NumPy | 2.5.5 | 气泡像素测量 | BSD-3-Clause、0BSD、MIT、Zlib、CC0-1.0 |
| ReportLab | 5.2.0 | 排版与矢量制图 | BSD-3-Clause |
| charset-normalizer | 3.5.3 | 工具链字符编码处理 | MIT |
| pypdf | 7.4.2 | 文本提取与信息字典校验 | BSD-3-Clause |
| PyMuPDF | 2.3 | 校验 PDF 图形 | AGPL-3.0 或 Artifex 商业许可 |

Lethewind 对下列原创样本和测试图按本项目 [MIT 许可](LICENSE) 授权复制、修改和再分发，请保留版权及许可声明。

- `app/src/main/assets/samples/comic.cbz` 源于原创手绘封面与两幅跨页画。脚本 `pack_comic.py` 裁切、排版并打包为五张 JPEG，`comic.json` 保存原创对白、译文和气泡坐标。
- `app/src/main/assets/samples/paper.pdf` 是 `generate_paper.py` 生成的三页原创示例论文，含矢量图、公式和表格。`paper.json` 来自逐页提取的正文。测试夹具 `app/src/test/resources/paper/page-0.png`、`page-1.png`、`page-2.png` 为该论文的 72 dpi 栅格图。
- `fontutil.py` 在生成时通过 fontconfig 或系统字体目录发现字体。仓库不捆绑独立字体文件。该 PDF 内嵌 Liberation Serif 常规、粗体、斜体字形子集，来自 Liberation Fonts 1.07.4（Red Hat，GPL-2.0 附文档嵌入例外）。字体沿用原许可，换用其他系统字体时需核对其嵌入与分发条款。

OkHttp 内的 Public Suffix List 数据依 [MPL-2.0](https://mozilla.org/MPL/2.0/) 提供。APK 保留 `okhttp3/internal/publicsuffix/NOTICE`。上游提供[列表源码](https://publicsuffix.org/list/public_suffix_list.dat)。

## 解析出的其他模块

取两个 Debug 变体编译、运行和单测运行依赖图的并集，省去上表已列出的同版本坐标。各行的模块名共用组名、版本和许可。仅测试使用的组件单独列出。

| 范围 | 组名 | 模块名 | 版本 | 许可 |
| --- | --- | --- | --- | --- |
| 编译或运行 | `androidx.activity` | `activity-ktx` | 1.10.1 | Apache-2.0 |
| 编译或运行 | `androidx.annotation` | `annotation-experimental` | 1.4.1 | Apache-2.0 |
| 编译或运行 | `androidx.annotation` | `annotation`, `annotation-jvm` | 1.9.1 | Apache-2.0 |
| 编译或运行 | `androidx.arch.core` | `core-common`, `core-runtime` | 2.2.0 | Apache-2.0 |
| 编译或运行 | `androidx.autofill` | `autofill` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.collection` | `collection-jvm`, `collection-ktx` | 1.5.0 | Apache-2.0 |
| 编译或运行 | `androidx.compose.animation` | `animation`, `animation-android`, `animation-core`, `animation-core-android` | 1.10.4 | Apache-2.0 |
| 编译或运行 | `androidx.compose.foundation` | `foundation-layout`, `foundation-layout-android` | 1.10.4 | Apache-2.0 |
| 编译或运行 | `androidx.compose.runtime` | `runtime`, `runtime-annotation`, `runtime-annotation-android`, `runtime-retain`, `runtime-retain-android`, `runtime-saveable`, `runtime-saveable-android` | 1.10.4 | Apache-2.0 |
| 编译或运行 | `androidx.compose.ui` | `ui-geometry`, `ui-geometry-android`, `ui-unit`, `ui-unit-android`, `ui-util`, `ui-util-android` | 1.10.4 | Apache-2.0 |
| 编译或运行 | `androidx.concurrent` | `concurrent-futures` | 1.1.0 | Apache-2.0 |
| 编译或运行 | `androidx.core` | `core-viewtree` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.core` | `core` | 1.15.0 | Apache-2.0 |
| 编译或运行 | `androidx.core` | `core`, `core-ktx` | 1.16.0 | Apache-2.0 |
| 编译或运行 | `androidx.customview` | `customview`, `customview-poolingcontainer` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.dynamicanimation` | `dynamicanimation` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.emoji2` | `emoji2` | 1.4.0 | Apache-2.0 |
| 编译或运行 | `androidx.fragment` | `fragment`, `fragment-compose`, `fragment-ktx` | 1.8.9 | Apache-2.0 |
| 编译或运行 | `androidx.graphics` | `graphics-path` | 1.0.1 | Apache-2.0 |
| 编译或运行 | `androidx.interpolator` | `interpolator` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.legacy` | `legacy-support-core-utils` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.lifecycle` | `lifecycle-common`, `lifecycle-common-jvm`, `lifecycle-livedata`, `lifecycle-livedata-core`, `lifecycle-livedata-core-ktx`, `lifecycle-process`, `lifecycle-runtime`, `lifecycle-runtime-android`, `lifecycle-runtime-compose`, `lifecycle-runtime-compose-android`, `lifecycle-runtime-ktx-android`, `lifecycle-viewmodel`, `lifecycle-viewmodel-android`, `lifecycle-viewmodel-compose-android`, `lifecycle-viewmodel-ktx`, `lifecycle-viewmodel-savedstate`, `lifecycle-viewmodel-savedstate-android` | 2.10.0 | Apache-2.0 |
| 编译或运行 | `androidx.loader` | `loader` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.localbroadcastmanager` | `localbroadcastmanager` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.print` | `print` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.profileinstaller` | `profileinstaller` | 1.4.0 | Apache-2.0 |
| 编译或运行 | `androidx.savedstate` | `savedstate`, `savedstate-android`, `savedstate-compose`, `savedstate-compose-android`, `savedstate-ktx` | 1.4.0 | Apache-2.0 |
| 编译或运行 | `androidx.startup` | `startup-runtime` | 1.1.1 | Apache-2.0 |
| 编译或运行 | `androidx.tracing` | `tracing` | 1.2.0 | Apache-2.0 |
| 编译或运行 | `androidx.transition` | `transition` | 1.6.0 | Apache-2.0 |
| 编译或运行 | `androidx.versionedparcelable` | `versionedparcelable` | 1.1.1 | Apache-2.0 |
| 编译或运行 | `androidx.viewpager` | `viewpager` | 1.0.0 | Apache-2.0 |
| 编译或运行 | `androidx.window` | `window`, `window-core`, `window-core-android` | 1.5.0 | Apache-2.0 |
| 编译或运行 | `com.google.guava` | `listenablefuture` | 1.0 | Apache-2.0 |
| 编译或运行 | `com.pico.spatial.ui` | `ui`, `ui-android`, `ui-graphics`, `ui-graphics-android`, `ui-text`, `ui-text-android` | 2.2.3 | PICO 专有 SDK |
| 编译或运行 | `com.pico.spatial.ui.foundation` | `foundation`, `foundation-android` | 2.2.3 | PICO 专有 SDK |
| 编译或运行 | `com.squareup.okio` | `okio`, `okio-jvm` | 3.6.0 | Apache-2.0 |
| 编译或运行 | `org.jetbrains` | `annotations` | 23.0.0 | Apache-2.0 |
| 编译或运行 | `org.jetbrains.kotlin` | `kotlin-stdlib-jdk7`, `kotlin-stdlib-jdk8` | 1.9.10 | Apache-2.0 |
| 编译或运行 | `org.jetbrains.kotlin` | `kotlin-stdlib`, `kotlin-stdlib-common` | 2.4.21 | Apache-2.0 |
| 编译或运行 | `org.jetbrains.kotlinx` | `kotlinx-coroutines-bom`, `kotlinx-coroutines-core`, `kotlinx-coroutines-core-jvm` | 1.11.0 | Apache-2.0 |
| 编译或运行 | `org.jetbrains.kotlinx` | `kotlinx-serialization-bom`, `kotlinx-serialization-core`, `kotlinx-serialization-core-jvm`, `kotlinx-serialization-json-jvm` | 1.8.0 | Apache-2.0 |
| 编译或运行 | `org.jspecify` | `jspecify` | 1.0.0 | Apache-2.0 |
| 仅测试 | `androidx.test` | `monitor` | 1.8.0 | Apache-2.0 |
| 仅测试 | `androidx.test.espresso` | `espresso-idling-resource` | 3.7.0 | Apache-2.0 |
| 仅测试 | `com.almworks.sqlite4java` | `sqlite4java` | 1.0.392 | Apache-2.0 |
| 仅测试 | `com.google.auto.value` | `auto-value-annotations` | 1.11.1 | Apache-2.0 |
| 仅测试 | `com.google.errorprone` | `error_prone_annotations` | 2.47.0 | Apache-2.0 |
| 仅测试 | `com.google.guava` | `failureaccess` | 1.0.3 | Apache-2.0 |
| 仅测试 | `com.google.guava` | `guava` | 33.6.0-jre | Apache-2.0 |
| 仅测试 | `com.google.guava` | `listenablefuture` | 9999.0-empty-to-avoid-conflict-with-guava | Apache-2.0 |
| 仅测试 | `com.google.j2objc` | `j2objc-annotations` | 3.1 | Apache-2.0 |
| 仅测试 | `com.google.testparameterinjector` | `test-parameter-injector` | 1.22 | Apache-2.0 |
| 仅测试 | `com.ibm.icu` | `icu4j` | 78.3 | Unicode-3.0 |
| 仅测试 | `javax.annotation` | `javax.annotation-api` | 1.3.2 | CDDL-1.1 或 GPL-2.0 + Classpath Exception |
| 仅测试 | `javax.inject` | `javax.inject` | 1 | Apache-2.0 |
| 仅测试 | `org.bouncycastle` | `bc-jdk18on-bom`, `bcprov-jdk18on` | 1.85 | Bouncy Castle Licence |
| 仅测试 | `org.conscrypt` | `conscrypt-openjdk-uber` | 2.6.2 | Apache-2.0 |
| 仅测试 | `org.hamcrest` | `hamcrest-core` | 1.3 | BSD-3-Clause |
| 仅测试 | `org.jetbrains.kotlinx` | `kotlinx-coroutines-test-jvm` | 1.11.0 | Apache-2.0 |
| 仅测试 | `org.ow2.asm` | `asm`, `asm-commons`, `asm-tree` | 9.10.1 | BSD-3-Clause |
| 仅测试 | `org.robolectric` | `nativeruntime-dist-compat` | 1.0.19 | Apache-2.0 |
| 仅测试 | `org.robolectric` | `annotations`, `junit`, `nativeruntime`, `pluginapi`, `plugins-maven-dependency-resolver`, `resources`, `sandbox`, `shadowapi`, `shadows-framework`, `utils`, `utils-reflector` | 4.17 | MIT |
| 仅测试 | `org.yaml` | `snakeyaml` | 2.6 | Apache-2.0 |

可用 `./gradlew :app:dependencies --configuration compat3dDebugRuntimeClasspath` 复核运行时依赖。空间版将配置名换成 `spatialDebugRuntimeClasspath`。公开制品元数据见 [Google Maven](https://maven.google.com/) 与 [Maven Central](https://central.sonatype.com/)。
