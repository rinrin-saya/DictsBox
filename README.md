<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_105.png" alt="DictsBox" width="88">

# DictsBox

基于 Kotlin、C++ JNI、Compose Multiplatform 与 Miuix 的 Android 词库处理工具。

[![Release](https://img.shields.io/github/v/release/rinrin-saya/DictsBox?style=flat-square)](https://github.com/rinrin-saya/DictsBox/releases/latest)
[![Build](https://github.com/rinrin-saya/DictsBox/actions/workflows/Android-APK.yml/badge.svg)](https://github.com/rinrin-saya/DictsBox/actions/workflows/Android-APK.yml)
[![Android](https://img.shields.io/badge/Android-9.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](#下载)
[![License](https://img.shields.io/badge/License-AGPL--3.0-607D8B?style=flat-square)](LICENSE)

[下载](https://github.com/rinrin-saya/DictsBox/releases/latest) · [构建说明](#构建) · [开放源代码许可](app/src/main/assets/THIRD_PARTY_NOTICES.md)

</div>

本地处理 Rime YAML、TXT 与 ZIP 词库：在本机完成拼音补全、辅助码写入或清理、多音字校对与导出，正文不会上传。除「云端」页面按你的配置主动连接 GitHub 仓库下载或同步外，其余全部离线运行。项目为纯 AI 产物。

## 下载

最新的签名安装包在 [Releases](https://github.com/rinrin-saya/DictsBox/releases/latest)。支持 **Android 9.0（API 28）及以上的 ARM64 设备**；顶栏和底栏的玻璃模糊需要 **Android 13（API 33）及以上**（更低版本会回退为纯色材质）。

- 包名：`box.dicts.app`。版本号写在 `version.properties` 里，正式版使用三段式 `MAJOR.MINOR.PATCH`。
- 正式安装包由 GitHub Actions 自动构建并用仓库 Secrets 签名。
- 如果还留着 1.1.0（WebView 旧版），因为签名不同，得先备份好数据再卸载安装。

## 界面预览

以下为应用界面预览（浅色 / 深色）。

<table>
  <tr>
    <th>首页</th>
    <th>词库</th>
    <th>处理详情</th>
  </tr>
  <tr>
    <td><img src="docs/previews/light-home.jpg" alt="首页（浅色）" width="280"></td>
    <td><img src="docs/previews/light-lib.jpg" alt="词库（浅色）" width="280"></td>
    <td><img src="docs/previews/light-processing-details.jpg" alt="处理详情（浅色）" width="280"></td>
  </tr>
  <tr>
    <td><img src="docs/previews/dark-home.jpg" alt="首页（深色）" width="280"></td>
    <td><img src="docs/previews/dark-lib.jpg" alt="词库（深色）" width="280"></td>
    <td><img src="docs/previews/dark-processing-details.jpg" alt="处理详情（深色）" width="280"></td>
  </tr>
</table>

<table>
  <tr>
    <th>设置（浅色）</th>
    <th>设置（深色）</th>
    <th>首页处理记录</th>
  </tr>
  <tr>
    <td><img src="docs/previews/light-settings.jpg" alt="设置（浅色）" width="280"></td>
    <td><img src="docs/previews/dark-settings.jpg" alt="设置（深色）" width="280"></td>
    <td><img src="docs/previews/light-home-history.jpg" alt="首页处理记录（浅色）" width="280"></td>
  </tr>
</table>

## 功能

- **导入与队列**：通过系统 SAF 单选或多选导入，自动排队交给后台前台服务处理；首页显示处理进度、预计耗时和队列状态，可展开全部队列、继续或取消。
- **处理方式**：刷拼音和辅助码、仅刷拼音、仅刷辅助码、仅删辅助码。
- **特殊词库**：支持添加、编辑和删除自定义格式，按文件名或 Rime YAML 头部匹配，也可粘贴一行词条自动识别列号。可单独配置词语列、编码列、音节分隔符、辅助码分隔符、固定权重，或启用连续小鹤对齐；未匹配的文件走常规流程，混在一起导入也会按同一条队列处理。
- **辅助码**：内置自然码、小鹤、墨奇、kirakira、渊默（其他辅助）五套码表，并支持从本地或链接导入自定义 CSV 辅助码表；支持固定分隔符和替换已有辅助码，一字多码会按来源顺序输出。
- **Rime 兼容**：`sort: original` 的词库按原顺序处理、不补权重，在「刷拼音和辅助码」时自动跳过辅助码只刷拼音；中英混排词条只处理汉字，英文和数字保持原样（写入第二列时英文转为小写）。
- **处理设置**：可调拼音声调、默认权重、替换已有拼音 / 辅助码、输入编码（UTF-8 / GB18030）、词语列 / 拼音列、输出路径与同名文件策略。
- **词库管理**：支持搜索、格式与状态标签筛选，以及按文件名 / 文件大小 / 修改时间排序或倒序；长按进入多选，可批量导出为普通文件或 ZIP，或从列表移除。
- **处理报告与多音字校对**：统计处理行数、补拼音、替换辅助码与多音字行数；点进文件详情页可按关键词或行号搜索，逐字核对或直接替换多音字读音并写回结果。
- **云端同步**：独立的「云端」页签分为下载与上传两栏——下载支持多任务管理、长按排序、单连接顺序下载、ZIP 自动解压与批量执行；上传支持扫描本地目录、预览新增 / 修改 / 冲突文件、自定义提交身份并推送至指定 GitHub 仓库。
- **导出与恢复**：支持导出到原目录（需所有文件访问权限）、默认 Download 目录或指定 SAF 目录，同名文件可覆盖或自动加序号；单文件单输出且无多音字时自动导出。导入记录、待处理队列与报告保存在应用私有目录，重启后可恢复状态。
- **主题与交互**：浅色 / 深色 / 跟随系统主题，独立开关顶栏与底栏玻璃模糊效果，使用 Miuix 组件与页面转场动效。

下载文件使用单连接顺序读取；网络中断后等待 3 秒从头重试，最多重试 2 次。取消后再次下载也从头开始；下载完成并通过大小及可用摘要校验后才写入目标目录。旧版分块缓存会在读取配置时清理。

## 超级岛（实验）

关于页每点按应用名 5 次，切换设置页「主题设置」上方「通知」入口的显示或隐藏；入口状态会保存，隐藏不改变已选通知样式与实现方式。
通知页提供三种通知样式：标准通知、实时活动、小米超级岛。实时活动需要 Android 16 及以上并允许实时通知；条件不满足时保留普通通知。
超级岛面向 HyperOS 4 / Android 17，按[官方开发指南](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2131)发送通知扩展参数；设置仅保留「绕过超级岛限制（仅 Shizuku）」开关，关闭时直接发送，显示仍取决于系统支持和焦点通知权限。
开启绕过需先启动并授权 Shizuku。原免高级权限路径已移除，旧版直接发送或免高级权限的选择统一使用直接发送；原 Shizuku 选择与通知样式保留。
Shizuku 路径会短暂调整 XMSF 联网规则，应用会尝试自动恢复；旧版遗留联网状态也会尝试恢复，若联网异常仍持续，请重启手机。
上传预检查显示「检查文件」；确认上传时摘要态和展开态均不显示进度圈，展开文案显示新增与修改数量。下载任务展开态圆环显示百分比；圆环从右侧三点钟方向顺时针增长。
通知页已移除系统通知设置、发送测试通知、手动联网恢复及额外状态提示。通知提交成功不能证明 SystemUI 已显示超级岛。
当前没有 Redmi K70 / HyperOS 4.0.2 / Android 17 真机验证。

真机验收：默认隐藏通知卡片；关于页每点按应用名 5 次切换显示或隐藏，重启后保持状态，已选样式与实现方式不变。
依次测试三种通知样式和 Shizuku 开关，重启后保持选择；上传检查结束后应展开确认卡片，取消、确认和后续进度刷新均不重复触发展开。
真实任务检查自绘进度圈从右侧三点钟方向顺时针增长，以及进度更新、暂停、继续、取消、点击返回及完成移除；撤销 Shizuku 权限时应保留任务与普通通知。

## 构建

环境要求：JDK 21、Node.js 24（仅使用内置模块，不需要 npm）、Android SDK Platform 37.2、Build-Tools 37.0.0、NDK `27.2.12479018` 与 CMake `3.22.1`。在项目根目录放一个 `local.properties` 配好 `sdk.dir`；Node 只在构建时从仓库里固定的 `pinyin-pro` bundle 提取拼音数据，最终 APK 不会运行任何 JavaScript。

```bash
./gradlew :app:assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`。

Gradle 通过 `RELEASE_KEYSTORE_PATH`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 读取 Release 签名配置；没配这些环境变量时，Release 构建会退回 debug 签名，只作本地调试用。

## 工程结构

```
app/src/main/
├── cpp/                         # C++20 JNI 词库正文引擎与 Unicode 表
└── java/box/dicts/app/
    ├── MainActivity.kt          # 应用入口、ViewModel 创建
    ├── App.kt                   # 五页签导航、文件选择、导出、弹层宿主
    ├── data/
    │   ├── Model.kt             # 数据模型、处理选项与输出回执
    │   ├── MainViewModel.kt     # 状态管理、处理队列、会话恢复
    │   ├── KotlinProcessingEngine.kt # 流式处理、ZIP 边界与缓存协调
    │   ├── NativeDictionarySession.kt # C++ 原生行会话封装
    │   ├── NativePinyinBridge.kt      # C++ 原生拼音分词桥接
    │   ├── KotlinDictionarySession.kt # Rime 头部与列探测语义
    │   ├── KotlinPinyin.kt      # Kotlin 侧拼音数据与对照参照
    │   ├── AuxTables.kt         # 辅助码表加载
    │   ├── CustomAuxiliaryCsv.kt# 自定义 CSV 辅助码表解析
    │   ├── ForegroundTaskService.kt   # 后台处理前台服务
    │   ├── ThemeStore.kt        # 主题与处理设置持久化
    │   ├── ExportStore.kt       # SAF / 本地文件与 ZIP 导出
    │   └── cloud/               # GitHub 云端下载、目录同步与配置管理
    └── ui/
        ├── theme/DictTheme.kt   # 浅/深双主题与 MiuixTheme 映射
        ├── components/          # 玻璃顶栏、底栏、卡片与对话框组件
        └── screens/             # Home / Lib / Report / Cloud / Settings / Detail / About 等页面
```

正文词库处理在 `app/src/main/cpp/` 的 C++20 JNI 引擎中完成，Kotlin 层负责头部解析、队列调度、I/O 与界面。

- `pinyin-pro.js`：pinyin-pro 3.27.0（MIT）；仅构建时提取拼音数据，并留给 Android 仪器测试作差分 oracle，不打进生产 APK
- `dict_engine.js`：旧 JS 引擎，同样只给 Android 仪器测试对照，不打进生产 APK
- `kotlin_pinyin.tsv`：Gradle 构建时由 `tools/pinyin-data.mjs` 生成的拼音数据资产
- `aux_tables.tsv.deflate`：墨奇 / 自然码 / 小鹤 / 渊默码 / kirakira 五套辅助码表
- `zi_weights.json.deflate`：多音字读音权重表
- `THIRD_PARTY_NOTICES.md`：第三方来源、组件与许可证完整索引

## 版本说明

- `namespace` 与 `applicationId`：`box.dicts.app`
- `versionName` 和 `versionCode` 记在 `version.properties` 里；`versionName` 为三段式 `MAJOR.MINOR.PATCH`，手动触发 Release 时末段递增（2.1.1 → 2.1.2，末段到 9 后进位），`versionCode` 每次构建都会递增，避免同 code 无法覆盖安装。
- 正式签名由 GitHub Actions 使用仓库 Secrets 完成。

## 参与贡献

欢迎提 Pull Request。尽量一个 PR 只解决一件事，写清楚改动目的和实际测过的范围；如果移植了上游代码，请保留原有版权头并标明来源与提交 SHA。

## 文档

- [开放源代码许可与来源说明](app/src/main/assets/THIRD_PARTY_NOTICES.md)
- [项目许可证](LICENSE)

## 致谢

- [KiritoXDone/c001apk](https://github.com/KiritoXDone/c001apk)：界面、导航、流光背景与模糊玻璃效果的参考及部分移植来源（AGPL-3.0）。
- [boxproxy/boxproxy](https://github.com/boxproxy/boxproxy)：渐进模糊与标签材质实现参考（GPL-3.0）。
- [YuKongA/Mishka](https://github.com/YuKongA/Mishka)：固定顶栏滚动页与玻璃底栏参数参考（GPL-3.0）。
- [QxTeak/bdFun](https://github.com/QxTeak/bdFun)：词库多选操作条及配套玻璃材质组件的移植来源（GPL-3.0）。
- [compose-miuix-ui/miuix](https://github.com/compose-miuix-ui/miuix)：界面组件、图标与主题组件（Apache-2.0）。
- [zh-lx/pinyin-pro](https://github.com/zh-lx/pinyin-pro)：离线拼音词典与规则来源（MIT）。
- [amzxyz/rime-wanxiang](https://github.com/amzxyz/rime-wanxiang)：万象码表与辅助码数据来源。
- [yuanz-12/momo](https://github.com/yuanz-12/momo)：渊默辅助码表来源。
- [rinrin-saya/kirakira](https://github.com/rinrin-saya/kirakira)：kirakira 辅助码表来源。
- [bellard/quickjs](https://github.com/bellard/quickjs) 与 [cashapp/quickjs-java](https://github.com/cashapp/quickjs-java)：旧引擎 Android 差分测试 oracle，仅测试构建使用。

## 许可

本项目采用 [GNU Affero General Public License v3.0](LICENSE)。第三方代码、SDK、码表与素材遵循各自许可，具体见[开放源代码许可与来源说明](app/src/main/assets/THIRD_PARTY_NOTICES.md)。
