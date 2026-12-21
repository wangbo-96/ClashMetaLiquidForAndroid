# Clash Meta Liquid

基于 [MetaCubeX/ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) 与 [mihomo (Clash.Meta)](https://github.com/MetaCubeX/mihomo) 内核定制维护的 Android 客户端。

在完整保留上游 Clash.Meta 内核能力的基础上，全面重构为 **Jetpack Compose + iOS 26 Liquid Glass（液态玻璃）** 视觉与**单 Activity Navigation Compose** 四页签交互，并新增**未启动服务时的离线节点浏览 / 预选 / 测速**、**自动策略组手动固定与恢复自动**、**实时连接监控 / 分流规则热启停 / 内置 DNS 诊断**、**Geo 数据库状态查看与在线一键更新**、**流媒体与 AI 平台解锁测试**、**基于 GitHub Releases 的应用内自更新**，以及**单架构（`arm64-v8a`）编译与一键发版脚本**。

---

## 核心特性

### 1. Liquid Glass 液态玻璃界面与单 Activity Compose 架构

- **Jetpack Compose + Liquid Glass 视觉体系**：全面移除传统 XML 布局、DataBinding 与 `kapt`，采用纯 Compose 构建界面；采用纯净中性液态背景层与零模糊分级液态玻璃材质（在「设置 -> 应用 -> 外观与显示」提供「自动 / 完整折射 / 轻量透明 / 关闭」4 档渲染切换，支持 Android 13+ AGSL 光学透镜折射、省电模式或低内存设备自动降级与高对比实时材质预览）、iOS 连续曲率同心圆角（Android 12+ 底部导航栏在 24-32 dp 间自适应屏幕物理圆角）与深浅色实时切换（支持跟随系统 / 浅色 / 暗黑模式切换），并焕新液态银猫自适应桌面图标与通知栏图标。
- **单 Activity 四页签主壳**：基于 Navigation Compose 与 ViewModel 状态管理，在主界面常驻 **首页 / 代理 / 配置 / 设置** 四个页签，底部悬浮液态玻璃胶囊导航栏配合液滴指示器顺滑切换；支持页签预见式返回手势与二级页面全屏覆盖式滑动转场，重复点击当前页签平滑滚回顶部，非首页按系统返回键自动切回首页。
- **首页信息总览**：
  - **核心状态卡片**：统一展示已停止 / 启动中 / 运行中 / 停止中 / 无配置引导 5 种状态且保持卡片内容高度一致（启停切换零高度抖动），运行中以 1 Hz 独立局部刷新累计转发流量与实时上下行速率，点击一键启停服务。
  - **模式快捷切换条**：三段式液态水滴胶囊一键切换「规则分流 / 全局代理 / 全部直连」，运行中支持免重载毫秒级热切换并同步刷新当前落地节点与通知栏，离线时自动持久化预选。
  - **当前节点卡片**：自动沿主力策略组向下追踪嵌套子组至最终真实落地节点，展示节点名、协议类型与延迟徽章（1-100 ms 绿色、101-300 ms 琥珀色、高于 300 ms 珊瑚红），点击直达代理页并定位到对应策略组。
  - **配置订阅卡片**：支持自动解析订阅名称、已用 / 总流量进度条（使用率 >= 85% 琥珀预警、>= 100% 红色超额警示）与到期日期（7 天内临期提醒、已过期高亮提醒）；若配置不含订阅流量信息，平滑回退为配置类型与上次更新时间。
  - **外部资源、网络诊断、解锁测试与日志卡片**：运行中且存在外部资源（Providers）时显示资源数量入口；提供并排轻量玻璃卡片一键直达**实时连接**与**分流规则**；提供**解锁测试入口卡**直达流媒体与 AI 解锁检测；日志卡片实时展示录制中状态或本地已保存日志份数。
- **全屏安全区、无障碍与多语言适配**：统一处理系统状态栏、系统导航条、刘海挖孔、横屏安全区与底部悬浮导航栏避让；补齐 48 dp 最小触控热区、TalkBack 语义描述、RTL 镜像、TV D-Pad 焦点环与宽屏居中阅读宽度约束，支持简体中文、繁体中文（香港 / 台湾）、English、日本語、한국어、Русский、Tiếng Việt 共 8 种语言。
- **通知栏配置与节点同显**：动态流量通知与静态运行通知均支持同时展示当前节点名称与配置名称（直连模式显示本地化「直连模式」，无法解析节点时自动回退为仅显示配置名称），节点解析规则与首页「当前节点」卡片一致；动态通知在折叠态将标题设为节点名称（配合副标题累计流量）并在第二行网速后展示配置名称，展开态标题行紧凑展示「当前节点名称 · 配置名称」；在切换配置、切换模式、手动选点、取消自动策略组固定、测速及更新外部资源时即时刷新，并支持亮屏同步及动态模式周期同步自动策略组切换。

### 2. 代理控制、自动策略组固定与离线测速

- **无需启动服务即可查看节点**：未开启 VPN / 代理服务时，代理页会直接离线解析当前激活配置（支持 `proxies`、本地已缓存或内联 `proxy-providers`、过滤与覆写规则以及 Age 解密），并在顶部显示「离线」轻提示徽章。
- **离线预选持久化**：离线状态下不仅可直接切换 `Selector` 分组节点，也支持对 `URLTest` 与 `Fallback` 自动策略组提前手动固定节点或恢复自动；选择结果立即写入本地数据库，下次启动服务时自动生效。
- **自动策略组临时固定节点与一键恢复自动**：无需修改订阅原文件或重载配置，支持对 `URLTest` 与 `Fallback` 策略组手动点选并临时固定节点（本地持久化保存，重启应用与更新订阅后保留；`URLTest` 固定节点暂不可用时自动降级并提示，`Fallback` 节点失效自动解锁时同步清理残留记录，触发延迟测试保持固定状态）；已固定分组在顶部 Tab 栏以大头钉图标标注、在策略组快选菜单中展示已固定摘要，并在分组栏正下方吸顶展示液态玻璃固定状态条与一键「恢复自动」按钮（通过内核 `clearSelector` 接口清除固定并断开既有连接）；右上角菜单同时提供「隐藏自动策略组」过滤开关。
- **离线直连延迟测试**：离线状态下可对当前策略组发起临时直连 `URLTest` 测速（单节点超时 5 秒、最大并发 8，自动同步系统 DNS，测完立即释放临时代理实例，不改动运行中的内核全局状态），并汇总子分组的最小有效延迟。
- **搜索、筛选与节点管理**：顶栏集成可折叠节点搜索框（按节点名或协议关键词匹配）、一键「定位当前节点」、可随时点击取消的延迟测速（完成后汇总可用 / 超时节点数），以及统一风格的 Layer 3 锚点液态玻璃右上角菜单与策略组快选菜单（策略组数量 >= 4 时显示）；支持隐藏超时节点、1-3 列网格排版切换与排序方式调节，原地无闪烁刷新保留浏览位置；长按节点卡片可查看完整名称、类型与延迟详情，并支持复制节点名或直接发起单节点解锁测试。

### 3. 流媒体与 AI 平台解锁测试

- **内置 9 项主流平台检测**：在 Go 内核层实现并发探测（最大并发 4、单平台超时 15 秒）并实时逐条回传结果，涵盖 **Netflix**（区分完整解锁与仅限自制剧）、**YouTube Premium**、**Disney+**（含即将上线状态）、**ChatGPT**、**Gemini**、**Claude**、**TikTok**、**Spotify** 与 **哔哩哔哩港澳台**，自动解析解锁地区代码与国旗标识。
- **多入口直达与灵活目标选择**：可从首页「解锁测试」卡片、代理页右上角菜单或长按节点详情弹窗打开；支持按「当前出口」（跟随当前规则 / 全局 / 直连模式，并同步展示当前运行模式与当前落地节点名称）测试，或在底部弹窗中搜索并指定任意策略组 / 节点直接探测。
- **实时统计与单平台重测**：顶部概览卡片实时统计「已解锁 / 受限 / 未解锁」数量与检测进度条，支持随时停止全部测试，也支持对单个平台单独重新测试而保留其余平台结果。

### 4. 实时连接监控、分流规则热启停与网络诊断

- **实时连接监控**：支持 1.5 秒自动轮询与暂停 / 继续刷新，顶部汇总活跃连接数、内核内存占用与累计上下行；支持按关键字搜索、按「全部 / 代理 / 直连 / TCP / UDP」筛选以及按「最新 / 流量大优先」排序；每条连接展示目标域名或地址、来源应用、命中规则、代理链与流量时长，支持单条或一键关闭全部连接；点击连接详情支持复制域名或一键带入当前域名跳转至内置 DNS 查询诊断。
- **分流规则查看与运行时单条启停**：实时读取当前生效的全部 mihomo 规则列表，支持按类型 / 内容 / 策略组搜索与「全部 / 已命中 / 已禁用」筛选，展示命中次数与规则集条目数，并支持在运行中免重载动态禁用或恢复单条规则。
- **内置 DNS 查询诊断与缓存清理**：设置页新增「网络诊断与缓存」分组，支持通过内核当前 DNS 引擎直接查询域名的 `A / AAAA / CNAME / HTTPS / TXT / MX` 记录（展示响应状态码、耗时与 TTL，支持点击复制解析记录），并提供一键「清理 FakeIP 缓存」与「清理 DNS 缓存」。

### 5. 配置、文件、外部资源与日志诊断

- **配置管理与多方式导入**：配置页顶栏「+」新建入口与卡片「⋯」操作统一升级为就近弹出的锚点液态玻璃悬浮菜单，支持文件、URL、二维码扫码（带 800 ms 防连点节流）、**剪贴板快捷导入**（支持 `http://`、`https://` 以及 `clash://`、`clashmeta://`、`mihomo://` 导入链接解析）与外部提供方导入；支持复制订阅链接、单配置与全部配置更新状态追踪、流量与到期预警高亮，以及删除配置 / 文件 / 日志统一二次确认。
- **文件浏览与外部资源（Providers）**：文件页顶部提供可点击路径面包屑便于多级目录跳转，自动清洗 SAF 导入文件名中的特殊字符；外部资源页支持并发「全部更新」，并在单条或批量更新失败时保留失败原因与汇总提示。
- **日志捕捉与崩溃诊断**：实时日志捕捉与查看页支持关键字搜索、日志级别（Debug / Info / Warning / Error）多选过滤、暂停 / 继续刷新、紧凑 / 舒适行距切换、滑离顶部后悬浮「回到最新」胶囊以及长按复制；历史日志按录制时间倒序排列并展示文件大小；应用崩溃页支持按块惰性渲染长日志、一键复制、分享崩溃日志与重启应用；日志录制、导出、复制及崩溃日志分享均自动对订阅链接凭据与私钥等敏感信息脱敏。
- **分应用代理、覆写与设置优化**：分应用列表将应用元数据与图标懒加载解耦以提升滚动与排序响应，支持「隐藏系统应用」过滤与剪贴板导入 / 导出应用包名；覆写设置按代理端口、网络与运行、外部控制、DNS 基础 / 服务器 / 过滤 6 组归类，新增 0-65535 端口校验、外部控制密钥脱敏展示与 400 ms 防抖自动保存；Meta 特性页支持 Age 私钥默认脱敏、后台异步密钥校验、**GeoIP / GeoSite / MMDB / ASN 数据库本地大小与更新时间展示**、**在线一键更新全部或单个 Geo 数据库**（运行中优先走内核代理、未运行时自动直连下载）、带进度提示的原子化本地 GeoX 导入，以及仅重置 Meta 特性字段（不误删普通覆写设置）的安全重置确认；开启「隐藏应用图标」前强制弹窗确认并明示拨号恢复代码（`*#*#252746382#*#*`），「关于」弹窗支持点击版本号一键复制。

### 6. 应用内检查更新（GitHub Releases + SHA-256）

- **手动与静默双模式**：支持在「设置 -> 检查更新」手动检查，也支持在「设置 -> 应用 -> 自动检查更新」开启每日一次静默检查（默认开启；若冷启动时因未开代理检查失败，将在本次启动服务后自动补查一次）。
- **透明更新提示**：发现新版本后弹窗展示版本号、安装包体积与更新日志，支持「立即更新 / 稍后再说 / 忽略此版本」。
- **安全下载与校验**：
  - 清单拉取与 APK 下载均强制使用 HTTPS（并阻止重定向降级为 HTTP）。
  - 下载界面展示实时进度条与取消按钮，完成后强制校验 64 位 SHA-256 指纹。
  - 自动复用本地缓存中已校验通过的同名 APK，避免前往系统设置开启安装权限返回后重复消耗流量。
  - 校验通过后通过 `FileProvider` 安全拉起系统安装器（Android 8.0+ 自动引导开启「允许安装未知应用」权限）。
- **默认更新清单地址**：`https://github.com/wangbo-96/ClashMetaLiquidForAndroid/releases/latest/download/update.json`

### 7. 完整继承上游能力

完整保留上游 ClashMetaForAndroid 的内核与功能，包括 mihomo 多协议支持、TUN 模式、规则与配置覆写（Override）、Meta 特性、外部资源（Providers）、URL 配置二维码分享、系统快捷方式与外部 Intent 自动化控制等。

---

## 安装与运行要求

- **系统要求**：Android 7.0+（API 24，最低要求）
- **应用包名**：
  - `meta` 渠道包：`com.github.wangbo96.clash.meta`
  - `alpha` 渠道包：`com.github.wangbo96.clash.alpha`
  - 与上游官方包名（`com.github.metacubex.clash.meta`）独立隔离，可并存安装、互不覆盖。
- **架构支持**：本仓库正式 Release 默认发布 `arm64-v8a` 单架构 APK；源码同时支持编译 `armeabi-v7a`、`x86`、`x86_64`。
- **下载地址**：前往 [GitHub Releases](https://github.com/wangbo-96/ClashMetaLiquidForAndroid/releases) 下载最新 `cmfa-*-arm64-v8a-release.apk`。

---

## 本地编译

### 环境准备

- **JDK 21**（项目 `compileOptions` 要求 Java 21，请通过本机 `JAVA_HOME` 环境变量配置）
- **Android SDK**（`compileSdk` / `targetSdk = 35`）、**Android NDK**（`29.0.14206865`）与 **CMake**
- **Golang**（推荐 Go 1.26，与工作流及内核编译要求保持一致）

### 编译步骤

1. 初始化子模块：

   ```bash
   git submodule update --init --recursive
   ```

2. 在项目根目录创建 `local.properties` 并配置 Android SDK 路径：

   ```properties
   sdk.dir=/path/to/android-sdk
   ```

   （可选）如需自定义应用包名或移除渠道后缀，可在 `local.properties` 中追加：

   ```properties
   # 自定义基础包名，未设置时默认为 com.github.wangbo96.clash
   custom.application.id=com.example.clash
   # 移除 .meta / .alpha 包名与版本后缀
   remove.suffix=true
   ```

3. 在项目根目录创建 `signing.properties` 配置发布签名：

   ```properties
   # 签名文件名（相对项目根目录，可选；未填时默认读取 release.keystore）
   keystore.file=my-release.jks
   keystore.password=<keystore password>
   key.alias=<key alias>
   key.password=<key password>
   ```

4. 执行编译：

   推荐仅编译 `arm64-v8a` 单架构 Release 包（通过 `-PtargetAbi` 跳过多余 ABI 与 universal 包，大幅缩短 Go 内核与 CMake 编译时间）：

   ```bash
   # Linux / macOS
   ./gradlew app:assembleMetaRelease -PtargetAbi=arm64-v8a
   ```

   ```powershell
   # Windows PowerShell
   .\gradlew.bat app:assembleMetaRelease -PtargetAbi=arm64-v8a
   ```

   - 若本地 `app/src/main/assets/` 已具备 Geo 数据文件，可追加 `-x downloadGeoFiles` 跳过重新下载。
   - 如需编译多个架构，可用逗号分隔传入（例如 `-PtargetAbi=arm64-v8a,armeabi-v7a`）；省略 `-PtargetAbi` 则按默认配置编译全部 4 种架构及 universal 包。

---

## 本地一键发版（Windows PowerShell）

项目内置 [`scripts/publish-release.ps1`](scripts/publish-release.ps1)，用于完成 `arm64-v8a` 单架构打包、生成应用内自更新清单 `update.json`，并自动发布到 GitHub Releases：

```powershell
# 编译 arm64-v8a Release APK、生成 update.json 并发布到 GitHub Releases
.\scripts\publish-release.ps1 -ReleaseNotes "- 优化首页展示与离线测速"

# 从文件读取更新说明
.\scripts\publish-release.ps1 -NotesFile .\changelog.txt
```

主要能力与常用参数：

- **自动校验签名**：发版前检查 `signing.properties` 与签名文件，防止误发 debug 签名包导致无法覆盖升级。
- **自动适配环境**：自动查找本地 JDK 21 与 Go，并读取环境变量或 Windows 系统代理传递给 Gradle。
- **产物与清单输出**：将 APK 与无 BOM 的 `update.json` 整理到 `release-dist/v<版本号>/`（该目录已在 `.gitignore` 中忽略）。
- **自动上传 Release**：按 `-Token` 参数 -> 环境变量 `GITHUB_TOKEN` -> 项目根目录 `github-token.txt`（已加入 `.gitignore`）顺序读取 Token（需具备仓库 `Contents: Read and write` 权限）。若未提供 Token，则保留本地产物供手动拖入 GitHub Releases 页面上传。
- **可选开关**：
  - `-SkipBuild`：跳过编译，复用已生成的 `arm64-v8a` Release APK（自动校验文件名与当前版本号一致，防止误发旧版本产物）。
  - `-SkipGeoDownload`：编译时跳过 `downloadGeoFiles` 任务。
  - `-Draft`：将 GitHub Release 发布为草稿。
  - `-Repo <owner/repo>`：覆盖目标发布仓库（默认 `wangbo-96/ClashMetaLiquidForAndroid`）。

生成的 `update.json` 结构示例：

```json
{
  "versionCode": 211038,
  "versionName": "2.11.38",
  "releaseNotes": "- 更新说明",
  "apkName": "cmfa-2.11.38-meta-arm64-v8a-release.apk",
  "apkUrl": "https://github.com/wangbo-96/ClashMetaLiquidForAndroid/releases/download/v2.11.38/cmfa-2.11.38-meta-arm64-v8a-release.apk",
  "apkSize": 25165824,
  "sha256": "<64-char lowercase sha256 hex>"
}
```

---

## 自动化控制（Intent 与 URL Scheme）

以下示例中默认 `meta` 渠道包名为 `com.github.wangbo96.clash.meta`；若使用 `alpha` 渠道或自定义了 `custom.application.id`，请将 Action 前缀替换为实际 `${applicationId}`。

- **切换 Clash 服务状态**
  - 目标 Activity：`com.github.kr328.clash.ExternalControlActivity`
  - Action：`com.github.wangbo96.clash.meta.action.TOGGLE_CLASH`
- **启动 Clash 服务**
  - 目标 Activity：`com.github.kr328.clash.ExternalControlActivity`
  - Action：`com.github.wangbo96.clash.meta.action.START_CLASH`
- **停止 Clash 服务**
  - 目标 Activity：`com.github.kr328.clash.ExternalControlActivity`
  - Action：`com.github.wangbo96.clash.meta.action.STOP_CLASH`
- **通过 URL Scheme 导入配置**
  - `clash://install-config?url=<encoded URI>` 或 `clashmeta://install-config?url=<encoded URI>`
  - 支持可选查询参数：`name`（配置名称）、`type`（`url` 或 `file`，默认 `url`）、`update-interval`（自动更新间隔，单位分钟，大于 0 时最小为 15）。

---

## 上游与许可证

- 内核基于 [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo)（`android-real` 分支，整合主干与 Android 补丁）。
- Android 客户端基于 [MetaCubeX/ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) 与 [Kr328/ClashForAndroid](https://github.com/Kr328/ClashForAndroid) 二次开发。
- 本项目遵循 **GNU General Public License v3.0 (GPL-3.0)** 开源协议，详见 [LICENSE](LICENSE)、[NOTICE](NOTICE) 与 [PRIVACY_POLICY.md](PRIVACY_POLICY.md)。
