<div align="center">
  <img src="ui/icon-128.png" alt="LANFlow Logo" width="80" height="80" />
  <h1>LANFlow</h1>
  <p><strong>轻量、去中心化、免配对的局域网多端消息与 10GB+ 大文件互传工具</strong></p>
  <p>
    <a href="https://github.com/chidori25252yuri/LANFlow/releases/latest">
      <img src="https://img.shields.io/github/v/release/chidori25252yuri/LANFlow?style=flat-square&color=2ea043" alt="Latest Release" />
    </a>
    <img src="https://img.shields.io/badge/Platform-Windows%20%7C%20Linux%20%7C%20Android-blue?style=flat-square" alt="Platform" />
    <img src="https://img.shields.io/badge/Dependencies-Zero-brightgreen?style=flat-square" alt="Zero Dependencies" />
  </p>
</div>

---

## 界面预览

<table>
  <tr>
    <th align="center" width="70%">桌面端（Windows / Linux）</th>
    <th align="center" width="30%">移动端（Android）</th>
  </tr>
  <tr>
    <td align="center" valign="middle">
      <img src="docs/screenshots/desktop.png" alt="LANFlow 桌面端界面" width="100%" />
    </td>
    <td align="center" valign="middle">
      <img src="docs/screenshots/android.jpg" alt="LANFlow 安卓端实机界面" width="100%" />
    </td>
  </tr>
  <tr>
    <td align="center"><sub>多设备自动发现、「所有人」公共频道消息与电脑端自动流式归档</sub></td>
    <td align="center"><sub>点对点私聊、大文件直存 <code>Download/LANFlow</code> 与接受/拒绝确认</sub></td>
  </tr>
</table>

---

## 核心特性

- **零主机、免配对自动发现**
  - 采用 UDP 多播（`224.0.0.167:53318`）+ 局域网广播双通道，打开即自动发现同一 Wi-Fi / 局域网下的全部设备；
  - 完全去中心化，即使电脑关机，两台手机之间依然可以直接点对点互传；
  - 自动绕过本机系统代理 / VPN 干扰，确保内网直连畅通。
- **「所有人」公共频道**
  - 全员消息实时广播，设备重新上线自动双向补齐遗漏的公共消息；
  - 电脑端默认自动流式归档公共文件到本地 `Public/` 目录，手机端不自动占用存储空间，需要时按需高速拉取。
- **「单独发」点对点直传**
  - 在左侧设备列表点击任意在线设备即可发起 1 对 1 私聊；
  - 点对点发送的文件需对方点击「接受」后才开始传输，支持「拒绝」以及中途暂停与断点续传。
- **10GB+ 超大文件流式传输**
  - 全程基于 64 位 HTTP Range 206 流式分块读写，恒定低内存占用，支持断点续传与磁盘剩余空间预检；
  - 安卓端支持通过 `MediaStore.Downloads` 直接写入 `Download/LANFlow/`（无二次拷贝），传输期间自动开启前台服务保活，并支持从系统「分享」菜单直接发送文件。
- **极简 UI 与完整交互体验**
  - 纯 SVG 图标 + 系统原生字体，支持深色 / 浅色外观一键切换；
  - 支持文件拖拽发送、图片消息内联缩略图预览与点击全屏缩放；
  - 活跃会话自动置顶、未读角标、列表摘要、大号新消息提示卡片，并提供「系统消息提醒 / 应用内消息提醒」独立开关。
- **零第三方依赖**
  - 桌面端使用纯 Go 标准库编译为单文件可执行程序，内嵌前端静态资源；
  - 安卓端使用原生 Java + Android SDK 35 构建，安装包体积不足 100 KB。

---

## 下载与使用

前往 [Releases 页面](https://github.com/chidori25252yuri/LANFlow/releases/latest) 下载对应平台的预编译版本：

| 平台 | 文件名 | 使用说明 |
| --- | --- | --- |
| **Windows (x64)** | `LANFlow-windows.exe` | 双击直接运行，自动拉起独立窗口，文件默认保存至同级 `Public/` 与 `Received/` 目录 |
| **Linux (x64)** | `LANFlow-linux` | `chmod +x LANFlow-linux && ./LANFlow-linux` 运行 |
| **Android (8.0+)** | `LANFlow-android.apk` | 安装后与电脑/其他手机接入同一局域网即可自动发现，接收文件默认存至 `Download/LANFlow/` |

### 桌面端常用启动参数（可选）

```bash
./LANFlow-linux --port 53319 --name "MyPC" --data ./data --no-ui --archive true
```

- `--port`：指定 HTTP / P2P 服务端口（默认 `53319`，被占用时自动顺延）
- `--discovery-port`：指定 UDP 设备发现端口（默认 `53318`）
- `--name`：自定义设备显示名称
- `--data`：指定配置与消息数据目录
- `--no-ui`：无头模式运行（适合服务器或 NAS 仅作为局域网归档节点，通过浏览器访问 `http://127.0.0.1:53319`）
- `--archive`：覆盖是否自动保存「所有人」公共频道文件（`true` / `false`）

---

## 网络与端口说明

如设备开启了系统防火墙，请放行以下局域网端口：

- **UDP `53318`**：局域网设备广播 / 多播发现（`224.0.0.167`）
- **TCP `53319`**：P2P 消息同步、文件流式传输与本地 Web UI 服务

---

## 项目结构

```text
LANFlow/
├── ui/                 # 三端共用的极简前端 UI（HTML / CSS / JS / 多尺寸图标）
├── desktop/            # Go 桌面端（Windows / Linux 跨平台单二进制，零第三方依赖）
├── android/            # 原生 Android 客户端（Java + Android SDK 35，零第三方依赖）
├── docs/screenshots/   # 桌面端与移动端界面截图
└── build-all.ps1       # Windows 一键同步 UI 并编译三端安装包脚本
```

---

## 从源码构建

### 1. 仅编译桌面端（Windows / Linux）

需要 Go 1.22+：

```bash
# 先将 ui/ 复制到 desktop/ui_dist/
cp -r ui/* desktop/ui_dist/

cd desktop
# Windows
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -ldflags="-s -w -H=windowsgui" -o ../dist/LANFlow-windows.exe .
# Linux
GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go build -ldflags="-s -w" -o ../dist/LANFlow-linux .
```

### 2. 一键构建三端（Windows PowerShell）

需要 Go 1.22+、JDK 17 与 Android SDK 35（在 `build-all.ps1` 中配置工具路径后运行）：

```powershell
powershell -ExecutionPolicy Bypass -File .\build-all.ps1
```

产物将输出至 `dist/` 目录：
- `dist/LANFlow-windows.exe`
- `dist/LANFlow-linux`
- `dist/LANFlow-android.apk`
