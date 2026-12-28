# 更新日志（Changelog）

本文档记录 **Clash Meta Liquid** 各正式版本的变更内容。

## v2.11.39（2026-12-28）

### 上游同步与内核升级

- **对齐上游 ClashMetaForAndroid v2.11.39**：
  - **定时配置更新失败退避重试（上游 #894）**：更新 `ProfileReceiver` 与 `ProfileWorker`，单次定时订阅更新失败（如触发时断网或超时）后不再中断后续计划，而是按 15、30、60... 分钟指数退避自动重试（不超过配置自身更新间隔），待更新成功后自动清零失败计数并恢复正常周期。
  - **升级 mihomo 内核至 v1.19.36（`d3dadabf`）及 Go 依赖（上游 #892）**：同步更新 `core/src/foss/golang/clash` 子模块与 `go.mod` / `go.sum`，纳入 Naive 出站/入站/UoT、Sudoku v2（tsudoku）、Tailscale `advertise-tags`、Linux/Android 双栈下 `UID`/`PROCESS-NAME` 分流漏匹配 IPv4 修复，以及旧版 SS 与 Trojan WS 分享链接解析修复等内核更新。
- **离线模式协议映射同步**：在 `core/src/main/golang/native/config/offline.go` 中补齐新版内核新增的 `Naive` 协议名称规范化映射，使离线节点浏览与运行态展示保持一致。
- **版本升级**：应用 `versionName` 对齐至 `2.11.39`，`versionCode` 顺延递增至 `211050`（高于 `2.11.38.11` 的 `211049`），确保旧版本可正常覆盖安装并被应用内检查更新正确识别。

## v2.11.38.11（2026-12-21）

### 优化与体验改进

- **“关于”弹窗瞬时弹出优化**：在根构建脚本中通过 `providers.exec` 统一解析内核版本号，编译期注入 `BuildConfig.CORE_VERSION` 并透传至 CMake `GIT_VERSION` 保持同源；前台点击“关于”直接同步读取编译期版本信息并增加防连点重入保护，彻底避免主进程误触 `Bridge` 加载 60 MB 内核库、初始化 Go 运行时及竞争 `cache.db` 文件锁导致的弹窗卡顿与额外内存占用。
- **帮助页面说明与仓库入口更新**：同步更新 8 种语言的帮助页顶部说明文案（保留 `Clash Meta for Android` 并补充 `Clash Meta Liquid`），并在「源代码」分组首位新增本项目仓库入口（`https://github.com/wangbo-96/ClashMetaLiquidForAndroid`）。
- **仓库地址同步更新**：将应用内更新清单默认地址、帮助页源码入口、发版脚本默认仓库与文档链接统一更新为新仓库地址 `wangbo-96/ClashMetaLiquidForAndroid`。

## v2.11.38.10（2026-12-18）

### 优化与功耗改进

- **实时连接轮询零空转休眠**：优化 `ConnectionsViewModel` 轮询循环，在切入后台、手动暂停或核心停止时立即结束待触发的 1.5 秒定时器并转入纯挂起状态，彻底消除非活跃态下的周期空唤醒；同时将初始前台状态交由页面 `ON_START` 生命周期驱动，避免进入页面时重复拉取首屏快照。
- **日志录制去重脱敏**：为 `LogcatWriter.appendMessage` 新增默认关闭的 `alreadyRedacted` 参数，`LogcatService` 统一脱敏后直接写入磁盘，避免实时抓日志期间每条日志重复执行两次脱敏正则扫描。

## v2.11.38.9（2026-12-18）

### 新增功能

- **实时连接监控**：
  - 首页新增「实时连接」入口，支持运行态 1.5 秒自动轮询、随前后台自动暂停 / 恢复以及手动暂停 / 继续刷新。
  - 顶部展示活跃连接数、内核内存占用与累计上下行统计，支持关键字搜索、「全部 / 代理 / 直连 / TCP / UDP」筛选以及「最新 / 流量大优先」排序。
  - 每条连接展示目标域名或地址、来源应用名称、协议徽章、命中规则、代理链（策略组 -> 节点）与流量时长，支持单条断开及二次确认一键关闭全部连接；点击连接详情支持复制域名或一键带入当前域名跳转至内置 DNS 查询诊断。
- **分流规则查看与运行时单条启停**：
  - 首页新增「分流规则」入口，采用 Binder 分片传输流畅加载数千至万级规则列表，支持下拉与手动刷新、按类型 / 内容 / 策略组搜索以及「全部 / 已命中 / 已禁用」筛选。
  - 展示规则序号、类型、匹配内容、目标策略组、规则集条目数与命中次数，并支持在运行中免重载动态禁用或恢复单条规则。
- **内置 DNS 查询诊断与缓存清理**：
  - 设置页新增「网络诊断与缓存」分组，支持通过内核当前 DNS 引擎查询指定域名的 `A / AAAA / CNAME / HTTPS / TXT / MX` 记录，展示响应状态码（如 `NOERROR` / `NXDOMAIN`）、耗时与 TTL，并支持一键复制解析记录。
  - 新增「清理 FakeIP 缓存」与「清理 DNS 缓存」快捷操作，未启动服务时给出友好提示。
- **Geo 数据库本地状态展示与在线一键更新**：
  - Meta 特性页新增「Geo 数据库管理」分组，实时展示本地 `GeoIP` / `GeoSite` / `MMDB` / `ASN` 4 个数据库的安装状态、文件体积与更新时间，同时保留原有手动本地导入功能。
  - 支持「在线一键更新全部 Geo 数据库」及点击单项独立在线更新（运行中优先走内核代理、未运行时自动同步系统 DNS 并直连下载，更新期间展示加载态并防重复触发）。

### 优化与体验提升

- **运行模式免重载热切换**：首页与代理页切换「规则 / 全局 / 直连」模式改为直接调用内核 `setTunnelMode` 热切换，不再触发全量配置重载，切换后即时同步当前落地节点、代理页 `GLOBAL` 分组与通知栏显示；离线态安全落盘并保持预选提示。
- **首页实时上下行速率**：首页核心状态卡片 1 Hz 独立局部刷新接入真正的内核实时瞬时上下行速率（`/s`），同时保留累计转发总流量展示与启停 5 态零高度抖动。
- **Meta 特性页安全重置**：Meta 特性页「重置」按钮改为仅将本页管理的 Meta 特性与域名嗅探选项恢复默认并弹出明确确认提示，不再误清空覆写设置中的端口、DNS、模式等其他配置。
- **完整 8 语言适配与 Liquid Glass 性能预算**：新增界面与设置项均补齐简体中文、繁体中文（香港 / 台湾）、English、日本語、한국어、Русский、Tiếng Việt 8 种语言资源，并采用轻量玻璃卡片（`LightweightGlassCard`）控制同屏折射预算。

### 稳定性、安全与修复

- **内核与 JNI 资源泄漏修复**：
  - 修复 `override.go` 文件描述符（FD）泄漏，改为同目录临时文件同步写盘后原子重命名覆盖，并为 Persist / Session 槽位增加 `sync.RWMutex` 并发保护。
  - 修复 `tunnel.go` 的 `healthCheck` 遗漏 `C.release_object` 导致的 JNI GlobalRef 泄漏，以及 `subscribeLogcat` 在日志通道关闭后 Go 侧 goroutine、订阅与 JNI 引用永不释放的问题。
- **流量换算与订阅到期时间戳修复**：
  - 修复 `bridge_helper.c` 中 GiB 换算系数笔误（`1042` 修正为 `1024`）及 `Traffic.kt` 流量量纲混加与 1025-1034 字节边界格式化异常。
  - 修复订阅 `subscription-userinfo` 到期时间戳兼容逻辑，避免机场直接返回毫秒级时间戳时二次乘以 1000 溢出。
- **全链路敏感信息脱敏**：
  - 在 Go 订阅拉取错误链路、`:common` 统一脱敏工具（`SensitiveRedactor`）、`:service` 通知/广播错误与 `:app` 实时日志、历史日志加载/导出/复制、崩溃日志展示/复制/分享及订阅异常日志中全链路脱敏 URL 凭据/查询参数、`AGE-SECRET-KEY` 私钥及常见 Authorization/Token/密码片段。
- **广播安全与服务稳定性修复**：
  - 修复 `Broadcasts.kt` 动态接收器未维护 `registered` 状态导致的重复注册泄漏，并补齐 `Permissions.RECEIVE_SELF_BROADCASTS` 权限校验；升级 `registerReceiverCompat` 在 Android 13+ 默认使用 `RECEIVER_NOT_EXPORTED` 同时保障系统受保护广播正常接收；修复 `TimeZoneModule` 系统广播权限误配置。
  - 修复 `ClashManager.clearOverride` 遗漏重载广播的问题；修复编辑/Pending 配置及无新流量头时丢失历史订阅流量与到期统计的问题；修复 `service/src/main/AndroidManifest.xml` 中 `ProfileReceiver` Action 缺失 `$` 符号及命名不一致的缺陷。
- **构建与发版工程优化**：
  - 移除 `gradle.properties` 中跨平台不兼容的硬编码 `org.gradle.java.home` 与废弃 `kapt.*` 配置；修复 `scripts/publish-release.ps1` 在 `-SkipBuild` 模式下仅按修改时间取包的风险，改为严格按版本号正则校验 APK 文件名。
  - 新增 Go 单元测试覆盖配置读写并发安全、脱敏与到期时间、模式热切换、连接快照、规则启停、DNS 诊断与 Geo 更新校验。
