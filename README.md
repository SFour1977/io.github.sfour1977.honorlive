# 荣耀锁屏实况窗（HonorLockLiveWindow）

面向荣耀 MagicOS 的 LSPosed 模块：在系统原生锁屏岛胶囊的基础上，提供完整的锁屏实况胶囊与可展开卡片体验，并把高德 / 百度地图的实时导航画面直接嵌入锁屏。

- 当前版本：`v1.7.4-rust`（VersionCode 246）
- 包名：`io.github.sfour1977.honorlive`（源码命名空间保持 `com.doubao.honorlive`）
- 系统要求：MagicOS 11（Android 17 基线），minSdk 34 / targetSdk 35 / compileSdk 36
- 作用域：`com.android.systemui`、`com.hihonor.soundrecorder`、`com.hihonor.deskclock`、`com.hihonor.wallpapereditor`、`com.baidu.BaiduMap`、`com.autonavi.minimap`（安装后默认推荐全部勾选）

## 效果预览

| 锁屏导航（高德内嵌地图） | 免打扰 | 移动网络共享 |
| :---: | :---: | :---: |
| <img src="docs/preview/navigation.jpg" width="270" /> | <img src="docs/preview/dnd.jpg" width="270" /> | <img src="docs/preview/hotspot.jpg" width="270" /> |
| 锁屏直接展开实时地图，底部显示转向与“打开导航” | 情景模式与“允许打扰”开关，可直接关闭免打扰 | 实时共享速率、已连接设备数与快捷操作 |

## 功能

### 锁屏胶囊

- 通知聚合：锁屏通知收纳到底部液态玻璃胶囊，左右滑动切换，上拉展开原生通知栈；多应用聚合最多展示 5 枚图标，5 枚与 4 枚统一 58% 遮盖比例。
- 音乐卡片：黑胶封面旋转、播放进度与上一首 / 播放暂停 / 下一首控制；支持媒体胶囊底部音律流光（取歌曲封面主色，设置页可独立开关）；荣耀音乐锁屏模式下仍保留手电筒等实况胶囊。
- 原生媒体页记忆：在系统媒体播放页切到歌词封面页后，退出再点按胶囊或切换其它胶囊卡片时会保持上次页面，不再跳回专辑封面页。
- 手电筒：系统同款图标，支持亮度同步与 SOS 闪光；锁屏底部胶囊可直接开关。
- 录音计时：录音进行中显示实时声波与暂停状态。
- 个人热点、免打扰 / 情景模式：状态实时同步，展开可查看详情。
- 秒表 / 倒计时 / 时钟：锁屏独立胶囊与展开卡片，支持暂停、复位与分段计时。
- 防误触与密码键盘避让：展开卡片不遮挡快捷按钮与密码键盘；收起时保持与原生一致的收缩动画。
- 低功耗：熄屏 / AOD 自动停止主循环与时钟轮询、暂停音律流光采集、封面旋转与录音声波重绘；解锁态自动降低刷新频率；配置读取走变化签名缓存，避免 tick 反复磁盘 IO。
- 应用内更新：设置页可检查 GitHub Release 新版本并直接下载 APK。

### 锁屏卡片

- 点按胶囊展开沉浸卡片，支持音乐、导航、录音、手电筒、热点、免打扰、通知聚合、秒表 / 时钟等卡片。
- 导航卡片直接内嵌高德 / 百度地图实时画面，支持折叠摘要、路线信息与“打开导航”解锁跳转。
- 卡片圆角、描边与半透明磨砂材质对齐系统原生风格，无阴影与缺口。
- 外部实况通道：`Download/HonorLockLive/feed.json` 与广播入口 `PUSH / STOP`，支持 `nav / delivery / ride / flight / generic` 类型、自定义 TTL 与进度明细。

### 锁屏导航地图（OPPO 实况导航协议）

模块本身不绘制地图，而是借用高德 / 百度 App 内置的 OPPO ColorOS 锁屏实况导航能力：

1. SystemUI 宿主创建 `SurfaceControlViewHost` 并在锁屏卡片中放置 `SurfaceView`；
2. 通过 Messenger 向地图 App 的沉浸导航 Service 发送宿主 Token（消息 11 / 12 / 13 / 14）；
3. 地图 App 在自己的进程内渲染地图，回传 `SurfacePackage`（消息 21 / 23）；
4. 宿主调用 `SurfaceView.setChildSurfacePackage` 将实时地图显示在锁屏卡片中。

- 高德：`com.autonavi.minimap.immersenavi.AMapImmerseNaviService`，由 SystemUI 直接绑定。
- 百度：`com.baidu.baidumaps.oem.mapshare.MapShareService` 受 OPPO 签名权限保护，改为在百度进程内通过 Xposed 桥接绕过校验并回传 Binder，再走同一套 Messenger 协议。
- 地图容器停靠屏外保活，避免点亮锁屏或展开卡片时重新首帧加载；`SurfaceView` 不可用 `INVISIBLE`（会触发 surfaceDestroyed 导致黑图）。

## Rust 核心（v1.7.0+）

`rustcore/` 是一个独立 Rust crate，编译为 `libhonorlive_core.so`（arm64-v8a），通过 JNI 接入三类高频纯逻辑：

- `nativeNavParse`：导航折叠胶囊文本解析（道路名、时间 / 距离 / ETA 拆词与去重）；
- `nativeLooksLikeNavTexts`：导航文本判定；
- `nativeReadActiveFeed`：外部实况 `feed.json` 扫描、解析、TTL 过滤与 800ms 缓存。

任何加载或调用失败都会静默回退到 Kotlin 实现，不影响功能；启动日志会输出 `rust: core available=... version=...`。

## 源码结构

```text
HonorLockLiveWindow/
├── app/src/main/java/com/doubao/honorlive/
│   ├── LockIslandHook.kt       # SystemUI Hook、胶囊与卡片状态机（核心）
│   ├── LiveWindow.kt           # 实况数据、卡片内容与导航地图视图
│   ├── ImmersiveNaviHost.kt    # 高德 / 百度内嵌导航宿主
│   ├── MediaFlowLight.kt       # 媒体胶囊音律流光与 Visualizer 音频驱动
│   ├── UpdateChecker.kt        # GitHub Release 更新检查与 APK 下载
│   ├── FlashlightSupport.kt    # 手电筒状态、亮度与 SOS 桥接
│   ├── RecorderSupport.kt      # 录音计时与实时声波状态
│   ├── HotspotSupport.kt       # 热点状态
│   ├── DndSupport.kt           # 免打扰 / 情景模式
│   ├── LiveFeedReceiver.kt     # 外部实况 PUSH / STOP 广播
│   ├── RustCore.kt             # Rust JNI 包装与兜底
│   ├── Config.kt               # stamp.txt 配置通道（变化签名缓存）
│   ├── MainActivity.kt         # Compose + MIUIX 设置页
│   └── UnlockLaunchActivity.kt # 解锁跳转透明页
├── app/src/main/jniLibs/arm64-v8a/libhonorlive_core.so
├── rustcore/                   # Rust 核心源码与独立单测
├── scripts/build-rust.sh       # 交叉编译并同步 .so
├── .github/workflows/build-release.yml
└── README.md
```

## 构建

环境要求：

- JDK 21
- Android SDK：`platforms;android-36`、`build-tools;36.0.0`
- Android NDK：`27.2.12479018`
- Rust 工具链（仅重新编译 Rust 核心时需要）：`rustup target add aarch64-linux-android`

```bash
export JAVA_HOME=<JDK 21>
export ANDROID_HOME=<Android SDK>
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"

# 可选：重新编译 Rust 核心（已提交预编译 .so，不运行则直接使用仓库内产物）
bash scripts/build-rust.sh

./gradlew :app:assembleRelease
```

- Rust 核心单测：`cd rustcore && cargo test --target aarch64-linux-android`（或主机侧 `cargo test` 验证纯逻辑）。
- `release` 默认关闭 R8 压缩（`isMinifyEnabled = false`），保证 Xposed / JNI 入口不被裁剪且低内存构建机可完成打包。
- 签名：仓库不包含任何 keystore。本地可用 `HONORLIVE_KEYSTORE_FILE / HONORLIVE_STORE_PASSWORD / HONORLIVE_KEY_ALIAS / HONORLIVE_KEY_PASSWORD` 指定正式签名；未提供时 `assembleRelease` 会回退为 debug 签名。

## 安装与使用

1. 安装 APK。
2. 在 LSPosed 中启用模块，作用域建议全部勾选「系统界面（`com.android.systemui`）」、「录音机（`com.hihonor.soundrecorder`）」、「时钟（`com.hihonor.deskclock`）」、「主题编辑（`com.hihonor.wallpapereditor`）」、「高德地图（`com.autonavi.minimap`）」和「百度地图（`com.baidu.BaiduMap`）」。
3. 重启 SystemUI 或软重启 framework（临时 root 环境建议执行 `su -c "kill -9 $(pidof system_server)"`，不要硬重启设备）。
4. 打开模块设置页，按需开启「启用锁屏岛」「锁屏沉浸导航」等开关，并确认授予所需权限。
5. 导航时锁屏底部出现胶囊，点按展开内嵌地图卡片，点击打开按钮跳转解锁并进入对应地图 App。

## 配置与外部实况通道

配置写入 `Download/HonorLockLive/stamp.txt`，每行一个字段（向后兼容旧 6 行格式）：

```text
enabled
hideOriginal
musicPriority
shortcuts
stamp
disableFingerprintAvoidance
liveWindowEnabled
bracketStyle
immersiveNaviEnabled
```

外部实况写入 `Download/HonorLockLive/feed.json`，也可通过广播推送：

```bash
adb shell am broadcast -a com.doubao.honorlive.action.PUSH --es json '{...}'
adb shell am broadcast -a com.doubao.honorlive.action.STOP
```

## 日志与排查

- 诊断日志：`Download/lockisland_probe.log`，设置页可将日志导出至 `Download/HonorLockLive`。
- 关键日志前缀：`rust:`（Rust 核心加载）、`live:`（卡片展开 / 收起 / 自动过期）、`live: geom`（卡片定位尺寸）、`live: card glass`（玻璃材质模式）。

## 已知限制与风险

- 本模块通过 Hook 荣耀系统界面实现锁屏定制，MagicOS 版本升级后 SystemUI 类名或布局变化可能导致功能失效。
- 高德 / 百度内嵌导航依赖地图 App 内置的 OPPO 实况导航协议，地图 App 更新后协议字段可能变化。
- 百度地图需要 Xposed 作用域，且不同版本类名可能不同。
- 项目仅供学习与个人研究使用，请在了解风险后自行决定是否安装。

## 更新记录

### v1.7.4-rust

- 移除聚合通知 4/5 枚应用图标的分隔描边，保留圆角裁剪与 58% 遮盖叠放，图标不再出现边框。
- 其余功能与 v1.7.3-rust 一致。

### v1.7.3-rust

- 锁屏时钟样式全分组适配：默认组保持原生；第 2 组（style_8 / style_11）展开/切换/收起直接避让落位；第 3 组 5/6/9/10 号（style_14 / style_15 / style_6 / style_2）打开实况卡切换 2/3 组宽体横排外观，小卡对小卡、大卡对大卡，收起完整恢复原生；4 号 style_12 保持竖排适配。
- 第 3 组时间叠层复用 keyguardengine BlurManager / HnMaterial 原生液态玻璃并采用 HGHT 窄高可变字体，日期/星期/农历与小组件逐帧跟随落位。
- 优化原生媒体页退场与卡片切换过渡：等待普通锁屏时钟布局稳定后单帧直接落位，消除展开、切换、收起过程中的缩放、位移、弹动和延迟缩小动画。
- 修复景深开启时普通实况小卡变暗；地图卡与普通卡分别使用合适的原生玻璃策略，景深/音乐锁屏切换时自动刷新玻璃材质。
- 提升底部胶囊稳定性：修复偶发胶囊消失、空框、无内容、无法点击，增加静态自愈复位与收起形变取消兜底。
- 聚合通知应用图标最多展示 5 枚，5 枚与 4 枚统一采用 58% 遮盖比例与 13.44dp 中心间距。
- 功耗与日志优化：诊断日志改为后台线程批量写盘并 4MB 轮转（保留上一份 .old）；相同日志 800ms 节流；日期跟随窗口限定打开/切换卡片后固定 3 秒停止；缓存时钟材质反射字段句柄，减少常驻 tick 开销。

### v1.7.2-rust

- 新增媒体胶囊底部音律流光：跟随歌曲封面主色自适应着色，设置页可独立开关。
- 新增设置页 GitHub Release 更新检查与 APK 下载。
- 原生媒体页支持歌词封面页状态记忆：退出重进或切换其它胶囊卡片时保持上次页面。
- 新增录音机、时钟（秒表 / 倒计时 / 时钟）与手电筒 SOS 实况胶囊，6 个 LSPosed 作用域默认推荐全部勾选。
- 修复地图卡片展开 / 收起与切入原生媒体页时胶囊错位、透明闪洞和地图消失问题，并完成多轮过渡动效优化。
- 功耗优化：熄屏 / AOD 停止 tick 与时钟轮询、暂停音律流光 Visualizer 采集、录音声波重绘；解锁态自动降频；配置读取加入变化签名缓存。
- 代码梳理与稳定性清理，更新 Rust 核心集成与发布流程说明。

### v1.7.1-rust

- 修复原生媒体播放页（音乐锁屏）下开启手电筒后底部不显示手电筒胶囊的问题。
- 保留 v1.7.0 Rust 核心与低功耗优化。

### v1.7.0-rust

- 新增 Rust 核心（arm64-v8a），接入导航折叠解析、导航文本识别与外部实况读取，失败自动回退 Kotlin。
- 补充 JNI 库传统打包配置，确保 SystemUI 进程内可加载 `.so`。

### v1.6.17

- 熄屏 / AOD 低功耗：降低 `tick` 与时钟刷新频率，跳过通知收集、卡片渲染、导航预加载与实况文件扫描；暂停黑胶封面旋转；销毁时取消发光动画。
- 优化卡片展开 / 收起动画与点击响应。

### v1.2.6

- 高德真实导航路线与转向、剩余距离、路名、车速同步。

## 致谢

- HonorLockIsland：<https://github.com/Yuxiximyxx/HonorLockIsland>（基础功能基座参考）
- 华为 Live View Kit 锁屏沉浸实况窗开发实践（设计参考）