# LanCast —— OBS 局域网投屏（输出插件）

> 作者：**沈诗淳**（GitHub [`xxjsynjd`](https://github.com/xxjsynjd)）· 全网 ID「信息技术疑难解答」· 2006 年生 · 江苏商贸职业学院

把 OBS 的**节目画面 + 混音**，不经过任何监听端口，直接从输出内存走局域网送到另一块屏上（安卓平板/手机、大屏一体机）。
Windows / Linux / Termux 上的 OBS 都只做**发送端**，安卓 APP 只做**接收端**。


## 这是什么：一根带引号的 HDMI

没有物理线，但把电视 / 显示器切到 HDMI 输入的那一下搬了过来：

- 接收端连上、收到节目流时，左上角弹出一次输入源信息框——HDMI 图标 + 设备名 / 分辨率 / 画面时钟
- 4 秒左右自己淡出，画面还给节目，不是常驻 OSD
- 只有设置里打开 Debug 调试字幕，才改成常驻并追加一行链路统计（fps / 码率 / 队列 / 音频帧与音量）

复刻的是「切源那一下的感觉」，不是去跟物理接口比参数。


## 链路特性

- 发送端是 OBS **输出插件**，帧从输出内存直接进 socket，不是「服务端等人来连」，不监听任何端口
- 全程局域网，画面不留云端副本，没有账号体系
- 一次只允许一个接收端，新连接会关掉旧的
- 音频取混音总线 1 号轨道（主混音）；若某源在高级音频属性里取消勾选轨道 1，它不会进流


## 结构

```
LanCast/
├── plugin/lan-cast.c      # 唯一的插件源文件（跨平台）
├── app/                   # 安卓接收端（纯命令行 aapt2 构建，无 gradle）
├── installer/lancast.nsi  # Windows 安装包
├── dist/                  # 产物
└── build.sh               # 安卓打包
```

## 数据流

```
OBS 编码器(H.264) ──► lan-cast 输出插件 ──► 8槽环形缓冲 + 命名共享内存镜像(LanCastFrame, 1MB)
                                              │
                                              └──► worker 线程 ──► TCP 15999（单连接、纯客户端、不监听）
                                                                    │
                                                         安卓 APP(SurfaceView + MediaCodec 硬解)
```

- 音频同链路：AAC 帧与视频帧共用一个环形缓冲、一个 worker，不需要额外 socket 锁。
- Windows 侧**零监听**：插件只 `connect()`，从不 `bind/listen`。
- 帧在发出前只是一次 `memcpy` 进环形缓冲，同时镜像到命名共享内存，别的进程可以直接读最新帧。
- 链路束窄时插件按队列深度自动降级：原始帧模式 → H.264 模式（当前实现以 H.264 为主，裸帧模式留接口）。

## 协议（小端，32 字节头 + payload）

| 偏移 | 字段 | 说明 |
|---|---|---|
| 0 | magic | `0x5453434C`（"LCST"）|
| 4 | ver | 1 |
| 5 | type | 1=H.264 视频帧，2=SPS/PPS 预投，3=AAC 音频帧，4=音频配置（ASC）|
| 6 | flags | bit0=关键帧 |
| 7 | rsv | |
| 8 | frame_id | 递增 |
| 12 | frame_size | payload 字节数 |
| 16 | width | u16 |
| 18 | height | u16 |
| 20 | fps | |
| 21 | rsv2 | |
| 24 | pts | i64（ns）|
| 30 | rsv3 | u16 |

payload 为裸 H.264 Annex-B（OBS 的 x264 输出），音频为 AAC 裸帧，两者共用一条 TCP 连接、同一个发送 worker，p ts 同源于 OBS 时钟。

音频走 `type=4` 先发 AudioSpecificConfig（`obs_encoder_get_extra_data`），接收端据此设 `csd-0` 走 raw AAC 模式；万一没收到 ASC，接收端会检测 `FF Fx` 头自动切 ADTS 模式。

## 三块新东西（0.4.0）

**插件端设备下拉**：属性页点「扫描局域网接收端」，插件向 UDP 15998 广播 `LANCAST?`，APP 应答 `LANCAST_OK|名字|IP|端口`，2 秒内收齐后填进「发现的接收端」下拉，选中即写回目标 IP。

**APP 设置页**：列表式偏好（Termux:X11 风格），项目：设备名、监听端口、画面模式（拉伸/保持比例/原始像素）、旋转 0/90/180/270、音量、音画延迟补偿 ms、状态条、断线重连、局域网可见。

**LanGuard 守护程序（无界面）**：前台服务监听 UDP 15997；插件属性页点「申请授权」→ 发 `GUARD?` → 守护回 `GUARD_NEED` 并拉起透明 Activity → `KeyguardManager.createConfirmDeviceCredentialIntent` 调系统锁屏凭据 → 通过后再弹「允许这台设备连接吗」→ 允许则回 `GUARD_OK|IP` 并记白名单。第三方 APP 无法直接读锁屏密码，这是唯一合法路径。

## 用法

Windows：

1. 运行 `lancast-OBS-plugin-0.1.0-win64-setup.exe`，装到 OBS 的 `obs-plugins/64bit`。
2. 重启 OBS → 设置 → 输出 → 录像格式里选 **LanCast（H.264）**；
   或在「输出」→ 高级 → 录像路径填 `lancast://<大屏IP>:15999`。
3. 点「开始录制」，插件开始推流。

安卓大屏：

1. 装 `LanCast-Receiver-1.0.0.apk`，横屏全屏，自动监听 15999。
2. 屏幕左上角会实时显示来源 IP、分辨率、fps、Mbps、输入队列，断线自动等重连。

Linux / Termux：

```bash
cp lancast-linux-x64.so ~/.config/obs-studio/plugins/lancast/bin/64bit/
```

## 构建

```bash
# Linux
gcc -shared -fPIC -O2 -o lancast.so plugin/lan-cast.c \
  -I$OBS/libobs -I$OBS/config -lpthread

# Windows（llvm-mingw）
x86_64-w64-mingw32-clang -c -O2 plugin/lan-cast.c -o lc.o -I$OBS/libobs -I$OBS/config
# 导入库：llvm-nm -u lc.o ∩ nm -D libobs.so → def → llvm-dlltool
x86_64-w64-mingw32-clang -shared -o lancast.dll lc.o libobs.a -static -lpthread -lws2_32 \
  -Wl,--exclude-all-symbols module.def

# 安卓
cd LanCast && ./build.sh
```

## 已知限制

- aarch64（Termux OBS）版需在设备上用 Termux 的 clang 编（bionic ABI），交叉编 glibc 的 .so 加载不了。
- 裸原始帧模式尚未在 APP 端上屏（需 NDK + GL），当前走 H.264。
- 暂不支持多路同时显示：新连接顶掉旧连接。

## Windows 守护（winguard.exe）

对标安卓 LanGuard，跑在电脑上（OBS 发送侧），作用是把"本机要不要往外投送"这件事握在用户手里。

- **系统服务**：注册名 `LanCastWinGuard`，显示名「OBS 共享 · LanCast 守护」，自动启动、失败三次重启（5s/10s），无托盘、无桌面入口。
- **自动注册**：直接双击 exe（管理员）即注册并启动；也可 `--install` / `--uninstall` / `--status` / `--run`（前台调试）。
- **协议**：UDP 15997，与安卓守护一致 —— `GUARD?` → 未授权回 `GUARD_NEED`，通过后回 `GUARD_OK|<ip>`，拒绝回 `GUARD_DENY`；`PING` 探活回 `GUARD_OK|winguard`。
- **验证（可二选一）**：弹窗三选一，「是」走 Windows Hello（`UserConsentVerifier`：指纹/人脸/PIN），不可用或未通过自动回落账号密码；「否」走 CredUI 系统安全框 + `LogonUser` 校验；「取消」直接拒。
- **会话隔离**：服务在 session 0 不能弹窗，验证 UI 用 `WTSQueryUserToken` + `CreateProcessAsUser` 在活动控制台会话里拉起。
- **白名单**：`%ProgramData%\LanCast\whitelist.txt`，通过一次后同 IP 自动放行。
- **日志**：`%ProgramData%\LanCast\winguard.log`（UTF-8，每行带时间戳与收发包原文），开始菜单有「查看守护日志」。

构建：

```sh
x86_64-w64-mingw32-clang -O2 -o dist/winguard.exe winguard/winguard.c \
  -lws2_32 -ladvapi32 -lwtsapi32 -luserenv -lcredui -lole32 -luser32 -lshell32
NSISDIR=... makensis -INPUTCHARSET UTF8 -DOUTFILE=dist/lancast-guard-win64-setup.exe winguard/winguard.nsi
```

已知限制：Hello 通过 PowerShell 调 WinRT（首次约 1-2s 起进程）；CredUI 的 PAN 提示依赖系统策略；服务拉 UI 需要活动控制台会话（远程桌面断开到无人登录时不弹窗，只回 `GUARD_NEED` 后超时）。

## Linux 守护（lancast-guard）

与 Windows 版同职责，运行时用 systemd + polkit：

- **systemd 服务**：`--install` 写 `/etc/systemd/system/lancast-guard.service`（`Restart=always`、`RestartSec=5`、`WantedBy=multi-user.target`），复制自身到 `/usr/local/bin/lancast-guard`，`daemon-reload` + `enable` + `restart`；`--uninstall` 反做。
- **polkit 策略**：同时写 `/usr/share/polkit-1/actions/com.xxjsynjd.lancast.approve.policy`，`auth_admin`，桌面 polkit agent 会弹系统认证框（密码 / 指纹，取决于系统 PAM 配置）——这是 Linux 上对标安卓锁屏验证、Windows Hello 的等价物。
- **协议**：UDP 15997，同 `GUARD? / GUARD_NEED / GUARD_OK|<ip> / GUARD_DENY / PING`。
- **会话隔离**：服务是 root，验证进程降权到图形会话用户运行；polkit 的 subject 用会话里的图形进程（`pkcheck --process <pid>`），保证 agent 弹在本机活动会话。会话发现靠扫 `/proc/*/environ` 找 `DISPLAY`。
- **白名单**：`/etc/lancast/whitelist.txt`；**日志**：`/var/log/lancast-guard.log`（非 root 前台调试自动降级到 `/tmp/lancast-guard.log`，同时进 journald）。

```sh
sudo ./lancast-guard --install      # 安装（也可直接 sudo ./lancast-guard，无参赛自动装）
./lancast-guard --status
sudo ./lancast-guard --uninstall
./lancast-guard --run               # 前台调试
journalctl -u lancast-guard -f      # 看日志
```

依赖：systemd、polkit（`pkcheck`）、图形会话里有 polkit 认证代理（GNOME/KDE/XFCE 自带）。

已知限制：无人登录图形会话时不能弹认证（回 `GUARD_NEED` 后拒绝）；没有 polkit agent 的会话认证会失败；指纹是否可用取决于 `pam_fprintd` 是否启用。

## 手机遥控器（LanCast 遥控器，remote/）

遥控大屏那一端（接收端）的画面参数和 OSD，不碰系统设置、不需要 root。

- **先选设备**：进 APP 自动广播 `REMOTE?` 到 UDP 15996（含 255.255.255.255 与本地 /24 广播），接收端回 `REMOTE_OK|<名字>|<IP>|<视频端口>|<版本>`，列成设备列表，点选进入遥控面板。
- **遥控面板**：圆盘 D-pad（四方向扇区 + 中心「确定」）、菜单键、输入源切换（自动/手动）、返回键，三条滑条：亮度 0–200%、对比度 0–200%、音量 0–100%。
- **接收端配合（1.1.0）**：新增 `RemoteCtl`（UDP 15996）与 `Osd`（自绘菜单），渲染从 SurfaceView 直出改成 `GlView`：MediaCodec 输出到 SurfaceTexture，OES 纹理过 shader 做亮度/对比度/饱和度，所以滑条真能改画面。
- **协议**：`MENU / UP / DOWN / LEFT / RIGHT / OK / BACK`、`BR± / BR=n`、`CT± / CT=n`、`VOL± / VOL=n`、`INPUT:AUTO|MANUAL`，每条回 `ACK|<cmd>`。
- **OSD 交互**：菜单键开/关，上下选行，左右调值，确定确认；大屏接物理键鼠/遥控时 `onKeyDown` 同样走这套。

已知限制：亮度/对比度是 shader 里的画面增益，不是背光/对比度硬件；输入源「手动」目前是遮罩停止显示网络画面，没有切到本机其他物理输入；接收端 GL 首次建面时可能闪一帧黑。
