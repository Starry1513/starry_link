# 群星链接（Starry Link Android）AI 开发与接管说明

本仓库是 Android 端「群星链接」（包名 `com.starry.link`），同时包含群星面板 WebView 入口（`com.starry.hub` 包下的类）、兼容 KDE Connect 协议的星链长连接（`LinkManager` / `LinkService`），以及**「群星 · 星链控制」无障碍服务（`Ctl.java`）**。

---

## 一、关键源码结构

- `src/com/starry/link/core/`：纯 Java 星链核心协议（UDP 广播发现、TLS 双向证书配对、KDE Connect 行分隔 JSON 包收发、`Json.java` 轻量解析器）。
- `src/com/starry/link/android/LinkService.java`：前台常驻连接服务，处理剪贴板、通知（`NotifListener.java`）、传文件、聊天、使用记录上报（`starry.usage`）、电脑命令与 `starry.ctl.request` 分发，以及每 5 分钟无障碍自愈巡检。
- `src/com/starry/link/android/Ctl.java`：**「群星 · 星链控制」无障碍服务**，提供控件树读取、按文字点击、输入、系统按键、滑动手势、拉起应用与无障碍截屏。
- `src/com/starry/hub/`：全屏打开电脑群星中台面板（UA 附加 `StarryHubAndroid/1.0`，注入 `StarryNative` 桥接）+ 后台信标（`Beacon.java`）。

---

## 二、星链控制（`Ctl.java`）双入口与协议

电脑中台（`constellation/adapters/link/ctl.js`）按 **① 星链包 → ② ADB 抽象套接字 → ③ 原生 ADB 命令** 的顺序调用手机：

### 1. 入口 ①：星链协议包（免 ADB，局域网 / Tailscale 通用）
- **请求**：`type = "starry.ctl.request"`，`body = { "rid": "<随机ID>", "op": "<操作>", "args": { ... } }`
- **响应**：`type = "starry.ctl"`，`body = { "rid": "<同请求>", "ok": true, "result": ... }` 或 `{ "rid": "...", "ok": false, "error": "..." }`

### 2. 入口 ②：本机抽象套接字 `localabstract:starry_ctl`（供无线 ADB 转发）
- `Ctl.onServiceConnected()` 启动 `new LocalServerSocket("starry_ctl")`。
- **UID 安全校验**：`s.getPeerCredentials().getUid()` 仅允许 `0`（root）、`2000`（adb shell）和本应用自身 UID，拒绝手机上其他第三方应用连接。
- **格式**：单行 JSON 请求 `{"op":"...","args":{...}}\n` → 单行 JSON 响应 `{"ok":true,"result":...}\n`。

### 3. 支持的 `op` 操作
- `info`：`{}` → `{ w, h, pkg, sdk }`
- `ui`：`{ all?: false }` → `{ pkg, nodes: [{ text?, desc?, id?, cls?, b: [l,t,r,b], f?: "cesXxfs" }] }`（最多 600 个可见节点）
- `tap`：`{ text?, id?, desc?, exact?: false, index?: 0, long?: false }` 或 `{ x, y, long?: false }`（控件自身及父级不可点时自动退回中心坐标手势点击）
- `input`：`{ value, text?, id?, desc?, append?: false, enter?: false }`（`ACTION_SET_TEXT` 支持任意中英文；Android 11+ 支持 `enter: true`）
- `key`：`{ key: "back"|"home"|"recents"|"notifications"|"quick"|"power"|"lock" }`
- `swipe`：`{ x1, y1, x2, y2, ms?: 300 }`
- `open`：`{ pkg }`
- `shot`：`{ width?: 720 }` → Base64 JPEG（Android 11+ `takeScreenshot`，两次调用需间隔约 1 秒）

---

## 三、无障碍自愈机制（`Ctl.heal`）

Android 系统在无障碍服务被杀两次后会将其标为「崩溃」不再绑定：
1. 电脑端首次通过 ADB 执行 `ctl.enable` 时，会授予 `pm grant com.starry.link android.permission.WRITE_SECURE_SETTINGS`。
2. `LinkService.boot()` 启动守护线程（开机 15 秒后及之后每 5 分钟）调用 `Ctl.heal(this)`：若 `Ctl.inst == null`、具备 `WRITE_SECURE_SETTINGS` 权限且 `enabled_accessibility_services` 中原本包含本服务（非用户主动关闭），则将其从列表中移除、等待 800ms 后重新写回，触发系统重新绑定。

---

## 四、无 Gradle 编译与安装约束

本工程使用极速命令行构建链：`javac --release 8` → `dalvik-exchange (dx)` → `aapt` → `zipalign` → `apksigner`。

1. **严禁使用 Lambda 与方法引用**：因为 `dx` 处理 Java 8 字节码时不支持 `invokedynamic`，**所有回调必须写成匿名内部类（`new Runnable() { ... }`）**。
2. **PC 端编译（WSL / Linux / Git Bash）**：
   ```bash
   ./build.sh
   ```
   默认使用 `../../starry_hub_android/libs/android-34.jar` 与 `../../starry_wallpaper/debug.keystore`（可通过环境变量 `AJ=... KS=...` 覆盖），产物为 `StarryLink.apk`。
3. **平板 Termux 编译**：
   ```sh
   sh build-termux.sh /path/to/android-34.jar /path/to/debug.keystore
   ```
4. **发布与覆盖安装**：
   - 发新版时同步递增 `AndroidManifest.xml` 中的 `android:versionCode` 与 `android:versionName`。
   - 将生成的 APK 拷为 `../StarryLink_vXXX.apk`，即可在电脑群星面板「无线 ADB → 各设备的群星 App」中一键检测并覆盖更新到所有手机/平板（或直接 `adb install -r StarryLink.apk`）。
   - `*.apk`、`*.keystore`、`build/` 已由 `.gitignore` 排除，切勿提交签名密钥。
