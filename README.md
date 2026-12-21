# iOS 原厂音效 · Android 纯粹定版 (`iOS 27 CoreAudio`)

基于运行中 **iOS 27 (`iPhone 14` / `AID8008`)** 底层 `audiomxd` → `audio.sock` **48kHz / 32-bit IEEE Float 纯数字无损内录测绘**的免 Root、零延迟 Android 外放动态声学引擎（应用包名：`com.yoga.dolbyatmos`）。

---

## 一、首次安装后的一次性 ADB 增强授权指南（永久生效）

> **为什么需要？**
> QQ 音乐、网易云音乐、Apple Music 等播放器采用安卓深缓冲省电专线（`FLAG_DEEP_BUFFER`），物理绕过了安卓普通全局混音（`Session 0`）。在免 Root 环境下，只需通过电脑 ADB 授予一次 `DUMP` 读取权限，应用即可在后台自动识别并挂载全手机所有播放器的音频流。**授权写入系统后拔线、关机重启均永久有效**（仅卸载应用后重装时需再执行一次；同签名覆盖升级不会丢失权限）。

### 方式 A：直接复制这段话发给任意 AI 助手（最省心）
手机开启「开发者选项 → USB 调试」并连上电脑后，在任意支持终端命令的 AI 对话中直接粘贴发送：

```text
我已经把安卓手机通过数据线连上电脑并打开了 USB 调试。请通过 ADB 为我手机上的「iOS 原厂音效」（包名 com.yoga.dolbyatmos）一次性授予 DUMP 音频会话增强权限与后台白名单，依次执行以下命令并确认生效：
adb shell pm grant com.yoga.dolbyatmos android.permission.DUMP
adb shell pm grant com.yoga.dolbyatmos android.permission.POST_NOTIFICATIONS
adb shell cmd deviceidle whitelist +com.yoga.dolbyatmos
adb shell appops set com.yoga.dolbyatmos RUN_ANY_IN_BACKGROUND allow
```

### 方式 B：自己在电脑终端（PowerShell / CMD / Terminal）执行

```bash
adb shell pm grant com.yoga.dolbyatmos android.permission.DUMP
adb shell pm grant com.yoga.dolbyatmos android.permission.POST_NOTIFICATIONS
adb shell cmd deviceidle whitelist +com.yoga.dolbyatmos
adb shell appops set com.yoga.dolbyatmos RUN_ANY_IN_BACKGROUND allow
```

> 应用内也已内置该教程：打开软件 → 点击右上角**齿轮设置** → **「ADB 全应用增强授权引导」**，即可随时查看或一键复制上述命令。

---

## 二、日常后台保活建议（如 vivo / OriginOS 等国产系统）

1. 打开软件右上角 **齿轮设置** → 点击 **「应用详情(vivo电量)」** → 将后台耗电管理设为 **「允许后台高耗电」**（本应用本身不运算音频流，全部 DSP 运算由安卓底层 `AudioFlinger` 完成，日常待机耗电为 `0%`）。
2. 软件默认已开启 **「隐藏最近任务后台卡片」**（防止清后台误划掉）与 **「插耳机自动关闭音效（仅外放生效）」**。

---

## 三、核心声学与防爆音架构

1. **48kHz / 32-bit Float 纯数字测绘曲线**：1:1 复刻 `iOS 27` (`AID8008`) 20 频段响应（日常音量 `141Hz +12.5~13.6 dB` 低频谐波下潜、`656–844Hz -0.67 dB` 去闷、`1k–3.75kHz` 通透平直人声、`9k–13.9kHz` 空气感补偿）。
2. **`-9.5 dB` 苹果原厂前置无损动态余量**：对齐苹果 `audiomxd` 内部数字余量，彻底消除 `0 dBFS` 音源加低频后的宽带限幅器削顶与互调压限，完整释放鼓点弹性与人声分离度。
3. **`AUVariableEQV2` 5 锚点连续渐进等响度**：随手机每一格音量按苹果原厂 `[39.7%, 57.2%, 79.4%, 95.6%, 100%]` 连续函数平滑插值，大音量自动收敛防破音。
4. **`AUMeisterStueck` 母带动态 + 安卓 17 `0.36s` 电平探针防爆保护**：还原 `5ms / 55ms` 动态比，并在播放中途挂载或强行停止重开时，通过 `0.36 秒` 静音探针实测 `AudioFlinger` 输出电平，自动识别系统漏发音量状态并注入 `getStreamVolumeDb` 精确音量兜底，实现**零爆音、不断音**。
