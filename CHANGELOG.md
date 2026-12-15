# Changelog

## 未发布

### 修复
- Piper：provider 崩溃标记改为按模型隔离（`bad_<model>_<provider>`），全部后端被禁用时给出可恢复的提示而不是反复原生崩溃
- Piper：VITS 模型同时传 lexicon 与 espeak dataDir，英文与生僻字不再被静音
- Piper：首段流式播放接入韵律层，且缓存改为原子写入，半截 WAV 不会再被当成有效缓存
- Piper：播放器面板实时显示真实推理后端，开启 GPU 加速时预热当前选中模型

### 优化
- Piper：引擎级推理互斥下沉到引擎池，低内存设备只缓存一个模型并响应系统内存紧张
- Piper：子句上限 120→60 字，推理线程数按 CPU 核数收敛

---

## [3.2.3] - 2026-12-16

### 新增
- Piper 离线朗读韵律：按标点切分子句并插入停顿，按角色/情绪/句长微调逐句语速，超长子句自动切分
- 修正「长」多音字：修正“乡长”读音，补充区长/厅长/长知识/长公主等 40 个 zhǎng 词条，并对“长+动词/亲属称谓”提供规则兜底

### 优化
- 用户语速控制下沉到播放器，合成缓存不再因语速变化重复生成
- 朗读文本规范化：合并重复标点、移除零宽字符
- 多音字词表改为独立 asset（`app/src/main/assets/piper_lexicon/`），CI 发布同样生效

### 测试
- 新增 `PiperProsodyRendererTest`，补充多音字规范化与同角色相邻引语合并回归测试

---

## [3.2.2] - 2026-12-13

### 变更
- 移除小雅音色，内置音色调整为超雯、Baker 两组；Piper 资产同步更新，安装包体积减少约 63MB
- 修正“行长”及常见姓氏多音字读音：解缙、仇英、区楚良、查良镛、朴树、单田芳
- 新增中文朗读文本规范化：电话、日期、时间、百分比、单位、货币、分数、数字区间、版本号等
- 数字区间统一读“到”；不强行把裸 4 位数字判定为年份
- CI release 资产切换为 `piper-assets-v2.tar.gz` 并固定 SHA256

### 测试
- 新增 `PiperTextNormalizerTest`

---

## [Unreleased]

### Fork 新增特性

- **MD3 主题系统**：基于 Material Design 3 + Monet 引擎重构全部主题，支持动态取色、预测性返回手势、共享元素动画
- **Jetpack Compose 迁移**：逐步从传统 View 迁移至 Compose，已完成主框架、设置、搜索、书架等核心页面
- **有声书重构**：基于 sherpa-onnx 重构本地 TTS 引擎，支持 VITS/Matcha 两种模型，共 2 组内置音色（超雯、Baker）
- **阅读记录增强**：支持时间轴视图、章节维度统计、阅读数据导出
- **书架布局增强**：新增多种布局选择，平板端专门优化，智能伴生分组（自动归类已读/未读）
- **书籍备注**：新增书籍备注功能，支持手动添加和自动同步
- **手柄支持**：支持手柄上下翻页、按键映射配置
- **漫画阅读增强**：更健全的漫画阅读体验，支持多页预览、缩放
- **发现页重构**：全新发现界面，支持分类浏览、热门推荐
- **配置架构治理**：通过 `verifyConfigArchitecture` 护栏禁止配置回退、DAO 直连等架构腐败

### 依赖更新
- 升级至 Android SDK 37 (targetSdk 37)
- 升级至 Kotlin 2.4.0
- 升级至 AGP 9.2.1
- Cronet 更新至 128.0.6613.40
- sherpa-onnx 1.13.6，内置超雯（VITS）、Baker（Matcha）2 组音色

---

## [3.2.1] - 2026-12-11

### 新增
- Piper 本地朗读首段流式播放：首块生成即开始出声，显著降低首声延迟

### 优化
- 引擎池改为 LRU + 引用计数，最多缓存 2 个引擎，避免常驻内存膨胀
- 下一章预合成后移到当前章合成完毕之后，避免抢占前台引擎造成播放卡顿
- Piper 模型直接从 assets 读取，不再首次使用时拷贝到 filesDir
- 按模型配置 ONNX 推理线程数（大模型 4 线程）
- release 包移除 x86/x86_64，仅保留 arm（模拟器请使用 debug 构建），减小发布体积

### 升级
- sherpa-onnx 1.13.8（onnxruntime 1.28.2）

### 修复
- NNAPI 开关切换后重新探测推理 provider
- 为流式回调补充 R8 keep 规则，避免 release 闪退

### 测试
- 新增 WavCodec、PlaybackMediaTags、EngineEvictionPolicy 单测与流式播放仪器测试

---

## [3.2.0] - 2026-09-05

### 新增
- 本地 TTS 基于 sherpa-onnx 重构，支持 VITS/Matcha 模型（小雅、超雯、Baker 3 组音色）
- 阅读记录时间轴视图
- 书籍备注功能
- 手柄翻页支持
- Compose 阅读器渲染器（Lab 模式）

### 变更
- 主题系统全面重构为 Material Design 3 + Monet
- 从 View 系统迁移至 Jetpack Compose（主框架、设置、搜索等）
- 包名从 `io.legato.kazusa` 修正为 `io.legado.md3`
- 应用名从 `Legado` 更名为 `Legado MD3`

### 修复
- 修复 TTS 多音色切换崩溃问题
- 修复阅读配置绕过 Gateway 的问题
- 修复多窗口模式下状态丢失的问题

---

## [基于 Legado 上游]

本项目基于 [gedoor/legado](https://github.com/gedoor/legado) 开发，继承上游所有功能。
上游变更已通过合并策略同步，本记录仅列出分支独有变更。
