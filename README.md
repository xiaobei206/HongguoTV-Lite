# 红果 TV Lite

专为 Android 5.0+ 电视设备准备的轻量接力接收端。首版仅包含：

- 与现有红果手机端兼容的自有 TCP/mDNS 接力协议：`_hongguotv._tcp.`。
- 按接力任务解析并播放剧集、集数和时间点；沿用 Next 的播放模型、流式解密和内存缓存。
- 播放画面比例可选自动/原始比例、9:16、16:9、4:3、1:1；选择保存在电视本机，方便修正竖屏短剧画面。
- Debug 调试中心：接力、播放、SDK、更新安装日志分别开关，可复制脱敏后的诊断报告。
- 自动检查 GitHub Latest Release；有新版本时提示下载，下载后校验 SHA-256，再交给 Android 系统安装器确认。

不包含内容首页、榜单、新剧、搜索、详情浏览、手机接力发送端或其他附加页面。只监听专有 TCP/mDNS 协议，不开启用于浏览器的 HTTP 接力端口。

## Android 兼容范围

- 最低系统：Android 5.0 / API 21
- ABI：`arm64-v8a`、`armeabi-v7a`、`x86_64`，并构建 Universal APK
- UI：原生 Android Views，避免将现代 Compose UI 依赖带入老设备
- 播放：沿用 Next 的 Media3 播放栈与自维护 OpenHongGuo SDK

满足最低 API 不代表每台电视都支持同样的解码格式或 TLS 证书链，M13 实机验收仍是发布前必要步骤。

## CI 构建

每次推送到 `main`、PR 或手动触发 GitHub Actions，都会：

1. 检出固定版本的 OpenHongGuo SDK；
2. 应用 `scripts/patch-openhongguo.py`，运行 SDK 单测并构建自维护 AAR；
3. 运行 Lite 接力协议单测、构建 Android APK；
4. 上传 Universal Debug APK 和 SHA-256 清单。

本地构建命令：

```bash
./gradlew testDebugUnitTest assembleDebug -PpatchedOpenhongguoAar=/path/to/openhongguo-release.aar
```

## 正式版与自动更新

自动更新读取本仓库的 GitHub Latest Release。每个正式 Release 必须附带：

- `hongguoTV-lite-vX.Y.Z-universal-release-signed.apk`
- `hongguoTV-lite-vX.Y.Z-RELEASE-SHA256SUMS.txt`

APK 必须使用与已安装 Lite 相同的持久签名密钥；Debug artifact 仅供初次安装测试，不能用于覆盖已安装的正式签名版本。正式发布通过仓库 Actions secrets `RELEASE_KEYSTORE_BASE64`、`RELEASE_KEYSTORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 签名。

Android 5 上更新器优先使用系统允许的 `file://` 安装流程；任何版本都仍须用户确认系统安装界面。Lite 不尝试绕过系统安装安全限制。

## 首版实机验收

- M13 可安装、冷启动，并显示接力服务名、设备码和局域网 IP；
- 手机端可以发现设备、完成 device-info 探测并发送播放任务；
- 任务开始播放后返回正确回执，播放失败/超时能返回可诊断原因；
- Debug 开关、日志刷新、复制报告工作；
- GitHub Release 更新可检查、下载、校验并拉起系统安装器。
