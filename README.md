# 松果 SONG

Android 原生多音源音乐播放器，基于 Kotlin、Jetpack Compose、Backdrop 实时液态玻璃与 Media3 构建，支持 Android 8.0（API 26）及以上系统。

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84.svg)](#下载与安装)
[![Release](https://img.shields.io/badge/Release-v1.0.27-FF6B4A.svg)](../../releases)

---

## 重要声明与收费防骗提示

使用或研究本仓库代码前，请先阅读以下说明：

1. **仅供学习与技术交流**：本仓库及程序为个人开源项目，仅用于学习与技术交流，不是任何音乐平台的官方客户端，也不隶属于任何音乐平台或公司。
2. **不提供音频资源**：本项目不存储、不提供、不分发任何音频文件或曲库资源。
3. **不破解会员与付费限制**：本软件不内置任何破解会员、绕过付费或盗版下载功能；播放、歌单、收藏与歌词均依赖你本人的平台账号权益或本地音频文件。请遵守各平台的服务条款与版权规则。
4. **全部数据仅存本机**：你的账号会话、聆听记录、歌单收藏与个人设置均仅保存在本地设备，本项目不搭建任何收集用户数据的远程服务器。
5. **免费开源 · 防骗提示**：本项目基于 GNU GPL-3.0 协议完全免费开源，**没有任何付费版、VIP 破解版、激活码或付费群**。任何渠道收费售卖、打包倒卖、付费解锁或假借本项目名义收费的行为均非本人所为，请勿上当受骗。

---

## 主要功能

- **实时液态玻璃界面**：底栏、迷你播放条、搜索胶囊、顶栏圆钮与歌曲菜单均采用实时折射玻璃效果，适配高刷屏滑动。
- **四页导航 + 单账号切换圆钮**：底部为主页、音乐库、藏馆、设置四页，支持左右滑切；右侧单账号圆钮用于切换音源与登录，切换浏览音源时不会打断当前播放。
- **每日推荐 3D CD 唱片架**：左右滑动翻阅 3D 专辑唱片，上滑查看歌曲列表。
- **歌单封面拼图背景**：歌单、榜单与歌手页顶部呈现封面拼图波浪入场，长列表滚动流畅。
- **沉浸舞台与逐字歌词**：从播放页或星月入口进入，由本地 PCM 音频驱动粒子舞台与逐字歌词。
- **时光藏馆**：本地记录的 10 周封面日历墙与聆听曲线，支持点击日期查看当天曲目及切换「分钟 / 首数」曲线。
- **开放插件管理**：在「设置 → 插件管理」中可按 MyGo 云音乐插件规范自行导入插件（本仓库与公开安装包**不内置**任何第三方插件）。
- **本地加密备份与恢复**：可将本机聆听记录与配置加密导出为本地备份文件，随时恢复。
- **首次分页面操作引导**：首次进入各界面时以彩色光圈与液态玻璃卡片提示隐性手势与快捷操作，可随时跳过或在「设置 → 使用声明」中重置。

---

## 下载与安装

前往本仓库 [Releases](../../releases) 页面下载最新正式安装包 `SONG-v1.0.27.apk` 安装即可（最低要求 Android 8.0 / API 26）。

- 公开安装包由正式证书签名，不含任何私有账号凭据、不预装第三方插件、不含广告或统计 SDK。
- 软件内「设置 → 使用声明」与首次安装打开弹窗中均内置完整声明说明。

---

## 本地构建

本仓库为标准 Android Gradle 工程，无需私有配置即可直接编译 Debug 包：

```bash
# 在仓库根目录创建 local.properties 指定本地 Android SDK 路径（或用 Android Studio 打开自动生成）
# sdk.dir=/path/to/Android/Sdk

# 运行单元测试
./gradlew :app:testBenchmarkUnitTest

# 编译 Debug 安装包
./gradlew :app:assembleDebug
```

如需自行签名构建 Release 包，可在本地创建 `.private/signing/keystore.properties`（已被 `.gitignore` 忽略，请勿提交）：

```properties
storeFile=your-release.keystore
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

随后运行 `./gradlew :app:assembleRelease`。

---

## 开源引用与致谢

完整第三方许可与声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)：

- **沉浸页视觉与逐字歌词**：引用并适配自 **[Mineradio](https://github.com/XxHuberrr/Mineradio)**（GPL-3.0-only），保留完整上游声明与许可证（见 `app/src/main/assets/emily/licenses/`）。
- **插件管理体系**：引用并兼容 **MyGo 云音乐** 插件规范与运行时接口，由本项目提供独立 Android 宿主实现；本仓库与公开包不捆绑任何第三方平台插件。
- **实时液态玻璃**：基于 [Kyant0/Backdrop](https://github.com/Kyant0/AndroidLiquidGlass) 与 `Shapes`（Apache-2.0）。
- **基础组件**：AndroidX Media3 (ExoPlayer)、Jetpack Compose、Coil 3、OkHttp、Retrofit、Room、Hilt、DataStore、Three.js (MIT)、music-tempo (MIT)、ZXing、OpenCC4J 等。

---

## 开源协议

本项目基于 **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)** 开源发布。

任何基于本项目的修改、二次封装或分发（含换皮、重新打包）均须遵守 GPL-3.0 协议：必须同样以 GPL-3.0 协议公开修改后的完整源码，并保留原始版权声明与全部第三方归属说明，禁止违背 GPL-3.0 义务闭源售卖。
