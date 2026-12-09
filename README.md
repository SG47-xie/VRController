# VRControllerV2 — 三应用播控系统（重构版）

基于旧项目 `VRControllerAPK_WebSocket` 的需求逆向文档完全重新架构、重写。

## 文档导航

| 文档 | 内容 | 什么时候看 |
| --- | --- | --- |
| **本文** | 架构设计、模块职责、实现细节、构建与部署 | 要改代码、要排查问题 |
| [`docs/需求说明.md`](docs/需求说明.md) | 需求基线、接口契约、实现状态、未实现清单 | 要确认"这个功能做了没有"、要交接、要验收 |

两者分工：README 讲**怎么实现的**，需求说明讲**要做什么、做到什么程度**。有冲突时以需求说明为准。

## 一、与旧项目的本质区别

| 维度 | 旧项目 | V2 |
| --- | --- | --- |
| 主应用 UI | Unity 渲染，一级/二级分类目录 | Kotlin + 传统 View + Material，按旧版 Unity UI 还原「左侧分类栏 + 右侧分组课件网格」 |
| 代码复用 | 三份 `HttpUtil`/`Util`/`GsonMessage` 复制粘贴 | 单一 `:common` 模块，AIDL 契约统一 |
| 跨进程通信 | BroadcastReceiver + 组件名硬编码 | AIDL，类型安全、支持死亡代理 |
| 厂商耦合 | 直接散落调用 Pico ToBService | `DeviceController` 接口隔离，`PicoDeviceController` 单一实现 |
| 凭据安全 | accessKey/Secret 硬编码且打日志 | 从 `server_config.json` 读取，默认空，不打日志 |
| 推流 | Pedro RtspClient + 手动 MediaCodec | 同款 Pedro RtspClient + ToBService 屏幕采集，容错更严谨 |
| 构建 | 缺 gradlew/jar，签名路径硬编码 | wrapper 完整，无硬编码签名 |
| 空壳代码 | `com.sg.websocket` 服务 MsgType 1/4/5/6 全空 | 无空壳；消息统一分派 + 回调上报 |

## 二、模块结构

```
VRControllerV2/
├── common/          Android Library — 共享层
│   ├── libs/        tobservicelib-classes.jar（从旧项目 aar 提取）
│   ├── aidl/        IWebSocketService / IStreamService / 回调接口
│   ├── model/       全部字段 nullable 的数据模型
│   ├── net/         ApiClient（OkHttp + 签名，凭据外置）/ ResourceManager（课件下载安装）
│   ├── config/      AppConfig（server_config.json）
│   ├── device/      DeviceController 抽象 + PicoDeviceController 实现
│   └── util/        L（日志）/ SignUtil（双层 MD5）/ ResourcePaths（图标与临时文件路径）
├── app/             主应用 com.sg.v2.main
│   ├── MainActivity  横屏播控台：两级分类、登录、设备状态、自动推流
│   ├── HeadingAdapter      左侧一级分类单选高亮
│   ├── GroupCourseAdapter  右侧二级分组标题 + 课程网格（SpanSizeLookup）
│   ├── CourseGridDecoration 课件网格留白（按列均摊，保证列宽一致）
│   ├── CourseAdapter       平铺课程卡片（保留备用）
│   └── ServiceConnector    绑定两个后台服务的 AIDL 客户端
├── wsservice/       WebSocket 后台服务 com.sg.v2.wsservice（Kotlin）
│   └── WsForegroundService  长连接、心跳、重连、Token、电量上报、AIDL 暴露
└── streamservice/   推流后台服务 com.sg.v2.streamservice
    ├── libs/        rtsp-release.aar + common-release.aar（从旧项目复制）
    ├── StreamForegroundService.java
    │                  MediaCodec H264 + Pedro RtspClient + ToBService 屏幕采集
    └── AudioEncoder.java
                       ToBService PCM -> MediaCodec OPUS -> RtspClient.sendAudio()
```

### Pico ToBService 实现说明

`PicoDeviceController` 已从旧项目 `PicoService.java` 逐方法迁移，全部基于 ToBService aar 中javap 验证过的真实签名：

- 设备信息：`pbsStateGetDeviceInfo`（SN / 电量 / 型号 / IP / WiFi / 充电状态 / PUI 版本），SN 本地缓存避免频繁跨进程调用
- 设备控制：`pbsScreenOn/Off`、`pbsControlSetDeviceAction`（重启/关机）、`pbsPropertySetScreenOffDelay/SleepDelay`（永不休眠）
- 应用管理：`pbsControlAPPManger`（静默安装/卸载）、`pbsKillAppsByPidOrPackageName`、`pbsKillBackgroundAppsWithWhiteList`、`pbsStartActivity`、`pbsAppKeepAlive`（不含设为 home / 开机自启，见「仍需接入」说明）
- 屏幕/音频采集：`pbsStartRecordScreenBySurface/StopRecordScreenBySurface`、`pbsStartRecordAudio/StopRecordAudio`

所有调用都做了 null 安全与异常捕获，不再像旧代码那样到处 NPE。绑定失败时 `DeviceControllerFactory` 会降级为 `NoopDeviceController`，普通手机/模拟器上不会崩溃。

### 推流实现说明

`StreamForegroundService.java` 沿用旧项目 `ScreenRecordScreenService` 的形态：

- `RtspClient`（Pedro aar）+ `ConnectChecker` 回调
- `MediaCodec` H264 Surface 输入，`INFO_OUTPUT_FORMAT_CHANGED` 时下发 SPS/PPS
- Pico 通过 `pbsStartRecordScreenBySurface` 把头显画面写进编码 Surface
- **开启时机**：WebSocket 连接成功后由 `MainActivity.ensureStreamStarted()` 自动调用 `start(1)`，无需手动点击；该方法通过 `IStreamService.getState()` 幂等判断，WS 重连或推流服务晚于 WS 绑定时（`onStreamServiceReady`）都不会重复 start
- 两种模式均为 1920×1080：`pbsStartRecordScreenBySurface` 对尺寸敏感，实测 640×360 时编码器收不到任何帧（帧数恒为 0），故 mode 0 仅降低码率、不降分辨率
- **音频链路**（参考旧项目 `screenrecord/AudioEncoder.java`）：`pbsStartRecordAudio(PCM_16BIT/MONO/48kHz)` 回调 → `AudioEncoder` 用 `MediaCodec(MIMETYPE_AUDIO_OPUS, 96kbps)` 编码 → `RtspClient.sendAudio()`；按实际 PCM 字节数计算时间戳，释放时先停采集再停编码线程
- 相对旧代码修正了三处：编码线程用超时 poll + 哨兵唤醒（旧版 `stopEncoding()` join 会卡死）、队列满改丢弃而非 `put()` 阻塞 ToB 的 Binder 回调、重连先 `release()` 再 `init()` 避免 MediaCodec 泄漏
- 连接代次（generation）丢弃旧连接回调 + 退避重连（1/2/4/8/16/30s，最多 8 次）+ 统一资源释放

### 课件下载与安装说明

参考旧项目 `FileDownloadUtil` / `AppInstaller`，但改为 OkHttp 自行实现，去掉第三方下载器无限重试的问题：

- 服务端资源列表 `VR/VR_Device_Resources_GetList` 中 `PullStatus=0` 的条目会自动进入下载队列（同一资源不会重复下载）。
- **图片安全替换**：先下载到同目录 `.download-` 临时文件；下载完整成功后，把旧图改名为 `.backup-` 备份，再把新图改名为正式图标，最后删除备份。任何一步失败都会回滚旧图，并删除临时文件——下载失败时主应用继续使用本地已有图片，不会出现图标丢失或空白。
- **APK 安装**：下载到临时文件并校验 ZIP 头后，通过 `DeviceController.installApp()`（Pico ToBService 静默安装）安装；安装成功延迟 30 秒删除 APK，再调用 `VR/VR_Resource_Grant` 通知服务端并刷新课程列表，对应旧代码 `AppInstaller.scheduleFileDeletion()` + `resFileInstallResult()`。
- 启动课件前检查包是否已安装；启动后调用 `VR/VR_Verification` 上报验证。
- 图片/APK 的本地命名规则与旧项目一致：`/sdcard/SGDownloader/资源名.png`；扩展名从 URL 路径提取，失败降级为 png。

### UI 参考说明

主界面按旧版 Unity 项目 `VRController_WebScoket_Unity_UI/Assets/Scenes/Pico_AppCurvedUI.unity` 还原（Canvas 1200×600）：

- 左侧 282/1200 ≈ 23%：`leftBg` → 标题（28sp）+ 一级分类竖排（`FirstLevelHeading` 210×40 / 22sp 白字 + `selectImg` 选中指示）+ 用户信息 + 退出/登录 + 版本号
  - 与旧版差异：**已移除「开始推流」「系统设置」两个按钮**。推流改为 WebSocket 连接成功后自动开启（旧版逻辑）；「系统设置」面板里的**重启 / 关机**改为左侧底部独立按钮（点击弹二次确认，不可逆操作防误触），亮屏 / 灭屏仍由服务端 MsgType=3 下发。
- 右侧 918/1200 ≈ 77%：`rightBg` → 二级分组标题（`SecondaryHeading` 22sp 白字）+ 课件卡片网格（`itemBtn` 图片在上、名称在下）
  - 与旧版差异：**分组标题不再显示「N 个课件」**；卡片之间由 `CourseGridDecoration` 拉开留白（水平/行间 10dp、分组之间 18dp），卡片 112dp 高、封面顶部圆角由 `clipToOutline` 裁剪，名称支持两行，避免「平板型专项作业车VR培训」这类长标题被截断
- 下载提示：`tipBg` 全屏遮罩 + 进度条 + 资源名 + 百分比
- 登录面板：`loginBg` 600×300 居中，验证码为 **5 位数字或英文字母**（`Regex("^[A-Za-z0-9]{5}$")`，输入框用 `textVisiblePassword` + `digits` 限定字符、关闭输入法联想，旧版 `characterLimit = 5`）
- **用户模式 / 游客模式**：
  - 游客模式：启动后自动进入，无需任何输入，也没有「退出」动作
  - 用户模式：点「登录」输入 5 位验证码登录；退出后不保留会话，再次进入用户模式必须重新输入验证码
  - 按钮互斥：用户模式显示「退出登录」，游客模式显示「登录」，由 `MainActivity.applyUserMode()` 统一维护
  - 服务端 MsgType=5 的 `StatusID`（0=用户模式、1=游客模式，同旧版 `getUserStatus`）：**下发 0 时自动弹出验证码登录框**（不直接置为已登录，必须输入 5 位验证码才算登录）；下发 1 时关闭登录框、回到游客态并刷新资源。报文带 `DeviceSN` 时只处理本机的，避免多设备广播串扰
- 一级分类切换只刷新右侧分组，不重新请求网络；课程按 `PidCateName` / `CateName` 分组，与 `AppUIManager.CreateAppUI()` 一致

## 三、日志

三个进程（`main` / `wsservice` / `streamservice`）统一使用同一个 logcat tag **`picoSdk`**，模块名放在消息前缀里，一条命令即可抓全：

```bash
adb logcat -s picoSdk                          # 只看本应用
adb logcat -v time | grep picoSdk              # 带时间戳
adb logcat -s picoSdk | grep StreamService     # 只看推流
```

输出形如：

```
I picoSdk : [MainActivity] 收到服务端命令 MsgType=5(用户模式) 报文: {"MsgType":5,...}
I picoSdk : [WsService] 已转发给主进程: 用户模式
I picoSdk : [StreamService] 编码器输出统计: 帧=213 format变更=1 分辨率=22400B
```

模块前缀：`MainActivity` / `ServiceConnector` / `ResourceManager` / `PicoDevice` / `WsService` / `WsClient` / `StreamService` / `StreamAudioEncoder` / `AppConfig`。

**服务端命令全量留痕**：`WsForegroundService.handleMessage` 和 `MainActivity.onMessage` 都会打印 `MsgType` 数字 + 中文名 + 截断后的原始报文（`L.brief()` 保留前 600 字符并标注总长度，避免 logcat 单条 4KB 上限把关键字段截掉）。`MsgType` 六种类型（资源下发 / 资源控制 / 设备控制 / 用户信息 / 用户模式 / 强制退出）都有对应分支日志，未识别的类型打 `warn`。


## 三、构建

**环境要求：JDK 11 或以上**（RTSP aar 由 Kotlin 1.8 / Java 11 字节码编译，JDK 1.8 无法读取）。

本机可用 JDK 11：`D:\Program Files\Unity Hub\Editor\2022.3.44f1c1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK`

```bash
# Git Bash 示例
JAVA_HOME="/d/Program Files/Unity Hub/Editor/2022.3.44f1c1/Editor/Data/PlaybackEngines/AndroidPlayer/OpenJDK" \
PATH="$JAVA_HOME/bin:$PATH" \
./gradlew assembleDebug
```

技术栈：AGP 4.0.1 + Gradle 6.1.1 + Kotlin 1.4.10 + compileSdk 29。

产物（**已验证 BUILD SUCCESSFUL**）：

- `app/build/outputs/apk/debug/app-debug.apk`（5.2 MB）
- `wsservice/build/outputs/apk/debug/wsservice-debug.apk`（2.5 MB）
- `streamservice/build/outputs/apk/debug/streamservice-debug.apk`（2.5 MB）

已从 DEX 验证：app 含 `ToBServiceHelper` / `pbsStartRecordScreenBySurface`，streamservice 含 `RtspClient` / `pbsStartRecordScreenBySurface`。

## 四、安装与运行

1. 三个 APK 全部安装（主应用通过 AIDL 绑定另外两个服务，缺一不可）。
2. 首次启动生成 `/sdcard/SGDownloader/server_config.json`，按实际环境修改：

```json
{
  "httpUrl": "http://192.168.1.174:7232/",
  "webSocketUrl": "ws://192.168.1.174:7232/ws_device?AccessToken=",
  "videoUrl": "rtsp://192.168.1.174:8554/",
  "titleName": "VR教学播控系统",
  "accessKey": "",
  "accessSecret": ""
}
```

3. `accessKey`/`accessSecret` 留空时不发送签名头；服务端需要签名时填入。
4. Pico 设备需安装 ToBService 服务（固件自带），否则绑定失败会降级为空实现，设备控制无效果但 App 不崩。

## 五、仍需接入（按优先级）

完整清单见 [`docs/需求说明.md`](docs/需求说明.md) 第九章。当前两项：

1. **MsgType=3 Cmd 1–4 未接线**（高）：服务端下发亮屏/灭屏/关机/重启时设备无反应。
   `DeviceController.screenOn/screenOff/reboot/shutdown` 已实现，只需在
   `MainActivity.handleDeviceControlMessage` 里补调用。
2. **MsgType=2 资源控制未实现**（中）：服务端无法远程启动/关闭/卸载指定课件。

已完成：

- ~~课件下载/安装：已实现，见「课件下载与安装说明」。~~
- ~~推流音频链路：已实现，见「推流实现说明」。~~
- ~~启动课件前写会话交接文件 `SG_LocalDate.Json`：已实现，见需求说明 6.5。~~
- ~~开机自启 / 设为 home：按需求不在代码中设置，由 Pico 系统设置手动配置。~~

## 六、已知取舍

- 推流服务用 Java 实现，因为 RTSP aar 是 Kotlin 1.8 编译的，Kotlin 1.4 编译器读不了它的元数据；Java 调用不受影响，代码形态也更贴近旧项目。
- common 模块不能直接依赖本地 aar（AGP 4.0.1 限制），所以把 `tobservicelib-release.aar` 里的 `classes.jar` 提取出来作为 jar 依赖，功能等价且能正确传递。
- 服务声明为 `exported="true"` 是为了让主应用跨进程绑定；上线时应加签名级 permission 限制。
- 开机自启 / 设为 home 不在代码中实现，也不注册 `BOOT_COMPLETED`  receiver；部署时在 Pico 系统设置里把主应用设为默认启动应用。代码中已移除 `setCurrentAppAsHome()` 及相关 AIDL 调用。
- 主应用仍是 Kotlin；换 JDK 17 后可升 AGP 7+ / Compose。
