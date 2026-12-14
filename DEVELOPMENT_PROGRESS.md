# 开发进度跟踪

> 最后更新：2026-12-14 · 分支 `main`（基于 `c74b765`）
>
> 本文件只记录**当前状态与待办**：每轮改动后更新「当前迭代」「盒子部署状态」「上车验证清单」，完成的事项移入「历史里程碑」。
> 根因分析与设计细节写在 [docs/CUSTOMIZATIONS.md](docs/CUSTOMIZATIONS.md)，逐轮交接记录在 [docs/HANDOFF.md](docs/HANDOFF.md)，部署方法见 [docs/DEPLOY.md](docs/DEPLOY.md)。

状态图例：✅ 实车通过 · 🏠 仅家中验证 · 🟡 已部署待车测 · 🔧 开发中 · 📋 待办 · ⚫ 搁置

---

## 1. 功能状态总览

| 功能 | 状态 | 说明 |
| --- | --- | --- |
| CarLife USB 投屏 1920×720@30fps + 多点触控 | ✅ | AOA 建链稳定 |
| 60fps 投屏开关（`persist.tbox.carlife.fps`） | 🟡 | bddf138 引入；盒子当前为 60，未记录车测结果 |
| 媒体 48kHz + 导航 16kHz TTS 分流 | ✅ | 长时间多场景复核未做 |
| `call=usb` 电话双向通话 | ✅ | |
| `call=usb` 回声消除（`EchoCanceller` 远端门控） | ✅ | Round 6b 用户确认听不到回音；通话质量待继续测 |
| `call=bt` 经 `QCOM-BTD` 通话 | ⚫ | 非硬件不可能：车机断 eSCO 是因盒子 HFP AG 无真实通话；需系统 ConnectionService 桥接 goc 通话状态 + 绕过音频 HAL（tinymix/tinyplay）。收益低于「电话=车机蓝牙」，不做 |
| 手机蓝牙「仅音乐 / 音乐+电话」（`bt.phone`） | ✅ | iPhone 电话走原车蓝牙、音乐走盒子，已可分别连接 |
| 仅音乐模式下 BT 音乐被静音 | 🏠 | Round 6c 修复，家中暂停/继续均恢复有声；XQBluetooth 界面仍显示"蓝牙已断开"（仅显示问题） |
| 开机自动拉起 CarLife | 🟡 | 盒子已提前到 ~7–8 s 以 CarLife 设备出现；此前 4 次车上开机车机均未发起 AOA，待按受控步骤复测 |
| TboxCarLauncher 16:9 驾舱桌面（v1.2+） | 🟡 | 9da347e…f8cc04a 引入，未记录完整车测结果 |
| TboxUsbSwitch v1.7 | 🟡 | 「电话音频」与「手机蓝牙」合并为「电话：车机蓝牙 / 经盒子 USB」，无效组合自动修正；切模式前隐藏 / 取消隐藏 MainAiBox；已部署 |
| CarLife 模式下「原车」App 回到车机 | 🟡 | MdMain 发 `MSG_CMD_GO_TO_DESKTOP 0x10021`（经 `@tbox_carlife_md` 控制 socket，由 launcher 拦截 `com.ds.backcar`） |
| 车机电话键（经盒子 USB 通话） | 🟡 | CarLife `PHONE_CALL/END/END_MUTE` → goc `CE/CF/CG`；已部署 |
| CarLife 模式隐藏 MainAiBox | ✅ | Round 9 改为 `pm hide`：开机不再启动（无「设备未激活」），切模式数据不丢 |
| AirPlay 2 独立无线音响（`TboxAirPlay`） | 🏠 热点与局域网均通过，待车测 | 独立自启 App `com.tbox.airplay`（图标「AirPlay 音响」），内置静态 `arm64-v8a` `libshairport_sync.so`（**纯 AirPlay 2 NTP 模式** `TBOX_AP2_NTP=1`，默认免 `nqptp`/PTP，彻底解决 iPhone 个人热点下 PTP 6 ms 断连问题；支持 Buffered `type 103` 与 Realtime `type 96` via `DataStream-Salt<scid>` HKDF-SHA512 密钥派生；48 kHz `S16_LE` / SoXR / 原生 AP2 远控；已修上游 `rtsp.c` 二阶段 `SETUP` 状态回退与 `ssnc/elap` 进度元数据推送）。`PcmAudioEngine` 低时延零欠载（0.2 s 后端缓冲、150 ms 预缓冲、15 ms 淡入 + 12 ms 淡出/静音尾去爆音、按需创建 `AudioTrack` + `AudioDeviceCallback` 路由切换自愈、±6/+24/-18 Hz 时钟伺服）；Wi-Fi IPv4 变更防抖 2.5 s 等待热点 IPv6 RA 就绪后自动重建引擎与 `mdnsd`（带 `engineGen` 代次保护与多网络 `seedWifiIpv4()`）；启动时关闭 `wlan0 power_save` 并仅用 `CHANGE_WIFI_STATE ignore` 抑制高德/思必驰后台扫描；桌面音乐卡片显示 `AirPlay`、封面/歌名/精准进度条/反控，点封面或歌名直接暂停/恢复；默认固定满音量（iPhone 音量条不可调）。iPhone 个人热点实测 Bilibili / YouTube / YouTube Music 连续切换播放均正常 |
| 桌面试听工具（`AudioTap`） | ✅ | `org.carlife.hulab.AudioTap`（1.28 s 异步队列防 Wi-Fi ADB 反压）+ `scripts/listen_tbox.sh` / `listen_tbox.bat`，可在电脑实时监听盒子 CarLife 媒体音轨 |
| 开源发布准备 | 🔧 | 历史已清理（第 5 节）；待推送公开仓库 |

---

## 2. 当前迭代：Round 9（「设备未激活」回归）

| # | 问题 | 修复 | 状态 |
| --- | --- | --- | --- |
| 设备未激活 | Round 7 的 `pm disable-user` 拦不住 persistent 应用：MainAiBox 开机仍以 `added application` 启动并弹 Toast | 改用 `pm hide`；`tbox_vd_input.sh` 迁移旧标记，隐藏当次开机用 appops 屏蔽 Toast | ✅ 车上确认不再显示 |
| 通话后无声 | 车机蓝牙通话挂断后，蓝牙音乐不自动恢复（手动恢复有声） | 车机失去 / 重新获得媒体焦点时发 `MODULE_CONTROL` MUSIC=0 / MUSIC=1。改为在蓝牙音乐在播（或 3 s 内刚停）时用 goc `AT#MB` / `AT#MS`，车机媒体键在蓝牙音乐播放时也走 goc（`hu_bt_music_key`）。12-02 车测发现失去焦点 3–8 s 内快速恢复时偶发 `goc_play_sent=false`：因 `AT#MB` 后手机仍持续发约 5 s 静音 A2DP 尾流且 `audio_pause a2dp` 未清 `rx_n`，`bt.music` 仍滞留为 4。现 `carlife-daemon.sh` 在 `ON_PAUSE_MUSIC` 后 6 s 抑制 `stream=1` 并在 `audio_pause a2dp` / `a2dp_player_stop` / 断链时清 `rx_n`；`MdMain` 记下 `AT#MB` 时刻的 `playStarts`，恢复时未观测到新起播即发 `AT#MS` | 🟡 已部署（12-02），待车测 |
| 音源仲裁 | 手机蓝牙音乐与盒子 App 同时播放时车机键控制对象不明；12-03 车测发现手机通知提示音会短开 A2DP（仅发 `AVDTP START`，不发任何 AVRCP 播放事件），原仲裁按 `BT_MUSIC=4` 立刻发 `MEDIA_PAUSE` 导致盒子 YouTube 误暂停 | 协议层区分「真媒体播放」与「通知音」：`carlife-daemon.sh` 监听 `sdsdk816` 的 AVRCP 播放确认信号（不伴随 `av status:5` 的纯 AVRCP `send_ind::MB`、递增的 `Song Total \| Pos`、`get avrcp player time pen second` 定时器），将 `avrcp_media`（0/1）与 `media_starts` 写入 `/cache/carlife/bt.music` 第 5–6 列；`MdMain.arbitrateMusic()` 仅在 `avrcp_media=1` 新起播时接管音源并立即发 `MEDIA_PAUSE`（0 延时），仅开 A2DP 的通知提示音（`avrcp=0`）直接混音播完、永不暂停盒子 App；盒子 App 开播时若蓝牙在播仍发 `AT#MB` 暂停手机。日志 `BT_MUSIC ... avrcp=0/1`、`music_source` | 🟡 已部署（12-03），待车测 |
| 蓝牙音乐卡顿 | 11-30 车测断声 5–15 s；12-04/12-06 `4×` 缓冲无 `notificationFrames` 恶化为 107 ms 阻塞 + H5 粘包；12-07 改为 `2×`（160 ms）+ `notificationFrames=884`（20 ms 唤醒）+ 12-08 关闭 `QCOM-BTD` 后，12-09 晚 1 小时行程 666/670 窗口稳在 176 KB/s（`uart send≈626 B/s`，单包 550–640 B / 2-DH5），但 12-09 早整趟 90 分钟即使近距离也持续卡顿（29 次 `BT_A2DP_DIP`，`out=153–163 KB/s`，191/206 秒 `uart send=920–1100 B/s`，单包退化为 320–373 B 碎片），与历史 `btsnoop` 中偶发的 `Role_Change` 失败（`0x28`/`0x35`）导致盒端卡在 Master/scatternet 吻合 | 1）`sdsdk816` 补丁为 Bitpool 53 + AudioTrack `2×`（160 ms）+ `notificationFrames=884`（20 ms），关闭 `persist.suding.bt.snoop.enable=0`、`QCOM-BTD` 与 `wifi_scan_always_enabled=0`；2）`carlife-daemon.sh` 监听 `uart send`，给 `sdsdk816` 设 `renice -10`，并在连续 3 个 5 s 窗口出现 `out<165000` 且 `uart send>=850 B/s` 时自动 `AT#SE` → 重连 A2DP（`BT_A2DP_DEGRADED_LINK`）并恢复播放，让退化链路 15 s 内自愈 | 🟡 已部署（12-10），待车测 |
| 卡片状态 | 12-09 车测发现蓝牙音乐已暂停时，音乐卡片有时仍显示「播放中」（甚至点击按钮误发暂停） | 根因：`VdInputBridge` 的 `btRxRun >= 3` 会把 `PAUSED` 强行改回 `PLAYING`，而 iPhone 暂停后仍会持续发送 7–60 s 静音 SBC 流（~43 KB/s）；且原先只听 `BTRead` 忽略 `sd` 原生状态。现移除 `PAUSED -> PLAYING` 覆盖，直接解析 `sd` 的 `send_ind::MA/MB/MU*`、`ON_PAUSE_MUSIC`、`audio_pause a2dp`、`a2dp_player_stop`、`av status:4`，并增加连续 5 s `uart recv < 5 KB/s` 自动回落 `PAUSED` 兜底；`TechBtMusicClient` 按钮后增加 200/600 ms 快速轮询 | 🟡 已部署（12-10），待车测 |
| 高德导航尾音截断 | 12-09 车测高德导航播报末尾 `<1s` 听不到 | 根因三层叠加：`playback.speechActive()` 变 `false` 时 `MdMain` 立刻停采（丢 `r_submix` 尾音 ~200 ms）、`CarLifeAudio.Queue.stop()` 直接 `items.clear()` 丢弃队列残余 PCM（最多 320 ms）、车机收到 `TTS_STOP` 立刻冲刷本地 TTS 缓冲（~300–450 ms）。现 `MdMain` 增加 `SPEECH_STOP_TAIL_MS=900 ms` 延迟收尾（期间续播自动取消），`CarLifeAudio`/`PcmAudioSession` 新增不丢包的 `drainStop()` 先发完队列再发 `TTS_STOP` | 🟡 已部署（12-10），待车测 |
| 蓝牙音质（SBC Bitpool） | `btsnoop.log` 发现原厂 `sdsdk816` 没开 AAC（无 AAC 解码器）且硬编码把 SBC `Max Bitpool` 压到 32（212 kbps），低于 A2DP 中档 | `scripts/patch_sdsdk816.py` 补丁 5 处 `0x20 -> 0x35`（Bitpool 53 / 328 kbps）+ `AudioTrack` 2×（160 ms）+ 显式 `notificationFrames≈884`（20 ms），经 Magisk 模块挂载 `/system/bin/sdsdk816`（原厂二进制不入库、不动 `/system` 分区）。12-03/12-04/12-06 实车均已确认全程协商 `bitpool=53`（328 kbps） | ✅ 已验证 |
| 点火掉电误触发 Magisk Safe Mode（黑屏 + 蓝牙无声） | 12-06 晚（上上次车测）中间框所有 App 全黑屏；12-07 早（上次车测）蓝牙音乐完全无声。日志证实汽车点火时 USB 短暂掉电（PMIC `UVLO / SMPL`，`up≈8–9 s`），连续 2 次未到 `boot_completed` 即断电使 Magisk 31.1 `magisk.db` `bootloop` 计数器 `> 1` 误触发 `* Safe mode triggered`：当次跳过 `service.d/tbox_vd_input.sh`（`VdInputBridge` 未启 → 中间框全黑屏）并创建 `tbox_carlife/disable`；下一次开机因原先在 `service.d` 才删 `disable` 来不及挂载模块，`carlife-daemon.sh` 未跑导致 `XQBluetooth` 静音 A2DP 569 次（`A2dp mute!!!!` → 蓝牙完全无声） | 1）`post-fs-data.d/tbox_rro_guard.sh` 检查 `dmesg` PMIC 掉电/开机原因，若为硬件掉电（`UVLO`/`SMPL`/`Triggered from KPD` 且无 `PS_HOLD` 软重启），立刻将 Magisk `bootloop` 归零，杜绝车机掉电误触发 Safe Mode，同时保留真正软件崩溃循环的保护；2）将「未完成开机后一次性清除 `tbox_carlife/disable`」前移至 `post-fs-data.d/tbox_rro_guard.sh`（模块挂载之前），即便触发 Safe Mode 下次开机也能当次立刻恢复；3）`tbox_vd_input.sh` 在模块未挂载且 `bt.phone=media` 时兜底发送 `AT#VB` 取消蓝牙静音 | ✅ 12-07/12-09 点火掉电未再误进 Safe Mode |
| YouTube 播放卡死 | 12-03 车测 ReVanced YouTube 播约 1 分钟偶发 `HTTP 403`（默认伪装客户端 `ANDROID_REEL_NO_AUTH` 报 45 次 400），回退 `NuPlayer` 后高通私有 `MM_OSAL`（`Mpeg4File`）在读失败时陷入无限死循环，每秒狂刷 3,500 行日志（每 3 分钟 52 MB）长达 15 分钟 | 1）将 ReVanced YouTube / YouTube Music 的 `Spoof video streams` 切换为 `ANDROID_VR_1_43_32`；2）在 `magisk-module/system.prop` 设 `vendor.mm.enable.qcom_parser=1047807`（关闭 bit 8/9 `3GP/MP4/3G2`），改走 Android 原生 `MPEG4Extractor`，彻底根除 `MM_OSAL` 死循环 | 🟡 已部署（12-03），待车测 |
| 虚拟屏 PiP 软重启黑屏 | 视频 App（如 YouTube）在 16:9 虚拟屏内触发画中画（`mode=pinned`）时，踩中 Android 9 `ActivityStackSupervisor.findStackBehind` Bug 导致 `system_server` 软重启；软重启后旧 `VdInputBridge` 仍持有失效 Binder，`AppViewportManager` 未重试导致中间黑屏 | 1）`VdInputBridge.launchComponent` 启动第三方应用前自动执行 `appops set <pkg> PICTURE_IN_PICTURE ignore`（每包每开机一次，不影响后台音频），从源头阻断 `mode=pinned` 崩溃；2）`VdInputBridge` 监听 `activity` Binder 死亡自动退出，`tbox_vd_input.sh` 等 `activity` 就绪后重拉；3）`AppViewportManager` 监听 `tbox_vd_bridge` 死亡及 `dispId <= 0` 自动重绑恢复虚拟屏 | 🏠 家中通过，已部署 |
| CarPlay 恢复 | 开机完成后才恢复时，`MainService` 未启动，SDK 客户端只绑定一次，实测 6 个只剩 1 个 | 兜底路径补启动 `MainService` 并重启各 `MainSDKService`（实测 5 个系统客户端恢复，launcher 的次要数据源需再重启一次） | 🏠 已部署 |
| 切换 App | 重启前应先隐藏 / 取消隐藏 | TboxUsbSwitch 切模式命令加入 `pm hide` / `pm unhide`（命令已在盒子实测，6 个客户端全部恢复） | 🟡 随 v1.7 已部署 |

11-30 早上一趟 Wi-Fi 断连：手机热点（5 GHz 149 信道）停发 beacon，盒子心跳失败断开，之后手机约 10 分钟拒绝重连（assoc reject 30 / auth 超时）；盒子驱动无异常，属手机热点侧。

排查记录：MdMain 的 `md.jsonl` 每次启动都轮转、行车中被触控日志刷满，车上现场常常丢失；关键音频 / 按键事件现在同时写 logcat 标签 `CarLifeMD`，由盒子 `savelog` 跨重启保存在 `/storage/emulated/0/x7_Log/and_*.ini`（`pull_logs.sh --full`）。另：某次开机 Magisk 记录 `Safe mode triggered`，当次不加载模块与 service.d（跑成 CarPlay）；`tbox_rro_guard` / `tbox_vd_input` 的一次性恢复在下一次开机生效，触发原因待查。

家中实测：迁移 → CarPlay（兜底）→ CarLife → CarPlay（预先取消隐藏）→ CarPlay（兜底+重绑）→ CarLife；MainAiBox 设置、数据库 hash 与 inode 始终不变。CarPlay 模式未接车机时 `com.android.se` / `com.android.phone` 周期性 ANR 与本改动无关（MainAiBox 正常启动时同样出现）。卸载脚本的恢复未实测。

### Round 8（车机按键与电话设置）

| # | 问题 | 修复 | 状态 |
| --- | --- | --- | --- |
| 原车 | CarLife 模式下点「原车」不回车机 | 「原车」(`com.ds.backcar`) 只会经 MainAiBox 发 CarPlay 的 `requestReverseCarPlayReturnNativeUI`。MdMain 新增 `MdControlSocket`（抽象 socket `@tbox_carlife_md`，命令 `back_to_hu`）发 `0x10021`；车机 `CarlifeActivity` → `notifyBackToHU` → `ConnectMgr.Back()`。launcher 在 CarLife 模式拦截该包 | 🟡 jar/launcher 已部署，待车测 |
| 挂断键 | 经盒子 USB 通话时车机挂断键无效 | MdMain 未映射 CarLife 键 2/3/4。daemon 把 sdsdk816 的 `MG` 状态写到 `/cache/carlife/bt.hfp`；`GocPhone` 按状态写 `AT#CE/CF/CG` 到 `/dev/goc_serial`，日志 `hu_phone_key` | 📋 未部署 |
| 电话设置 | 「电话音频」「手机蓝牙」两项只有两种组合可用 | TboxUsbSwitch v1.7 合并为「电话」二选一，回声消除仅经盒子 USB 时可调 | 📋 未部署 |
| 部署黑屏 | `deploy.sh --launcher` 重装时桌面被关、未自动拉起 | 安装后 `am start` HOME | ✅ |

Codex 复审（`codex review --uncommitted`）：无问题。

### Round 7（代码审查修复）

来源：对 `9da347e..f8cc04a`（18 个提交）的代码审查，用户要求修复第 1–6 项；Codex 复审追加 3 项已一并修复；另修复 CarPlay 模式系统 dock。已提交到 `fix/review-round7`，未合并 `main`。

| # | 问题 | 修复 | 状态 |
| --- | --- | --- | --- |
| 1 | `.replace` 隐藏 MainAiBox 导致每次切模式清空其数据 | `tbox_vd_input.sh` 开机完成后按模式 `pm disable-user` / `pm enable`；带归属标记，卸载时只恢复自己停用的 | 🏠 |
| 2 | 自愈逻辑会撤销用户在 Magisk 里的手动停用 | `tbox_rro_guard.sh` 写开机标记，仅"上次开机未完成"才一次性重新启用；按本次开机的挂载状态判断 | 🏠 |
| 3 | 停用 launcher3 后无备用桌面 | 开机后观察 TboxCarLauncher 60 s，缺失/停用/崩溃循环时启用 launcher3 并设为桌面 | 🏠（未触发，正常路径已验证） |
| 4 | 30fps 下拥塞降码率多耗约 2 s | `VideoRateControl` 上限 = 当前帧率编码器上限（3M/5M） | 🟡 |
| 5 | 无歌手曲目进度条反复归零 | 换歌判断改用回退后的歌手名 | 🟡 |
| 6 | BT 进度条周期性回跳 | 桥接记录位置有效时刻（暂停冻结、继续重锚），Launcher 按该时刻推算 | 🟡 |
| — | `tbox-car-launcher/build.sh` 不支持标准 SDK 目录 / macOS | 同 `tbox-usb-switch` 的处理 | ✅ |
| dock | CarPlay（实际所有模式）仍显示原厂左侧 dock | 根因：去导航栏 overlay 改为非 static 后，PackageManager 因 APK mtime 为 1970 一直复用旧解析缓存，overlay 停在 `STATE_NO_IDMAP`。`post-fs-data.sh` 每次开机清除本模块 APK 的解析缓存 | 🏠 CarPlay 模式已验证 |

---

## 3. 盒子部署状态

**2026-12-10 17:28 部署（当前）**，旧版 `jar`/`daemon` 备份于 `/data/adb/carlife/*.r10.bak`（先前备份在 `pre-atnotif.bak/` 等）。本次部署含：独立 AirPlay 2 应用 `TboxAirPlay.apk`（静态 `nqptp` + `shairport-sync` AirPlay 2、`PcmAudioEngine` 零欠载动态路由、`wlan0` 后台扫描与省电抑制、`astm/elap` 精准进度条、固定满音量/跟随手机双模式开关）、`TboxCarLauncher.apk`（音乐卡片标签改为 `AirPlay`、点封面/歌名改为直接暂停/恢复、识别 `com.tbox.airplay`）、`TboxUsbSwitch.apk`（优先托管独立 AirPlay 2 应用 + 旧版 AirPlay 1 ALAC 爆音与 `AudioFocus` 修复）、`tbox_vd_input.sh`（开机优先自启 `com.tbox.airplay`）以及 `carlife-md-api28.jar`（新增 `AudioTap` 异步缓冲桌面试听工具）。当前模式 CarLife，`fps=30`，`persist.tbox.carlife.airplay=1`。

| 文件 | SHA-256 |
| --- | --- |
| `/data/adb/carlife/carlife-md-api28.jar` | `9ddcaeb2a3164ebb4610d5b99efd2a2ad8338406aa0af91f48e660940123c8e1` |
| `/data/adb/carlife/carlife-daemon.sh` | `54a880817431b2aabd4119dd1b32fbe02c611f246cba4179b16b2b0200918a60` |
| `/data/adb/modules/tbox_carlife/post-fs-data.sh` | `3b4bcd4be939ff6a1d1e32d13df1cf86841e1188d1d5b8c685be45a39a277ab6` |
| `/data/adb/modules/tbox_carlife/system.prop` | `ee8b11f6f921ac94498e29471ca8adcfc22f9a8731d3868a4677101a49dd4d62` |
| `/data/adb/modules/tbox_carlife/system/bin/sdsdk816` | `49e56be4defc9b9f234b998494787e8acab37aa0a1187392532fcb941a39c0ee` |
| `/data/adb/post-fs-data.d/tbox_rro_guard.sh` | `fe9d3d8ce0336f712a66bddc6e8cdc48b79d58c72e0093f63432d6c9b9f24556` |
| `/data/adb/service.d/tbox_vd_input.sh` | `d01c08e3f26f70c74ba1affa8ace42a1399cae4a1b55fce67f6967c1732817df` |
| `…/priv-app/TboxCarLauncher/TboxCarLauncher.apk` | `42b95ee6f7bdc9757bf91dc02f47aa3280844f40ad22bfcb271248fa00984e61` |
| `TboxAirPlay.apk` (v2.0, 独立免 Root AirPlay 2 NTP 音响，2026-12-14 更新) | `9f0c604f79d2a90cc1d2be72a273b6c2c91a1ded724c94fa0469a7cda3a9e85a` |
| `TboxUsbSwitch.apk` (v1.8) | `2ef44e1ff78eb12cf114a3aa92307155966a35e4cb866d038dd1d12611c86bf6` |

此前 **2026-11-30 23:18** 部署备份于 `/data/adb/carlife/pre-btstream.bak/`。

以下为 11-24 的记录：

部署时间 2026-11-24 20:51，已重启验证。部署前文件备份于 `/data/adb/carlife/pre-review.bak/`。

| 文件 | SHA-256 |
| --- | --- |
| `/data/adb/carlife/carlife-md-api28.jar` | `0243648eb924c5c07e9332647941dcb94d935d9e4b1a13cf9245929b2f147ad1` |
| `/data/adb/carlife/carlife-daemon.sh` | `2a7b7fe4788a4109ac6f3b3098d6ac41f2163230232610f562ea2b677c97d8b5` |
| `/data/adb/modules/tbox_carlife/post-fs-data.sh` | `ed82219a145f979e836c3a71474e14d58814c66fea1ded4a56d0c957cd8afbfc` |
| `/data/adb/service.d/tbox_vd_input.sh` | `d58126732172c6830d68724607dfcc34668b73869845fda3e4033a5af16010bc` |
| `/data/adb/post-fs-data.d/tbox_rro_guard.sh` | `018b80188fd77f11027116bdc01761fb49656830a0be1fe3274e528bc787d66a` |
| `…/priv-app/TboxCarLauncher/TboxCarLauncher.apk` | `b3477bbf515e8de34e1ff0bb6ee98adefa335be1582c06b6f88bf91a6a091257` |

2026-11-24 22:40 另部署：`carlife-md-api28.jar` `1b603b72…`（含「原车」，不含挂断键）、TboxCarLauncher `feb21000…`（拦截「原车」）。挂断键与 TboxUsbSwitch v1.7 尚未部署。

当前模式：**CarPlay**（`persist.tbox.carlife=0`，22:05 重启验证）。CarLife 模式下的属性：`persist.tbox.carlife=1`、`audio.media=usb`、`audio.navi=usb`、`audio.call=bt`、`aec=3`、`aec.dump=1`、`bt.phone=media`、`fps=60`。

> 注意：`audio.call=bt` 时电话不经过盒子（由车机原车蓝牙处理），这与 `bt.phone=media` 的用法一致；如需测 `call=usb` 回声，先在 TboxUsbSwitch 改回 USB。

---

## 4. 上车验证清单

- [ ] **开机自动启动**：同一趟内用盒子连上 CarLife → 保持连接熄火 → 等约 1 分钟 → 启动。`daemon.log` 应有 `EARLY_USB_STATE … now=configured`（~8 s）与无人操作的 `AOA_START_MATCHED KMSG`。
- [ ] **码率（Round 7 #4）**：30fps 投屏，网络/USB 拥塞时画面约 1 s 内恢复。
- [ ] **BT 进度条（#5 #6）**：播放无歌手曲目不归零；暂停、继续后不回跳。
- [ ] **仅音乐模式**：放歌 → 暂停 → 再放，一直有声，日志有 `BT_PHONE_MUSIC_UNMUTED`。
- [x] **MainAiBox（Round 9）**：CarLife 模式不再出现「设备未激活」。
- [ ] **通话后音乐（Round 9）**：播放蓝牙音乐 → 车机蓝牙来电 / 去电 → 挂断后音乐自动恢复且有声；`x7_Log` 的 `CarLifeMD` 标签中依次有 `audio_module_control`、`audio_bt_pause`、`audio_hu_resume`（`goc_play_sent`）。
- [ ] **车机媒体键（Round 9）**：蓝牙音乐播放时，车机播放 / 暂停 / 上一首 / 下一首控制手机（`hu_bt_music_key`）。
- [ ] **音源仲裁（Round 9）**：蓝牙音乐播放中打开盒子 App 播放 → 手机暂停、车机键控制 App；再在手机上恢复音乐 → App 暂停、车机键控制手机（`music_source`）。
- [ ] **蓝牙退化链路自愈（12-10）**：若某次连接出现近距离持续卡顿，观察约 15 s 后是否自动重连并恢复流畅（`daemon.log` 出现 `BT_A2DP_DEGRADED_LINK` 且 `BT_A2DP_DIP` 停止）。
- [ ] **卡片状态（12-10）**：蓝牙音乐在手机或音乐卡片点击暂停后，卡片立即切换为暂停状态，不再在暂停后被静音 A2DP 尾流翻回「播放中」。
- [ ] **高德导航尾音（12-10）**：多条高德播报（含短句与连续播报）末尾字完整听到，不再截断最后 `<1s`。
- [ ] **独立 AirPlay 2 音响（12-10）**：上车经 iPhone 个人热点连接 `Tbox-AirPlay`，确认：1）开机后台自动启动且 CarLife USB 建链后 `AudioTrack` 自动切轨出声；2）连续行驶播放零卡顿、低时延、YouTube Music ↔ YouTube 切换不断连；3）右侧音乐卡片显示 `AirPlay`、封面/歌名/进度条准确，点封面/歌名直接暂停/恢复，盒子本地 YouTube 双向互斥正常；4）固定满音量模式下不受蓝牙低音量影响，方向盘/车机旋钮调音量顺畅。
- [ ] **车机挂断键（Round 8，已随 jar 部署）**：经盒子 USB 通话时车机接听/挂断键生效，日志 `hu_phone_key`。
- [ ] **MainAiBox（Round 9）**：切到 CarPlay 后原厂 CarPlay 能正常连接。
- [ ] **系统 dock**：CarPlay 与 CarLife 模式下左侧都不再出现原厂 dock，桌面铺满全宽。
- [ ] **60fps 投屏**：画面流畅、无花屏，`MD_STARTED … fps=60`。
- [ ] **`call=usb` 通话质量**：双方同时说话不吞字。
- [ ] **原车**：CarLife 模式点「原车」，车机切回原车界面且 CarLife 不断开；日志 `back_to_hu_sent`。
- [ ] **车机电话键**：电话=经盒子 USB，来电按接听键接起、挂断键拒接，通话中挂断键挂断；日志 `hu_phone_key … goc_command=CE/CF/CG`。
- [ ] **TboxUsbSwitch v1.7**：切换「电话」后手机按新选项重连。
- [ ] **视频核资源**：CarLife 60fps 投屏 + PiliPlus 1080P 同时使用时 PiliPlus 仍能硬解（不行则改 30fps 或 720P）。

回家后：`bash scripts/pull_logs.sh`，重点看 `/cache/carlife/logs/daemon.log`、`service.log`。

---

## 5. 待办 Backlog

### 代码审查剩余问题（9da347e..f8cc04a）

- [ ] **#7** `AMapBridge.java:411`：高德未运行时「回家/公司」常无效（删除了 1.2 s 重发，回退仅 350 ms）。
- [ ] **#8** `AppViewportManager.java:1068`：非桥接显示屏上的可见 App 会让 16:9 视口一直黑屏。
- [ ] **#9** `LauncherPrefs.java:44`：首次 Direct Boot 启动时设置迁移会回滚用户改动。
- [ ] **#10** `VdInputBridge.java:132`：Display 0 密度不是 238 时触摸偏移（`baseDpi` 写死）。
- [ ] `LauncherActivity.java:672`：改 DPI / 帧率时在主线程同步等待 `am force-stop`，界面卡顿。
- [ ] `capture_boot_usb_trace`：ftrace 未开启时也每次开机轮转，会挤掉有用的 trace；并全局关闭 `tracing_on`。
- [ ] `carlife-daemon.sh` `start_md`：每次启动 MdMain 都执行 `settings put`，可改为仅在帧率变化时写。

### 工程与发布

- [ ] `scripts/deploy.sh`：子项目编译失败（如未设 `ANDROID_SDK_DIR`）时静默退出，模块未安装、守护进程未重启，需报错提示。
- [x] 开源前清理（2026-11-26）：重写全部历史，去掉车机完整 MAC、手机设备名、盒子序列号、家庭网络 IP 与本机路径；提交者统一为新身份。脚本不再内置地址，改为 `--serial` 或 `.env` 的 `TBOX_ADB_IPS`。
- [ ] 确认 CarLife 模式下是否有功能依赖 `com.carsyso.main`（`TechBtMusicClient` 以其 `MainService` 作为次要数据源）。
- [ ] RRO 缓存清理逻辑分散在三处（`post-fs-data.sh`、`tbox_rro_guard.sh`、`deploy.sh`），可合并。

### 搁置

- ⚫ `call=bt` 经 `QCOM-BTD`：盒子 Telecom 服务完整，信令可用系统 ConnectionService 桥接（约 1–2 天，可先验证车机是否保持 eSCO）；音频需 root `tinymix`/`tinyplay` 绕过 HAL，风险高。现方案「电话=车机蓝牙」更优，不做。

---

## 6. 历史里程碑

| 轮次 | 主要提交 | 内容 | 结果 |
| --- | --- | --- | --- |
| 基线 | `28b5865` `78b282d` | 导入上游 `Carlife_on_box v2026.10.17`；Tbox / 威飒定制 | ✅ |
| Round 4 | `f0bf84a` | 绕过原厂 `sys.phonecall.state=1` 拦截，修复 `stopInput` SIGSEGV | ✅ |
| Round 5 | `261765a` `36a4c6a` `972fd22` `027bfab` | 通话回声消除；TboxUsbSwitch v1.5；QCOM-BTD interop 实验；开机提前出现 CarLife 设备 | 回声未消、开机未拉起 |
| Round 6 / 6b / 6c | `d699fb5` `f278f4e` `c477f21` `3818ca5` | 远端门控残余回声抑制；开机内核日志 AOA 监听；post-fs-data 早期 USB；手机蓝牙仅音乐；仅音乐静音修复；TboxUsbSwitch v1.6 | 回声 ✅、蓝牙分连 ✅、开机拉起待测 |
| Launcher | `9da347e` … `f8cc04a` | TboxCarLauncher 驾舱桌面、BT 媒体桥、AMap HUD、60fps 开关、USB 字符串屏蔽 + os_desc、RRO 防开机循环、开源发布准备 | 🟡 |
| Round 7 | `aa6558a` … `5ddd4e3` | 代码审查修复 #1–#6 + Codex 复审 3 项；系统 dock（PackageManager 解析缓存） | 🏠 / 🟡 |
| Round 8 | `feat/round8-hu-keys` | 「原车」回车机、车机电话键、TboxUsbSwitch v1.7 电话合并、部署后拉起桌面 | 🟡 / 📋 |
