# Kotlin 引擎迁移说明

## 基线与范围

- 上游固定基线：`d882a13743b4674cc9c71a2f05f887e926a3f207`（分支 `ui-heading-spacing-queue-cancel`）。任务分支为 `kotlin-processing-engine`。
- 生产处理保留 `ProcessingEngine` API、流式文件/ZIP I/O、队列、SAF 导入导出、报告和临时文件清理；逐行词库算法迁至 Kotlin。
- 生产 APK 不执行 QuickJS、pinyin-pro JavaScript 或 `dict_engine.js`。旧实现仅编入 Android instrumented tests 作差分 oracle；CI 检查 APK 不含 QuickJS/旧 JS 资产且含生成的 Kotlin 拼音数据。

## 拼音数据

- 构建时脚本 `tools/pinyin-data.mjs` 从仓库固定 blob 生成 TSV：pinyin-pro 3.27.0 (`3e99fe6a2420c10d6fa656790952da4e5bcf5d3d`) 与 zi 权重 (`b0d4d9fcb2851c805cf2af5efe38b1f101d9c5ec`)。不访问网络、不需 npm；Android 运行时只读 Kotlin 资产。
- 提取默认单字读音、normal-mode 词组及数词规则、zi 权重。Kotlin 实现默认最大概率分词；zi 至少两种读音时才以最高权重覆盖生成拼音。
- 构建同步生成超过 30,000 条 pinned-bundle oracle 输入，JVM 测试比较有调/无调结果。surname/custom dictionaries API 未迁移，因为当前 DictsBox 管线未调用。

## 资源与失败安全

- 输入遇非法字符编码时失败；保留 256 KiB 行预算、ZIP 10,000 条/单条解压 256 MiB/总量 512 MiB 预算。ZIP 拒绝绝对路径、盘符、反斜杠和 `..` 路径段。异常或取消不发布部分结果，并清理本任务临时输出/明细。
- Kotlin 行解析保留原始列跨度及换行；若向位于词语列前方的已占用非拼音列插入编码会导致后续列错位，fail-closed 保留原行并在报告记录原因。
- 拼音生成单词上限 16,384 Unicode 码点，超限明确失败以约束分词临时内存；不静默截断。行循环、混合码对齐、拼音表读取/分词、辅助码表读取有协作取消检查（约每 128 字符/记录；文件系统调用无法强制中断）。缓存有界：词语 1,024 项（键不超过 128 UTF-16 code units）、单字读音 4,096 项；辅助码表仅缓存当前选择的一种。
- 用户提供的 zi 权重数据未附独立许可声明；本任务沿用既有数据，不声称其许可已解决。新增的 pinyin-pro 数据资产保留其 MIT 声明。QuickJS/绑定许可证仍记录，但只供测试 oracle 使用。

## 验证边界

`Kotlin engine CI` 在任务分支及指向原分支的 PR 上运行完整 Release JVM 单测、minified Release APK 构建/APK 快速检查和 Android 模拟器差分管线测试。不传正式签名密钥、不执行版本回写或 GitHub Release；上传的是 debug-key 签名的短期 CI 验证包，不是正式发布 APK。

CI 通过不等于 65 MB 词库在 8 Gen 2 上已测出提速。仍需在真机以相同输入、选项和冷/热启动状态对比旧版与迁移版的输出字节、统计、耗时、峰值内存、温度和取消响应。
