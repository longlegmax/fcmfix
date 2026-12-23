# fcmfix (Fork)

本仓库是 [kooritea/fcmfix](https://github.com/kooritea/fcmfix) 的 Fork（MIT License），基于上游提交 `e5ba88a`（`versionCode 53`）维护，并在此基础上新增系统层冻结应用唤醒、通知点击同步解冻，迁移到 libxposed API 102，并重构了配置存储与图标加载逻辑。

让 FCM/GCM 唤醒未启动的应用发送通知。

### 附加功能

- 阻止 Android 系统在应用停止时自动移除通知栏的通知
- 在 MIUI/HyperOS(?)/OxygenOS15(?)/ColorOS15(?) 上动态解除来自 FCM 的自启动限制
- 移除 MIUI/HyperOS 对后台应用的通知限制
- 没有预期唤醒目标应用时发送提示通知

### 相对于上游的更新

- 冻结应用唤醒管理：主菜单新增“冻结应用唤醒管理”入口，独立维护系统层解冻名单（需与主界面 FCM 白名单同时勾选才生效）。支持检测并静默解冻已停用、已隐藏、已暂停的应用（含多用户处理），推送到达后按设定时间延迟回冻（默认 20 秒，范围 1 至 300 秒），连续推送会顺延计时，应用处于前台时跳过回冻。
- 点击通知同步解冻：从 SystemUI 点击通知主体或操作按钮时，立即同步解冻同时在主白名单和系统解冻名单中的冻结应用，取消待执行的延迟回冻，本次不再调度回冻。
- 迁移到 libxposed API 102：`minApiVersion` 与 `targetApiVersion` 调整为 `102`，`compileSdkVersion` 升级至 `37`，`autoHotReload` 设为 `false`。`XposedBridge` 适配拦截器与 `Invoker.Type.ORIGIN` 调用；`XposedModule` 增加 `detach()` 清理和 `RemotePreferences` 变更监听（保留广播兜底）；`ReconnectManagerFix` 重构为并发安全的按需解挂，并移除旧的 `com.kooritea.fcmfix.log` 广播接收器及 `GcmChimeraService` 日志反射调用。
- 配置存储重构：抽离 `FcmFixConfig` 与 `FcmFixConfigStore`，UI 进程通过 `XposedService` 与 `RemotePreferences` 同步读写配置并广播通知刷新，补充了相关 JVM 单元测试。
- 界面内存优化：主界面应用图标改为后台线程池（2 线程）按目标尺寸缩放异步懒加载，使用 2 至 8 MB `LruCache` 缓存并在 `onTrimMemory` 和 `onDestroy` 时回收。
- CI 构建与校验：更新 `android.yml`（自动安装 SDK 37），检查依赖解析、单元测试、lint 以及旧版 `de.robv.android.xposed` 字节码残留。

### 兼容性与 LSPosed 作用域

- 支持 Android 10 及以上（`minSdkVersion 29`），需要支持 libxposed API 102 的框架环境，不再兼容 API 100/101。
- `system` 作用域为必需；在 MIUI/HyperOS 上如果推送没有问题，就不需要勾选“电量和性能”（`com.miui.powerkeeper`）。
- 推荐作用域已不含 `com.google.android.gms`，仅在需要 `ReconnectManagerFix` 时自行勾选。

### 关于 FCM

FCM 是在 Android 中由 Google 维护的一条介于 Google 服务器与 GMS 应用之间用于推送通知的长链接。  
一般的工作流程为应用服务器将消息发送到 Google 服务器，Google 服务器将消息推送给 GMS 应用，GMS 应用通过广播传递给应用，应用通过接收到的 FCM 消息决定是否发送通知和通知内容。  
其中 GMS 通过 FCM 广播通知应用时，如果应用处于非运行状态，就会出现 `Failed to broadcast to stopped app`，fcmfix 主要就是解决这个问题。

### 已知问题

- 非 MIUI/HyperOS/OxygenOS15/ColorOS15 系统可能需要给予目标应用类似允许自启动的权限，以及电池选项设置为不优化。
- 使用系统层冻结应用唤醒时，如果应用存在未完成的 WorkManager 任务，回冻后系统日志中可能出现 `Job exists for non-existent package` 提示。
