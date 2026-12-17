# 开源许可与来源说明

## 项目许可

本项目采用 **GNU Affero General Public License v3.0（AGPL-3.0）**，完整许可证文本见仓库根目录的 [LICENSE](../../../../LICENSE)。

除另有说明外，本仓库中的源代码、界面实现与文档均按 AGPL-3.0 提供。第三方组件、代码、码表与素材仍遵循各自许可证；第三方许可证不改变相应作品的权利归属。

## 应用依赖与处理引擎

- **Compose Multiplatform 与 AndroidX**：Compose Runtime、Compose Foundation、Compose UI、Compose Components Resources，以及 AndroidX Activity Compose、Core KTX、Lifecycle ViewModel Compose、DataStore Preferences、Graphics Path，均采用 Apache License 2.0。Graphics Path 使用的本地原生库包含 16 KB RELRO 对齐补丁。
- **Miuix 0.9.5-rc06**：`miuix-ui`、`miuix-glass`、`miuix-preference`、`miuix-icons-symbol` 及其 `miuix-blur` 等配套依赖，采用 Apache License 2.0。
- **QuickJS（测试 oracle）**：QuickJS 2021-03-27 引擎采用 MIT License；`app.cash/quickjs-java` 包装采用 Apache License 2.0。本项目保留基于 app.cash 0.9.2 包装重新编译、用于 16 KB 页面兼容的本地 AAR（`app/libs/quickjs-android-0.9.2-16kb.aar`），仅供迁移差分的 Android 仪器测试使用，不作为生产处理引擎依赖。
- **pinyin-pro 3.27.0**：MIT License，Copyright (c) 2022-present zh-lx。生产正文运行时由 C++ 原生引擎使用构建时从仓库固定 bundle 提取的字符、词组、数词规则和现有 zi 权重数据；Kotlin 实现保留用于头部／列探测和差分参考；生成的 TSV 保留 MIT 声明，不执行 pinyin-pro JavaScript。提取脚本核验 bundle git blob `3e99fe6a2420c10d6fa656790952da4e5bcf5d3d` 与 zi 权重 blob `b0d4d9fcb2851c805cf2af5efe38b1f101d9c5ec`。原始 JS 仅编入 instrumented test oracle，不进入生产 APK。
- **Kotlinx Coroutines / Kotlinx Serialization**：Apache License 2.0。
- **JetBrains Annotations**：Apache License 2.0。
- **Guava ListenableFuture**：Apache License 2.0。

## 移植的界面代码

- **c001apk**（[KiritoXDone/c001apk](https://github.com/KiritoXDone/c001apk)，参考提交 `8cfc1c099c5b473614e02f68de3fd1091cd571dc`）：GNU Affero General Public License v3.0（AGPL-3.0）。`Api33BarBackdrop.kt`、`BarBackdrop.kt` 的模糊栏管线，以及顶栏、底栏、词库分类轨道的玻璃布局与交互，参考/移植自该项目的 `app/src/main/java/com/example/c001apk/compose/ui/component/Api33BarBackdrop.kt`、`BlurredBar.kt`、`MiuixScaffold.kt`、`MiuixNavigationScaffold.kt`、`MiuixTabs.kt`；关于页的居中图标、版本信息与项目列表布局参考该项目的 `ui/settings/AboutScreen.kt`；`FlowLightBackground.kt` 的流光渐变背景移植自该项目的 `ui/component/FlowLightBackground.kt`。
- **云端页胶囊分层材质**：参考 c001apk 提交 [`dbde3bab396f99ed4de4dd7ec1a56f18f7f022e6`](https://github.com/KiritoXDone/c001apk/blob/dbde3bab396f99ed4de4dd7ec1a56f18f7f022e6/app/src/main/java/com/example/c001apk/compose/ui/component/MiuixTabs.kt) 的 `Os4TabRow`：外层独立绘制玻璃材质、内层官方页签关闭重复材质。本项目复用已有 `Api33BarBackdrop.glassTabModifier`，保留其 c001apk AGPL-3.0 和 BoxProxy GPL-3.0 来源；官方页签继续使用 Miuix 0.9.5-rc06（Apache-2.0）。
- **BoxProxy**（[boxproxy/boxproxy](https://github.com/boxproxy/boxproxy)，提交 `bf0b1d5`）：GNU General Public License v3.0（GPL-3.0）。c001apk 的渐进模糊与标签材质实现注明参考该项目，本次移植一并保留该来源说明。
- **Mishka**（[YuKongA/Mishka](https://github.com/YuKongA/Mishka)）：GNU General Public License v3.0（GPL-3.0）。固定顶栏滚动页与玻璃底栏参数参考该项目。
- **bdFun**（[QxTeak/bdFun](https://github.com/QxTeak/bdFun)，来源提交 `ba8f58107bdc0b8c7cee1a3ee192de11b32ff064`）：GNU General Public License v3.0 only（GPL-3.0-only）。词库多选操作条及配套玻璃材质组件移植自该项目，保留原包名与实现，集成在 `app/src/main/java/com/aritxonly/teak/common/`，不再依赖独立本地 Gradle 模块。

## bdFun 来源与许可证记录

- 原始第三方声明、逐文件来源清单与致谢快照随应用保留在 `licenses/bdFun/THIRD_PARTY_NOTICES.md`、`licenses/bdFun/docs/PROVENANCE.md` 和 `licenses/bdFun/docs/CREDITS.md`；原导入适配记录保留在 `licenses/bdFun/INTEGRATION.md`。快照中的历史目录和组件名称保留原文，不表示当前工程仍包含同名模块或全部上游功能。
- 原始 GPL 文本保留在 `licenses/bdFun/LICENSE`；Deadliner、Miuix 与 Lucide 的原始许可证分别保留在 `licenses/bdFun/third_party/deadliner/LICENSE`、`licenses/bdFun/third_party/miuix/LICENSE` 和 `licenses/bdFun/docs/licenses/`。迁入源码的已有版权与来源标头保持原样。
- 上游声明中涉及 bdFun 其他模块的条目仅作为原始来源记录；当前工程只保留现有界面实际依赖的组件文件及其必要依赖。原有测试及其专用 Sheet 辅助源码迁入 `app/src/test/java/`，测试使用 JUnit 4.13.2 与 AndroidX NavigationEvent Compose 1.2.0（Apache-2.0），不将测试辅助组件编入 APK。

## 辅助码数据与多音字数据

- **墨奇、自然码及万象野鹤扩展码表**：来源于 [rime-wanxiang](https://github.com/amzxyz/rime-wanxiang/tree/47f0c48787ce08d6c37526a2612163a946de5668) 固定提交 `47f0c48787ce08d6c37526a2612163a946de5668`。原页面保留 CC BY 4.0 与相关墨奇 MIT 声明；万象野鹤扩展并非未经修改的官方小鹤码表。逐字选择来源顺序中的首个完整两字母码。
- **kirakira 辅助码表**：来源于 [LikeLucia/kirakira](https://github.com/LikeLucia/kirakira/tree/8746a2bb53355bf1b775fe0874a3ef5993278ec7) 的 `aux_code.csv`（提交 `8746a2bb53355bf1b775fe0874a3ef5993278ec7`）。该码表基于墨奇码魔改（字根与单字拆分改动见其 README），共 43216 字，其中 7 个字保留兼容码。来源未声明许可证；本工程未另行指定其许可证。
- **多音字权重**：由用户提供的 `zi.dict.yaml` 提取，仅内置于应用中用于本地多音字排序；提供的数据未附独立许可声明。

## 来源链接

- pinyin-pro：https://github.com/zh-lx/pinyin-pro
- rime-wanxiang：https://github.com/amzxyz/rime-wanxiang/tree/47f0c48787ce08d6c37526a2612163a946de5668
- kirakira：https://github.com/LikeLucia/kirakira/tree/8746a2bb53355bf1b775fe0874a3ef5993278ec7

## Unicode 标准化与大小写数据

C++ 正文引擎的固化 Unicode 映射由生成时 ECMAScript 的 NFD/NFC、大小写和 Unicode 属性查询提取。原生成工具未提供 Unicode 版本号，不将其表述为特定 Android ICU 版本；运行时不依赖 JavaScript。标准化算法为本项目实现，Unicode 数据随附官方 Unicode License V3 声明。官方来源：https://www.unicode.org/license.txt（读取于 2026-12-09）。


UNICODE LICENSE V3

COPYRIGHT AND PERMISSION NOTICE

Copyright © 1991-2026 Unicode, Inc.

NOTICE TO USER: Carefully read the following legal agreement. BY
DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING DATA FILES, AND/OR
SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE
TERMS AND CONDITIONS OF THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT
DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.

Permission is hereby granted, free of charge, to any person obtaining a
copy of data files and any associated documentation (the "Data Files") or
software and any associated documentation (the "Software") to deal in the
Data Files or Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, and/or sell
copies of the Data Files or Software, and to permit persons to whom the
Data Files or Software are furnished to do so, provided that either (a)
this copyright and permission notice appear with all copies of the Data
Files or Software, or (b) this copyright and permission notice appear in
associated Documentation.

THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
THIRD PARTY RIGHTS.

IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS INCLUDED IN THIS NOTICE
BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT OR CONSEQUENTIAL DAMAGES,
OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS,
WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION,
ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THE DATA
FILES OR SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall
not be used in advertising or otherwise to promote the sale, use or other
dealings in these Data Files or Software without prior written
authorization of the copyright holder.


## 超级岛通知

- **Shizuku API / Provider 13.1.5**：https://github.com/RikkaApps/Shizuku-API ，Apache-2.0。
- **HiddenApiBypass 6.1**：https://github.com/LSPosed/AndroidHiddenApiBypass ，Apache-2.0。
- **Xiaomi-SuperIsland-Playground**：https://github.com/HuberHaYu/Xiaomi-SuperIsland-Playground ，参考提交 `0390883c620597a33acf5039600f32567af077b3`。Copyright 2026 Huber_HaYu，Apache-2.0。`IslandAurogonGate.kt` 改编其 Aurogon/XMSF 验证机制，增加持久恢复标记与会话失败停止重试；未引入完整 SDK 或媒体模拟功能。原始许可证随应用保存在 `licenses/hyper-island/Apache-2.0.txt`。
- **HyperIsland-ToolKit**：https://github.com/D4vidDf/HyperIsland-ToolKit ，参考提交 `73010c1e59d75a8d89cf4cdfa6ff887b7645037c` 的协议字段（Apache-2.0）；未直接复制实现或引入运行库。小米协议参考：https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2131 。
