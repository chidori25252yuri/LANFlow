# LANFlow

轻量、去中心化、免配对的局域网多端消息与大文件互传工具，原生支持 **Windows / Linux / Android**。

## 核心特性

- **零主机、免配对 Wi-Fi 自动发现**：UDP 多播 + 局域网广播双通道，打开即互相发现；电脑关机时两台安卓仍可直接点对点互传；自动绕过本机代理/VPN 干扰。
- **「所有人」公共频道**：
  - 全员消息实时广播，设备上线自动双向补齐漏掉的公共消息；
  - 仅电脑端自动流式归档公共文件到本地目录，手机端不自动占空间，按需高速拉取。
- **「单独发」点对点直传**：
  - 点击设备列表任意设备发起 1 对 1 私聊；
  - 单独发送的文件需对方点击「接受」后才开始传输，支持「拒绝」与暂停续传。
- **10GB+ 超大文件流式传输**：
  - 全程 64 位 HTTP Range 206 流式分块读写（恒定低内存、支持断点续传与磁盘剩余空间预检）；
  - 安卓端支持 `MediaStore.Downloads` 直接写入 `Download/LANFlow/`（无二次拷贝）、传输期前台保活与系统「分享」直发。
- **极简深黑 UI + 完整体验**：
  - 纯 SVG 图标 + 系统默认字体 + 深浅外观一键切换；
  - 图片消息内联缩略图预览与点击全屏放大；
  - 活跃会话自动置顶、未读角标、列表摘要、大号新消息提示卡片，以及「系统消息提醒 / 应用内消息提醒」独立开关。

## 项目结构

```text
D:\LANFlow\
├── ui\             # 三端共用的极简前端 UI（HTML / CSS / JS / 高清多尺寸图标）
├── desktop\        # Go 桌面端（Windows / Linux 跨平台单二进制，零第三方依赖）
├── android\        # 原生 Android 客户端（Java + Android SDK 35，零第三方依赖）
└── build-all.ps1   # 一键同步 UI 并编译 Windows / Linux / Android 三端安装包
```

## 快速构建

在 Windows PowerShell 中执行（需要 Go 1.22+、JDK 17 与 Android SDK 35）：

```powershell
powershell -ExecutionPolicy Bypass -File .\build-all.ps1
```

产物输出至 `dist/`：
- `dist/LANFlow-windows.exe`
- `dist/LANFlow-linux`
- `dist/LANFlow-android.apk`
