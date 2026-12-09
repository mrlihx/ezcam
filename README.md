# Ez Cam

[![Build APK](https://github.com/mrlihx/ezcam/actions/workflows/android.yml/badge.svg)](https://github.com/mrlihx/ezcam/actions/workflows/android.yml)


把一台闲置 Android 手机变成局域网 RTSP 摄像头，并自带 Web 控制台。

## 功能

- **推流**：H.264 视频 + G.711A 音频，RTSP 推送到 MediaMTX / 任意 RTSP 服务器
- **拉流**：手机本地同时提供 RTSP 服务（默认 8554）
- **Web 控制台**（默认 8080，HTTPS 8443）
  - WebCodecs 低延迟预览，MSE 兜底（http 环境也可用）
  - 分辨率 / 帧率 / 旋转 / 水平镜像 / 自动对焦 / 前后摄 / 麦克风音量
  - 开始停止推流、熄屏亮屏、电量和实时网络速率
- **画面 OSD**：左上角叠加年月日时分秒、电量（充电显示闪电）、实时网络速率
- **后台常驻**：前台服务 + WakeLock，支持开机自启
- **动态证书**：启动时按当前 IP 现签自签证书，IP 变化自动重签

## 下载

在 [Releases](https://github.com/mrlihx/ezcam/releases) 或 Actions 构建产物中获取 `ezcam.apk`。APK 使用仓库内固定密钥签名，可直接覆盖升级。

## 构建

无需 Gradle，纯命令行：

```bash
./build.sh
```

依赖：
- Android SDK build-tools（默认读取 `~/Library/Android/sdk`，可自行改 `build.sh` 顶部路径）
- JDK（默认使用 Android Studio 自带 JBR）
- 签名默认使用 `keystore/ezcam.jks`，产物为 `ezcam.apk`
- GitHub Actions 使用同一密钥自动构建（见 `.github/workflows/android.yml`），推送 `v*` 标签会自动发布 Release

## 使用

1. 安装 `ezcam.apk`，授予相机、麦克风权限
2. 手机 App 内填写推送地址，例如 `rtsp://192.168.1.10:8554/phone`
3. 浏览器打开 `http://<手机IP>:8080/` 进入控制台

端口一览：

| 端口 | 用途 |
| --- | --- |
| 8080 | Web 控制台（HTTP） |
| 8443 | Web 控制台（HTTPS，WebCodecs 预览） |
| 8554 | 手机本地 RTSP 服务 |

## 兼容性

- 开发与测试机型：华为 P9（EVA-AL00，Android 8.0，arm64-v8a）
- minSdk 21 / targetSdk 26
- 手机无 Opus 编码器，WebRTC 音频使用 G.711A（PCMA）
- Android 8 不支持在同一端口上混跑 HTTP 与 HTTPS，故分 8080 / 8443

## 许可

本项目采用 **GPL-3.0**（GNU General Public License v3.0）许可，全文见 [LICENSE](LICENSE)。
