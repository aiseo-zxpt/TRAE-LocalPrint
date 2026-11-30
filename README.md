# 直连打印 LocalPrint

Android 手机通过 USB OTG 直连 HP LaserJet P1106 打印机的离线打印工具，无需电脑、无需网络。

当前版本：**2.1.0（versionCode 210）**

## 功能

- 支持 PDF、Word（.docx）与图片打印
- 图片文档增强：去灰底 + 锐化，改善暗光、光照不均的作业照片
- 横向内容自动旋转进纵向纸张，整页完整出纸，预览与打印方向一致
- 多文件、多份、指定页码范围，单作业连续出纸
- USB 断开自动恢复：等待旧作业释放后，用新作业只补打未确认的剩余页
- 45 秒内旧作业未释放会提示重新拔插 USB，重连后继续
- 不再用"无回执"误判卡死；仅保留打印机固件明确返回的 `USER_CANCELED`
- 打印失败后可一键"重打剩余页"

## 安装

1. 下载安装包：[release/LocalPrint-2.1.0.apk](release/LocalPrint-2.1.0.apk)
2. 在手机上允许"安装未知来源应用"后安装
3. 使用支持 OTG 的 USB 线连接打印机，并授予 USB 访问权限

最低系统版本：Android 8.0（API 26）

## 使用

1. 打开应用，添加 PDF / Word / 图片
2. 选择纸张、方向、份数与页码范围，预览确认
3. 连接打印机后点击打印

## 构建

- JDK 17
- Android SDK 34 / Build Tools 34.0.0
- Gradle 8.2

```bash
./gradlew :app:assembleRelease
```

说明：
- `app/src/main/jniLibs` 内为预编译的 `libzjs.so`（arm64-v8a、armeabi-v7a），JNI 源码位于 `app/src/main/jni`。
- 仓库不包含签名密钥（`*.jks`、`keystore.properties`）与本机路径 `local.properties`，构建 Release 前需自行配置签名。

## 授权

本项目采用 **GNU General Public License v3.0（GPL-3.0）** 授权，完整条款见 [LICENSE](LICENSE)。

- 允许个人或商业使用、修改和分发
- 但分发本软件或其衍生作品时，必须同样以 GPL-3.0 开源，并提供完整源码
- 本软件不提供任何担保

## 目录结构

```
app/src/main/java/com/localprint/
├── core/     USB 通信、连接与断开事件
├── print/    PJL/PCL 作业发送、断连恢复、状态解析
├── render/   PDF / 图片栅格化、文档增强
├── sim/      打印协议与恢复流程仿真
├── ui/       预览与选项界面
└── util/     日志等工具
```
