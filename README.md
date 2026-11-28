<p align="center"><img src="screenshots/icon.png" width="112" height="112" alt="CatTV" /></p>

<h2 align="center">CatTV</h2>

<p align="center">
  为电视盒子打造的直播聚合客户端 · 斗鱼 / 虎牙 / 抖音 / B站（非官方）
</p>

<p align="center">
  <a href="https://github.com/lhp462/CatTV/releases/latest"><img src="https://img.shields.io/github/v/release/lhp462/CatTV?label=%E4%B8%8B%E8%BD%BD&color=B6EE52&labelColor=121720" alt="Release" /></a>
  <a href="https://github.com/lhp462/CatTV/actions/workflows/build.yml"><img src="https://github.com/lhp462/CatTV/actions/workflows/build.yml/badge.svg" alt="Build" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-B6EE52?labelColor=121720" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Android%20TV-%E9%81%A5%E6%8E%A7%E5%99%A8%E5%8F%8B%E5%A5%BD-B6EE52?labelColor=121720" alt="Android TV" />
  <img src="https://img.shields.io/badge/Kotlin-Compose%20Multiplatform-B6EE52?labelColor=121720" alt="Kotlin" />
</p>

<p align="center"><img src="screenshots/tv_home.jpg" width="860" alt="CatTV 首页" /></p>

---

## ✨ 特性

### 📺 为电视而生的界面
- **遥控器优先**：所有页面都可以只用方向键 + OK + 返回操作，焦点有清晰的白色描边和轻微放大，3 米外也能一眼看到
- **可展开侧边栏**：平时只显示图标，不占内容区；焦点移到左侧时自动展开显示文字，移回内容区自动收起
- **海报式卡片**：封面、直播状态、人气、平台标识一目了然，标题和主播信息放在卡片下方，不遮挡画面
- **快捷菜单**：在卡片上 **长按 OK** 或按 **菜单键**，就能直接观看、关注、置顶、排序或取消关注
- **深色 / 浅色主题**，默认深色，适合客厅观看

### ⚡ 低端盒子也流畅
- 针对 Amlogic S905X4 等入门级电视芯片做过实机调优：没有焦点的卡片会缓存成贴图，侧边栏展开时内容不重新排版、只改变显示范围，减少每帧的绘制量
- 帧率优先的播放策略：优先选择 60fps 线路，硬件解码 HEVC / AV1（设备支持时），支持隧道播放
- 直播追帧：根据缓冲自动微调播放速度，延迟低、不卡顿
- 弹幕按 60fps 渲染，支持关键词屏蔽、字号 / 透明度 / 显示区域调节

### 🧩 功能
- **四大平台**：斗鱼 / 虎牙 / 抖音 / B站 直播
- **分区浏览**：一级分类标签 + 二级分区，可收藏常用分区
- **关注管理**：一键关注 / 取消关注，首页置顶、排序，按平台筛选
- **搜索**：按平台搜索主播 / 直播间，支持直接输入房间号跳转
- **清晰度 / 线路切换**，B站、斗鱼支持登录（斗鱼可扫码）
- **多端同步**：手机和电视之间通过局域网自动发现、扫码或手动输入地址，一键导入关注列表、收藏分区和屏蔽词
- **应用内更新**：每次启动自动检查 GitHub Releases 新版本，在「设置」里查看更新日志并一键下载安装（含 SHA-256 校验）

## 📸 截图

| 我的关注 | 分区浏览 |
| :---: | :---: |
| <img src="screenshots/tv_home.jpg" width="420" alt="我的关注" /> | <img src="screenshots/tv_catalog.jpg" width="420" alt="分区浏览" /> |
| **展开的侧边栏** | **卡片快捷菜单** |
| <img src="screenshots/tv_rail.jpg" width="420" alt="侧边栏" /> | <img src="screenshots/tv_quickmenu.jpg" width="420" alt="快捷菜单" /> |
| **多端同步** | |
| <img src="screenshots/tv_sync.jpg" width="420" alt="多端同步" /> | |

## 📥 安装

1. 在 [Releases](https://github.com/lhp462/CatTV/releases/latest) 下载最新的 `CatTV-vX.Y.Z.apk`
2. 用 U 盘、局域网文件管理器或 ADB 安装到电视盒子 / 手机：
   ```bash
   adb connect <盒子IP>:5555
   adb install -r CatTV-v1.0.0.apk
   ```
3. 在电视桌面的应用列表里打开 **CatTV**

> 系统要求：Android 8.0（API 26）及以上，电视和手机通用。

## 🎮 遥控器操作

| 按键 | 作用 |
| --- | --- |
| 方向键 | 移动焦点；在内容区最左侧按 ← 进入侧边栏 |
| OK | 打开直播间 / 确认 |
| 长按 OK / 菜单键 | 卡片快捷菜单（观看、关注、置顶、排序） |
| 返回 | 返回上一级；在内容区按返回会跳到侧边栏，在「我的关注」上连按两次退出 |
| 播放时 OK / ↑ / ← / → / 菜单键 | 呼出播放控制栏：清晰度、线路、弹幕设置 |
| 播放时 ↓ | 打开频道列表，快速切换到其他关注的直播间 |
| 频道 + / 频道 −（PageUp / PageDown） | 播放时直接切换上一个 / 下一个直播间 |

## 🛠️ 自行编译

环境：JDK 17、Android SDK（compileSdk 36）。

```bash
git clone https://github.com/lhp462/CatTV.git
cd CatTV
./gradlew :androidApp:assembleRelease
# 产物：androidApp/build/outputs/apk/release/androidApp-release.apk
```

使用自己的签名：复制 `androidApp/keystore.properties.example` 为 `androidApp/keystore.properties` 并填写密钥信息；没有这个文件时会使用 debug 签名。

### GitHub Actions 自动构建

[`.github/workflows/build.yml`](.github/workflows/build.yml)：

- 推送到 `main` 或提交 PR：自动编译 release APK，可在 Actions 运行页面的 Artifacts 里下载
- 推送 `v*` 标签（如 `git tag v1.0.1 && git push origin v1.0.1`）：编译后自动创建 GitHub Release 并上传 APK；如果存在 `.github/release-notes/<标签>.md`，会用它作为发布说明
- 签名：在仓库 Settings → Secrets and variables → Actions 中配置 `KEYSTORE_BASE64`（jks 文件的 base64）、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`，保证每个版本签名一致、可以覆盖升级

### 项目结构

```
CatTV
├── androidApp/                 # Android 应用壳（Activity、图标、横幅）
└── shared/
    └── src/
        ├── commonMain/kotlin/cattv/
        │   ├── ui/             # Compose 界面：侧边栏、首页、分区、搜索、播放器 OSD
        │   ├── theme/          # 配色、字体、CatTvTheme
        │   ├── state/          # 应用状态
        │   └── sync/           # 局域网同步协议
        └── androidMain/kotlin/cattv/
            ├── platform/       # 斗鱼 / 虎牙 / 抖音 / B站 接口、签名与弹幕
            └── ui/player/      # Media3（ExoPlayer）播放器
```

技术栈：Kotlin 2.0 · Compose Multiplatform · Media3 ExoPlayer · Ktor / OkHttp · Coil

## ⚠️ 声明

- 本项目仅用于学习与技术交流，请勿用于商业用途
- 播放内容与相关数据来自第三方平台公开接口，版权归各平台及主播所有，接口可能随平台变更而失效
- 本项目与斗鱼、虎牙、抖音、哔哩哔哩官方无任何关系
