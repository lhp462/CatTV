<div align="center">

<img src="screenshots/icon.png" width="108" height="108" alt="CatTV Logo" />

# CatTV

**专为 Android TV 与客厅大屏打造的轻量级多平台直播聚合客户端**

斗鱼 · 虎牙 · 抖音 · 哔哩哔哩（非官方）

<p>
  <a href="https://github.com/lhp462/CatTV/releases/latest">
    <img src="https://img.shields.io/github/v/release/lhp462/CatTV?style=flat-square&label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&color=B6EE52&labelColor=121720" alt="Latest Release" />
  </a>
  <a href="https://github.com/lhp462/CatTV/actions/workflows/build.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/lhp462/CatTV/build.yml?style=flat-square&label=%E6%9E%84%E5%BB%BA%E7%8A%B6%E6%80%81&labelColor=121720" alt="Build Status" />
  </a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-B6EE52?style=flat-square&labelColor=121720" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Android%20TV-%E9%81%A5%E6%8E%A7%E5%99%A8%E4%BC%98%E5%85%88-B6EE52?style=flat-square&labelColor=121720" alt="Android TV" />
  <img src="https://img.shields.io/badge/Kotlin-Compose%20Multiplatform-B6EE52?style=flat-square&labelColor=121720" alt="Kotlin" />
</p>

<p>
  <a href="#preview">界面预览</a> &nbsp;·&nbsp;
  <a href="#features">核心特性</a> &nbsp;·&nbsp;
  <a href="#platforms">平台支持</a> &nbsp;·&nbsp;
  <a href="#install">安装与更新</a> &nbsp;·&nbsp;
  <a href="#remote">遥控器操作</a> &nbsp;·&nbsp;
  <a href="#build">自行编译</a>
</p>

<br />

<img src="screenshots/tv_home.jpg" width="880" alt="CatTV 我的关注首页" />

</div>

---

<a id="features"></a>

## ✨ 核心特性

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>📺 为客厅大屏重构的视觉与交互</h3>
      <ul>
        <li><b>全遥控器操作</b>：方向键、OK、菜单键与返回键覆盖全部流程，焦点采用高对比度白色描边与微抬升动效，3 米外一目了然。</li>
        <li><b>悬停展开侧边栏</b>：日常仅占窄条图标区，焦点移入时以浮层展开文字与分组，内容区零抖动、不重排。</li>
        <li><b>海报式卡片与快捷菜单</b>：封面与标题分离不遮挡画面；卡片上长按 OK 或按菜单键可快速观看、关注、置顶或排序。</li>
        <li><b>深色 / 浅色双主题</b>：默认深色影院色调，长时间在客厅大屏观看更柔和护眼。</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <h3>⚡ 多机型芯片兼容与流畅播放</h3>
      <ul>
        <li><b>电视浏览</b>：自动模式在 32 位盒子和低刷新率电视上使用静态卡片焦点。选择「画质优先」并开启动画可恢复缩放动效。</li>
        <li><b>多品牌色彩防过曝</b>：自动识别芯片家族——TCL / 雷鸟 / 海信 / 小米等 MStar/MTK 电视默认启用 GPU 标准 sRGB 防过曝渲染，Amlogic 等盒端保持零拷贝 <code>SurfaceView</code> 60fps 直出，也可在设置与播控面板随时切换。</li>
        <li><b>高帧率优先播放</b>：基于 Media3（ExoPlayer），优先 60fps 线路、HEVC / AV1 硬解、杜比解码器防误选与低延迟追帧。</li>
        <li><b>自适应弹幕</b>：支持关键词屏蔽，字号、透明度与显示区域均可自由调节。</li>
      </ul>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>🔄 局域网免输入多端同步</h3>
      <ul>
        <li>支持 <b>mDNS 局域网自动发现</b>、<b>扫码导入</b> 与手动输入 IP 地址三种方式。</li>
        <li>手机、平板、电视之间增量同步关注主播、收藏分区与弹幕屏蔽词，换设备无需重新配置。</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <h3>🚀 自动检查更新 &amp; 一键升级</h3>
      <ul>
        <li>每次启动自动静默查询 GitHub Releases，有新版本时在「设置」显示提示红点，不打断正常观看。</li>
        <li>在「设置」中可直接查看更新日志、后台下载安装包并校验 <b>SHA-256</b>，完成后点击「立即安装」调起系统安装器。</li>
      </ul>
    </td>
  </tr>
</table>

---

<a id="preview"></a>

## 📸 界面预览

<table>
  <tr>
    <td align="center" width="50%">
      <img src="screenshots/tv_home.jpg" alt="我的关注" />
      <br />
      <sub><b>我的关注</b> · 多平台在播聚合与按平台筛选</sub>
    </td>
    <td align="center" width="50%">
      <img src="screenshots/tv_catalog.jpg" alt="分区浏览" />
      <br />
      <sub><b>分区浏览</b> · 一级分类标签 + 二级分区与常用收藏</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="screenshots/tv_rail.jpg" alt="侧边导航栏" />
      <br />
      <sub><b>悬停展开侧边栏</b> · 浮层展开与渐变遮罩，内容区零重排</sub>
    </td>
    <td align="center" width="50%">
      <img src="screenshots/tv_quickmenu.jpg" alt="快捷菜单" />
      <br />
      <sub><b>卡片快捷菜单</b> · 长按 OK 或菜单键快速操作</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="screenshots/tv_sync.jpg" alt="多端同步" />
      <br />
      <sub><b>多端同步</b> · 局域网自动发现 / 扫码 / 手动导入</sub>
    </td>
    <td align="center" width="50%">
      <img src="screenshots/tv_settings.jpg" alt="设置与更新" />
      <br />
      <sub><b>设置与应用更新</b> · 自动检测新版、外观与播放偏好管理</sub>
    </td>
  </tr>
</table>

---

<a id="platforms"></a>

## 🧩 平台支持

| 平台 | 分区浏览 | 直播播放 | 实时弹幕 | 清晰度 / 线路切换 | 搜索 & 房间号直达 | 账号登录 |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| **斗鱼** | ✅ | ✅ | ✅ | ✅ | ✅ | ✅（支持扫码） |
| **虎牙** | ✅ | ✅ | ✅ | ✅ | ✅ | — |
| **抖音** | ✅ | ✅ | ✅ | ✅ | ✅ | — |
| **哔哩哔哩** | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |

---

<a id="install"></a>

## 📥 安装与更新

> **系统要求**：Android 8.0（API 26）及以上，电视盒子与手机均支持（自动适配大屏与触控界面）。

1. 前往 [**Releases**](https://github.com/lhp462/CatTV/releases/latest) 页面下载最新的 `CatTV-vX.Y.Z.apk`。
2. 通过 U 盘、局域网文件管理器，或使用 ADB 安装到电视盒子：
   ```bash
   adb connect <盒子IP>:5555
   adb install -r CatTV-vX.Y.Z.apk
   ```
3. 安装完成后，在电视桌面打开 **CatTV** 即可使用。
4. **后续升级**：应用每次启动都会自动检查更新；看到「设置」提示新版本后，直接进入 **设置 → 关于与更新 → 应用更新** 下载安装包，下载完成后点击「立即安装」。

---

<a id="remote"></a>

## 🎮 遥控器操作

| 场景 | 按键 | 说明 |
| :--- | :--- | :--- |
| **全局浏览** | <kbd>↑</kbd> <kbd>↓</kbd> <kbd>←</kbd> <kbd>→</kbd> | 移动焦点；在内容区最左侧按 <kbd>←</kbd> 展开侧边栏 |
| **全局浏览** | <kbd>OK</kbd> | 进入直播间 / 确认选中项 |
| **主播卡片** | 长按 <kbd>OK</kbd> 或 <kbd>菜单</kbd> | 打开快捷菜单（观看、关注 / 取关、置顶、排序） |
| **返回导航** | <kbd>返回</kbd> | 返回上一级；在内容区按返回快速聚焦侧边栏；在「我的关注」连按两次退出 |
| **播放界面** | <kbd>OK</kbd> / <kbd>↑</kbd> / <kbd>←</kbd> / <kbd>→</kbd> / <kbd>菜单</kbd> | 呼出播放控制栏（清晰度、线路、弹幕与画质设置） |
| **播放界面** | <kbd>↓</kbd> | 多频道时呼出当前筛选的频道列表，单频道时呼出播控 |
| **播放界面** | <kbd>CH+</kbd> / <kbd>CH-</kbd>（<kbd>PageUp</kbd> / <kbd>PageDown</kbd>） | 直接切换上一个 / 下一个直播间 |

---

<a id="build"></a>

## 🛠️ 自行编译

<details>
<summary><b>展开查看本地编译、签名配置与项目架构</b></summary>

### 环境要求
- JDK 17
- Android SDK（`compileSdk = 36`）

### 编译 Release APK

```bash
git clone https://github.com/lhp462/CatTV.git
cd CatTV
./gradlew :androidApp:assembleRelease
```

编译产物位于：`androidApp/build/outputs/apk/release/androidApp-release.apk`。

### 自定义签名（可选）
复制 `androidApp/keystore.properties.example` 为 `androidApp/keystore.properties` 并填入你的密钥信息；未配置时自动使用 debug 签名。

### GitHub Actions 自动构建与发布
项目内置 [`.github/workflows/build.yml`](.github/workflows/build.yml)：
- 推送到 `main` 或提交 PR 时自动构建 APK 并上传至 Actions Artifacts。
- 推送 `v*` 标签（如 `git tag -a v1.2.0 -m "CatTV v1.2.0" && git push origin v1.2.0`）时自动发布 GitHub Release 并附带 SHA-256 校验值；若存在 `.github/release-notes/<标签>.md` 会自动作为发布说明。
- 在仓库 **Settings → Secrets and variables → Actions** 中配置 `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD` 即可启用固定正式签名。

### 项目结构

```text
CatTV/
├── androidApp/                 # Android 入口、应用图标、TV 横幅与 FileProvider 配置
└── shared/
    └── src/
        ├── commonMain/kotlin/cattv/
        │   ├── ui/             # Compose 界面：侧边栏、首页、分区、搜索、同步、设置、播放器 OSD
        │   ├── theme/          # 色彩系统、排版与 CatTvTheme
        │   ├── state/          # 全局状态与持久化接口
        │   ├── sync/           # 局域网多端同步协议
        │   └── update/         # GitHub Releases 更新状态机与版本比对
        └── androidMain/kotlin/cattv/
            ├── platform/       # 斗鱼 / 虎牙 / 抖音 / B站 直播解析、签名与弹幕客户端
            ├── ui/player/      # Media3（ExoPlayer）播放引擎与帧率优化
            └── update/         # OkHttp 下载、SHA-256 校验与系统安装器调用
```

**技术栈**：Kotlin 2.0 · Compose Multiplatform · Android Media3 (ExoPlayer) · Ktor · OkHttp · Coil · ZXing

</details>

---

## ⚠️ 免责声明

- 本项目仅供个人学习与技术交流使用，请勿用于任何商业用途。
- 应用内展示的直播流、封面与弹幕等数据均来自第三方平台公开接口，版权归对应平台与主播所有，相关接口可能随平台策略调整而失效。
- 本项目为非官方客户端，与斗鱼、虎牙、抖音、哔哩哔哩官方无任何关联。

## v1.6.0 设置与性能验证

参见 [v1.6.0 更新说明](.github/release-notes/v1.6.0.md)。在「设置 → 性能与存储」可以调整运行模式、清理图片缓存、管理最近观看。在「设置 → 播放与画质」可以开启播放诊断。

开启画质和线路记忆后，播放器会在手动切换并显示首帧后保存选择。自动降档只影响本次播放。最近观看和搜索历史独立保存在本机，不参与 Android 备份或设备迁移。长按最近观看中的卡片可移除单条记录。

### 真机对照测试

在同一设备、同一网络条件下分别测量两个版本。使用 `adb devices` 确认设备已授权，多台设备时添加 `-Serial 设备序列号`。脚本不安装应用。启动场景会停止并重新启动 CatTV，浏览和换台场景会向前台的 CatTV 发送遥控器按键。请在测试设备空闲时运行。

```powershell
# 冷启动，采集 Android Activity TotalTime
./tools/Measure-CatTV.ps1 -Scenario Startup -Repeat 5
# 在平台列表首行卡片开始，向下再向上浏览
./tools/Measure-CatTV.ps1 -Scenario Browse -Repeat 12
# 单独测试长按事件，按键之间至少等待 250 毫秒
./tools/Measure-CatTV.ps1 -Scenario Browse -Repeat 8 -LongPress -BrowseDelayMs 250
# 从多频道播放列表进入直播间后连续换台
./tools/Measure-CatTV.ps1 -Scenario Channel -Repeat 5
# 不发送按键，持续观察播放状态
./tools/Measure-CatTV.ps1 -Scenario Observe -Seconds 7200
```

每次运行把设备信息、界面绘制统计和内存快照写入 `build/benchmarks/`。浏览和换台时，`keys.csv` 记录主机发送时间、相邻指令间隔和 ADB 命令耗时，间隔包含前台校验。启动耗时不代表直播首帧时间。`gfxinfo` 统计应用界面帧，视频掉帧请看播放诊断。对照测试时保持相同清晰度、线路、画质增强与弹幕设置。
