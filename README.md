# 澎湃智聊 · MiPulse AI

面向小米澎湃 OS 4 / 骁龙 8 至尊版（SM8750、Qualcomm Oryon）的 Android 本地对话应用。当前版本 **1.0.4**。模型推理运行在本机 CPU，不调用云端模型；用户主动下载模型时需要联网。支持通过系统文件选择器导入 GGUF。专项档是线程预设，不是对所有机型的最优性能保证。不含 GPU/NPU 后端。

## 上下文和输出

- **调优 → 允许模型思考**默认关闭。支持 `enable_thinking` 的 GGUF 使用模型自己的聊天模板；部分推理模型不能关闭内部计算。两种模式都只显示和保存最终回答，JSON 始终请求关闭思考。

- 按模型聊天模板实际分词，在同一预算内安排系统提示、完整的历史轮次、当前问题和输出空间。历史装不下时压缩或省略旧轮次；单轮仍放不下会提示，不静默删除系统提示。
- 默认按任务估算最大输出长度，也可固定上限。JSON 模式约束为一个紧凑 JSON 对象，在概率截断之前应用文法，保存前检查是否完整；达到预算不等于生成成功。
- decode / prefill 分设线程数，支持 Q8 KV 和 Flash Attention。Q8 与 Flash Attention 联动。上下文分配参考可用内存和模型几何参数，失败会尝试较小窗口。
- 内存中复用相同 token 前缀。切换会话时仅同一次模型加载可使用自己的短 KV 快照（最多 2048 token、每份约 64 MiB、总配额 128 MiB，位于缓存目录）。重载模型后从文本重算。生成中不能切会话或重载。
- 系统热状态达到严重等级时只缩减预算，不把正常空行当停止符。生成期间尝试开启前台服务；锁屏行为仍取决于设备设置。会话文本原子写入应用私有目录，聊天和 KV 不参与系统云备份/换机迁移。旧版已经生成的外部备份不受本版本追溯控制。

## 构建与测试

需要 JDK 17+、Android SDK Platform 35、Build Tools 35、NDK `28.0.13004108`、CMake `3.22.1`、Python 3.12+。配置 `ANDROID_HOME` 或本地 `local.properties`。**新克隆**先下载固定提交的 llama.cpp，再构建：

```sh
python tools/fetch_llama.py
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Windows PowerShell 使用 `./gradlew.bat`。`BUILD/src` 是未纳入 Git 的依赖目录；已有源码不会被下载脚本覆盖。Gradle 通过 `externalNativeBuild` 直接编译 JNI，不使用旧 `jniLibs` 预编译库。CPU 内核目标为带 dotprod/i8mm/fp16 的 arm64，不是通用旧 arm64 安装包。Debug 安装包在 `app/build/outputs/apk/debug/app-debug.apk`。UTF-8 宿主机回归测试可用任意 C++17 编译器运行：

```sh
c++ -std=c++17 tests/stream_utf8_test.cpp -o stream-test && ./stream-test
```

`assembleRelease` 默认产生未签名包。需要安装到原发布版之上时，必须使用兼容的发布签名及相应升级方案。签名材料应存放在工程以外，通过以下环境变量提供，不要提交到 Git：

- `MIPULSE_KEYSTORE`：本地密钥库绝对路径
- `MIPULSE_KEY_ALIAS`、`MIPULSE_STORE_PASSWORD`、`MIPULSE_KEY_PASSWORD`：签名配置

## 怎么验证调优有效

使用同一模型和提示，在目标真机上比较 4/6/8 个 decode 线程，记录冷启动、缓存命中、持续生成和锁屏恢复。界面首段延迟从发起请求到第一个可显示文本回调计算（不含屏幕下一帧绘制）；诊断跑分使用独立上下文，输入固定 512 个 token，最多生成 64 个，模型可提前结束。不以输出被截短当作提速指标。

[AUDIT-2026-12-07.md](AUDIT-2026-12-07.md) 记录的是 **1.0.2 修复前**的审查，不是当前版本的真机测试报告。
