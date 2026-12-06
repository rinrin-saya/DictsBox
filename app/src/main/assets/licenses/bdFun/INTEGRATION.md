# TeakUI 导入说明

本目录完整导入自 [QxTeak/bdFun](https://github.com/QxTeak/bdFun/tree/ba8f58107bdc0b8c7cee1a3ee192de11b32ff064) 的 `TeakUI/`，来源提交固定为 `ba8f58107bdc0b8c7cee1a3ee192de11b32ff064`。

为使该模块在 DictsBox（AGP 9.5.1、Kotlin 2.4.21、Compose Multiplatform 1.13.0-rc01、Miuix 0.9.5-rc03）中构建，仅做以下适配：

- `build.gradle.kts`：将 bdFun 的 version catalog 别名替换为本工程可解析的显式依赖坐标；Miuix 从 0.9.5-rc01 对齐到本工程固定的 0.9.5-rc03。
- `src/main/kotlin/com/aritxonly/teak/common/chrome/TeakGlassBackButton.kt`、`src/main/kotlin/com/aritxonly/teak/common/modal/TeakActionSheet.kt`：旧版 `MiuixIcons.ChevronBackward` / `MiuixIcons.Close`（Miuix rc01 extended icons）改为 Miuix 0.9.5-rc03 的 `MiuixIcons.Symbol` API；图标仍由 Miuix 绘制，未新增自绘。
- `src/main/kotlin/com/aritxonly/teak/common/navigation/TeakMorphMenu.kt`：Miuix 0.9.5-rc03 的 `GlassTransformPopup` 不再接受 `onExitFinished` / `fadeShadowOnDismiss` 参数，因此删除这两个传参；退场卸载仍由 `TeakMorphMenuRegistry` 原有的延时逻辑控制。该组件不在词库多选操作条链路上。

其余源码未改动。完整来源与第三方许可见 `docs/PROVENANCE.md`、`docs/CREDITS.md` 和 `LICENSE`。

上游 bdFun 根目录的 `THIRD_PARTY_NOTICES.md` 也按原文保留在本目录，作为 TeakUI 导入时的来源与许可证声明快照；其中涉及 bdFun 其他模块的条目不表示这些模块被本项目导入。