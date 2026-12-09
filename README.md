# PX 串流（PICO OS 6 空间巨幕主机串流）

基于 **PICO Spatial SDK 6.2.8（SpatialUI）** 与开源 **`chiaki-ng`（`libchiaki` + `AMediaCodec` + Google Oboe）** 构建的 PICO OS 6 空间平板巨幕串流应用（包名 `com.pico.pxstream`），支持在共享空间多窗口下以 16:9 高清巨幕低延迟游玩本地局域网或 PSN 云端远程主机（PS5 / PS4）。

## 核心能力与 SpatialUI 空间设计

- **极简主机大厅**：打开直达主机管理主屏，自动发现局域网内在线 / 待机主机，一键触发「本地连接」「远程连接」「唤醒」与三步配对向导。
- **共享空间 16:9 影院巨幕与不遮挡悬浮控件**：
  - OpenGL ES 3.0 硬件解码渲染管线，支持 **1080p 60FPS（HEVC / HEVC HDR / H.264）**、**FSR 1.0 / AMD CAS 实时锐化**、HDR 色调映射与极速直出 / 轻柔稳帧 / 90Hz 插帧策略。
  - 底部采用自动收起极简药丸 + 原生外置悬浮玻璃 **`Toolbar`**（PS 键 / 触控板 / Options / 画质 / 手柄 / 收起 / 退出），5 秒无操作自动收起。
  - 右侧支持 `-20°` 面向用户的外置悬浮 **`Subwindow`**（「画质调校」与「手柄控制」），调节参数不遮挡游戏画面；顶部可选悬浮实时性能状态条（FPS / 抖动 / 丢帧 / 码率）。
  - 休眠唤醒或网络波动断流超过 5 秒时，自动提示非阻塞「一键重连」胶囊，无需退出影院界面。
- **实体手柄与 PICO 双手柄兼容**：
  - 默认在共享空间下直通蓝牙 / USB **DualSense / DualShock 4** 及标准游戏手柄（含虚拟触控板 / PS 键 / Options）。
  - 支持在「手柄控制」中一键开启 **PICO 双手柄模拟**、交换 ✕ / ○ 与反转摇杆 Y 轴。
- **局域网 + PSN 云端远程连接**：
  - 支持局域网 UDP 自动发现与一键唤醒；内置 PSN OAuth 登录提取 Account ID 并支持远程连接与自定义远程地址。
  - 在「设置 → 画面增强」提供无需主机即可体验的实时画质预览模式。

## 自包含构建与测试

本工程完全自包含：预编译 16KB 页对齐 `arm64-v8a` 原生库位于 `app/src/main/jniLibs/arm64-v8a/`（`libchiaki-jni.so`、`liboboe.so`、`libc++_shared.so`），所有 Gradle 依赖均从公开 Maven 仓库匿名拉取，无需本地私有仓库或额外外部工具链。

```bash
# 运行 JVM 单元测试
./gradlew testDebugUnitTest testReleaseUnitTest

# 构建 Debug / Release APK（未配置签名环境变量时 Release 回退至默认 debug 签名）
./gradlew assembleDebug assembleRelease

# 可选：通过环境变量传入正式 Release 签名（勿将凭据提交入仓）
# export CINEMACAST_KEYSTORE_PATH=/path/to/release.jks
# export CINEMACAST_STORE_PASSWORD=...
# export CINEMACAST_KEY_ALIAS=...
# export CINEMACAST_KEY_PASSWORD=...
```

## 开源许可与第三方声明

- 本项目基于 `chiaki-ng` 协议层开发，遵循 **GNU AGPL v3.0（含 OpenSSL 豁免条款）**，完整协议见 [LICENSE](LICENSE)。
- 第三方开源组件清单及商标非关联声明见 [NOTICE](NOTICE)。
- 本应用为独立第三方远程串流客户端，与 Sony Interactive Entertainment Inc. 无任何关联、背书或授权关系。
