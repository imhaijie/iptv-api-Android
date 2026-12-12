# IPTV-API for Android

[Guovin/iptv-api](https://github.com/Guovin/iptv-api) 的 Android 版本，基于上游 3.1.0 移植。应用在手机或 Android 电视上完成订阅获取、频道匹配、测速和结果生成，并通过 HTTP 服务把直播源提供给播放器。

纯 Kotlin 实现，不含原生库，同一个 APK 可以安装到 armeabi-v7a、arm64-v8a、x86 和 x86_64 设备，系统要求 Android 5.0（API 21）及以上。

## 功能

- 更新流程与上游一致：获取订阅源和本地数据，按别名表匹配频道，测速后排序去重，生成 txt 和 m3u 结果。
- 分流结果：默认、IPv4、IPv6、HLS 四类，每类都有 txt 和 m3u 两种格式。
- 4K 专区：每轮更新结束后，把分辨率不低于 3840x2160 的有效接口归入结果中的“4K专区”分组。
- 定时更新：按间隔或指定时间点自动更新，也可以在应用中立即更新、暂停、继续或停止，通知栏显示进度。
- 界面：首页、频道、数据源、设置、日志五个页面，分别适配手机和电视屏幕，按钮支持遥控器焦点操作。
- HTTP 服务：本机或局域网访问结果、日志、状态接口和实时进度页面。
- HLS 中继：HLS 结果中的地址指向应用的 `/hls_proxy/` 接口，由应用转发播放列表和切片，只服务结果列表中的频道。
- IPv6：可以设置 IPv6 支持判断方式和 DNS 解析偏好。
- OSS 上传：每轮更新结束后，可以把结果上传到阿里云 OSS。

## 使用

### 基本步骤

1. 安装 APK 并打开应用。
2. 在「数据源」页填写订阅地址（`subscribe.txt`），按需修改 `config.ini`、`alias.txt` 等文件。这些文件的格式与上游相同，保存后在下次更新时生效。
3. 在首页点击「立即更新」，等待完成。
4. 在播放器中使用下面「订阅地址」一节的地址。

### 订阅地址

HTTP 服务的默认端口是 `8080`，可以在 `config.ini` 中通过 `service_port` 修改。

| 场景 | 地址 |
| --- | --- |
| 设备上的播放器 | `http://127.0.0.1:8080/txt`、`http://127.0.0.1:8080/m3u` |
| 局域网内的其他设备 | 先在「设置」中开启「允许局域网访问结果服务」，再使用 `http://设备IP:8080/m3u` |

局域网访问默认关闭。关闭时服务只监听 127.0.0.1，其他设备无法访问。

### HTTP 接口

| 路径 | 说明 |
| --- | --- |
| `/`、`/txt`、`/m3u` | 默认结果 |
| `/content` | 默认结果，在浏览器中直接显示内容 |
| `/ipv4`、`/ipv6`、`/hls` | 分流结果，可以加 `/txt` 或 `/m3u` 后缀，例如 `/ipv4/txt` |
| `/epg/epg.xml`、`/epg/epg.gz` | 节目单 |
| `/log/result`、`/log/speed-test`、`/log/statistic`、`/log/unmatch` | 日志，加 `?format=json` 时返回 JSON Lines |
| `/logo/<名称>` | 频道图标 |
| `/hls_proxy/<id>.m3u8` | HLS 中继 |
| `/dashboard` | 实时进度页面 |
| `/api/status` | 当前状态的 JSON |
| `/api/run-state` | 最近一轮更新的状态 |
| `/api/run/<操作>` | 用 POST 请求启动、暂停、继续或停止更新，只允许在本机调用 |

`<操作>` 可选 `start`、`pause`、`resume`、`stop`。

### 设置

「设置」页中的 Android 选项：

| 选项 | 说明 |
| --- | --- |
| IPv6 支持判断 | 自动、强制开启或强制关闭 |
| DNS 解析偏好 | 跟随系统、IPv6 优先或仅 IPv4 |
| 允许局域网访问结果服务 | 开启后，同一局域网内的设备可以订阅结果 |
| 测速时保持唤醒 | 测速期间防止设备休眠 |
| 开机自动启动服务 | 设备开机后自动启动更新服务 |
| 服务常驻后台 | 更新结束后保持服务运行 |
| 指定网络 | 自动选择，或指定以太网、Wi-Fi、移动网络 |

`config.ini` 中的其余选项也可以在「设置」页修改。

### OSS 上传

在「数据源」页打开 `oss.ini`，填写下面的内容，并把 `enabled` 设为 `1`：

```ini
[oss]
enabled = 1
access_key_id = <AccessKey ID>
access_key_secret = <AccessKey Secret>
bucket = <Bucket 名称>
endpoint = oss-cn-shenzhen.aliyuncs.com
prefix = iptv
object_name = result
acl = none
```

每轮更新结束并生成结果后，应用会上传 `result.txt` 和 `result.m3u`，对象路径是 `<prefix>/<object_name>.txt` 和 `<prefix>/<object_name>.m3u`。

- 上传失败只会写入日志（`oss.*` 事件），不影响更新结果。
- 密钥不会写入日志。
- `acl = none` 时，对象沿用 Bucket 的访问权限；`acl = public-read` 时，对象设为公开可读。

## 构建

需要 JDK 17 或更高版本，以及 Android SDK Platform 34。

```bash
# Windows 下把 ./gradlew 换成 .\gradlew.bat
./gradlew :app:testDebugUnitTest   # 运行测试
./gradlew :app:assembleDebug       # 生成 APK
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

- 依赖优先从阿里云镜像下载。
- 测试基于 JUnit、Robolectric 和 MockWebServer，不需要连接设备。
- Release 构建没有配置签名。

## 目录结构

```
app/src/main/java/com/iptvapi/core     更新引擎，不依赖 Android 界面
app/src/main/java/com/iptvapi/android   界面、前台服务、HTTP 服务
app/src/main/assets                     默认配置、语言包、IP 归属地库
app/src/test                            单元测试和应用级测试
```

应用内置的默认配置在 `app/src/main/assets/config/`。修改其中的文件并重新打包，可以更改应用的默认配置。

## 与上游的差异

- 不依赖 ffmpeg、ffprobe 和 nginx。分辨率、帧率等信息通过解析流数据获得，推流由 HLS 中继代替。
- 配置文件的格式与上游相同。

## 已知限制

- 不支持 RTMP 和 RTSP 地址的测速，没有截图功能。
- 是否支持 IPv6 根据设备当前的网络判断，不做远程探测。
- 每个地址的测速采样时间最长为 2 秒，与上游一致。2 秒内没有数据的地址会被判为不可用。
- 以下功能已经实现，但还没有在真实设备上验证：Android TV、x86 设备、局域网访问、开机自启、暂停、继续和停止，以及使用真实密钥成功上传 OSS。

## 许可

本项目沿用上游的 [GNU Affero General Public License v3.0](LICENSE)。移植所依据的上游代码和配置文件，版权归上游作者所有。
