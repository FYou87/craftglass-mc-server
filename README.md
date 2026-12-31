# CraftGlass MC Server

> 在 Android 手机上直接运行原生 **Minecraft Java Edition** 服务端 —— 融合 **Liquid Glass** 液态玻璃质感、内置整合包市场、国内镜像加速与离线开服体验。

## 核心特性

- **原生 Android Bionic JRE 17 & JRE 21 运行时**
  - 自动匹配设备架构（`arm64-v8a` / `armeabi-v7a` / `x86_64`）与游戏版本所需的 Java 版本（MC ≤ 1.20.4 使用 Java 17，MC ≥ 1.20.5 / 26.x 使用 Java 21）。
  - 针对 Android 10–15 W^X SELinux 限制配置 `targetSdk = 28`，并兼容现代 ARM64 设备指针标签（Pointer Tagging / TBI）与 `LD_LIBRARY_PATH` 环境。
  - 支持一键在线下载安装、本地 `.tar.xz` / `.tar.gz` / `.zip` 导入与二进制自检验证。
- **整合包市场与一键部署**
  - 接入 **Modrinth** 服务端整合包生态（热门整合包、性能优化、冒险 RPG、科技工业、轻量化联机等分类筛选）以及 **Paper (Fill v3) / Purpur / Fabric / Forge / NeoForge / Vanilla** 服务端核心目录。
  - 自动过滤仅客户端 Mod（`env.server == "unsupported"`），支持 Forge / NeoForge 离线预载与 `--installServer` 自动解析 `unix_args.txt`。
  - 支持本地 SAF 导入 `.mrpack`、`.zip` 服务端打包与独立 `.jar` 核心。
- **国内镜像与网络容错**
  - 内置 **MCIM**（Modrinth API & CDN）、**BMCLAPI**（Mojang / Fabric / Forge / NeoForge）以及 GitHub 代理镜像（`gh-proxy.com` / `ghproxy.net` / `ghfast.top` / 自定义镜像前缀），异常时自动回退官方源。
  - IPv4 优先与 DoH 容错解析、HTTP Range 断点续传与 SHA-1 / SHA-256 / SHA-512 完整性校验。
- **公网联机与自定义内网穿透服务商**
  - **公网 IPv6 直连**：自动识别当前网络的全球单播 IPv6 地址（过滤链路本地 / ULA / 回环地址），在服务端首页、控制台与设置页提供 `[IPv6]:端口` 一键复制。
  - **多引擎内网穿透**：100% 由用户自主配置（无任何硬编码节点或密钥），支持 **标准 FRP (`frpc` TOML/INI)**、**FRP 参数模式（SakuraFrp / OpenFrp 等）**、**自建 NPS (`npc`)** 以及 **自定义穿透服务商**（支持直链下载或本地 SAF 导入二进制程序，启动参数支持 `{local_port}` / `{server_addr}` / `{server_port}` / `{remote_port}` / `{token}` 占位符）。
  - 内置 `frpc` 与 `npc` 客户端一键下载（支持国内镜像加速与自动回退）、DNS 预解析防 Android Go 静态二进制查表失败、自动跟随服务端端口、随服自启、实时穿透日志查看与前台通知展示公网地址。
- **实时控制台与服务端管理**
  - 前台保活服务（WakeLock / WifiLock + 实时状态通知 + 一键停止）、实时日志过滤与高亮、快捷指令条与 `server.properties` 可视化编辑。
  - Mod / 插件列表管理（`.jar` / `.jar.disabled` 一键启停与本地导入）、存档 / 整服 ZIP 一键备份与分享。
- **Liquid Glass 120Hz 液态玻璃交互**
  - 基于 AGSL `RuntimeShader`（Android 13+）与零分配 Canvas 回退方案（Android 8–12），针对 120Hz 高刷屏优化：
    - 预切换渐进式波纹扫屏明暗主题过渡（无中段卡顿）。
    - 底部液态玻璃导航栏双缓冲纹理缓存与 VSYNC 弹簧节奏控制。
    - 整合包列表零重排可折叠顶栏、Quick-Return 回弹与一键置顶。
- **应用内自动更新**
  - 启动自动检测与手动检查 GitHub Releases 新版本，支持国内镜像加速下载、SHA-256 校验与系统安装器一键拉起更新。

---

## 环境要求

- **Android 系统**：Android 8.0+（API 26+），推荐 ARM64 设备、6GB 及以上运行内存。
- **本地构建环境**：
  - JDK 17（`JAVA_HOME`）
  - Android SDK（`compileSdk = 34`，`build-tools;34.0.0`）

---

## 本地构建

1. 克隆仓库并配置 `local.properties`（指向本机 Android SDK 路径）：

   ```properties
   sdk.dir=/path/to/Android/Sdk
   ```

2. 编译 Debug APK 并运行单元测试：

   ```bash
   # Windows PowerShell
   .\gradlew.bat :liquidglass:assembleDebug :app:assembleDebug :app:testDebugUnitTest --no-daemon

   # macOS / Linux
   ./gradlew :liquidglass:assembleDebug :app:assembleDebug :app:testDebugUnitTest --no-daemon
   ```

3. 构建产物路径：
   - Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
   - Release APK：`app/build/outputs/apk/release/app-release.apk`

4. 自定义版本号构建：

   ```bash
   ./gradlew :app:assembleRelease -PappVersionName=1.0.1 --no-daemon
   ```

---

## 发布新版本（GitHub Actions 自动构建）

仓库内置 `.github/workflows/release.yml`，推送形如 `v*` 的标签即可自动运行单元测试、构建 APK、生成 `.sha256` 校验文件并发布 GitHub Release，供客户端应用内自动更新检测到：

```bash
git tag v1.0.1
git push origin v1.0.1
```

也可以在 GitHub Actions 页面手动触发 `Release APK`（`workflow_dispatch`）并填入版本号。

---

## 致谢与开源许可

- Liquid Glass 视觉组件库衍生并深度优化自 **[wukuaiwu-zero/liquidglass](https://github.com/wukuaiwu-zero/liquidglass)**（MIT License）。
- Android Bionic OpenJDK JRE 构建来自 **AngelAuraMC** 与 **PojavLauncherTeam** 开源社区。
- 整合包与服务端元数据接口致谢 **Modrinth**、**PaperMC**、**PurpurMC**、**FabricMC**、**Minecraft Forge**、**NeoForged**、**MCIM** 与 **BMCLAPI**。
- 内网穿透客户端二进制支持来自 **[fatedier/frp](https://github.com/fatedier/frp)** 与 **[djylb/nps](https://github.com/djylb/nps)** 开源项目。
