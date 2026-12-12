# HMA-OSS（个人构建分支：uid -> 包名 补充补丁）

本仓库是 [`frknkrc44/HMA-OSS`](https://github.com/frknkrc44/HMA-OSS) 的 `future` 分支镜像，
只多打了一个补丁。上游文件、许可、版权声明一律保留原样（见 `LICENSE.md`、`CREDITS.md`）。

- 基线：上游 `future` = `5ccb9a7d`（比 `master` 的 `oss-179` 多 76 个提交）
- 上游：`https://github.com/frknkrc44/HMA-OSS.git`
- 本分支只做一件事：补上 UID -> 包名 这条上游还没堵住的通道

## 补丁说明

### 已加：`PmsHookUidQuery`（新增文件 + `HMAService.kt` 注册一行）

上游 `PmsHookPMN` 只 hook 了 `package_native` 对象上的 `getNamesForUids`，这是 zygote /
ActivityThread 走的路径。普通应用是通过 binder 调用 `package` 服务的，落到包管理的实现类本身，
所以下面三个入口仍然会如实回答：

| 方法 | 作用 | 上游状态 |
|---|---|---|
| `getNamesForUids(int[])` | 批量 uid -> 包名 | 只堵了 `package_native`，PM 侧没堵 |
| `getNameForUid(int)` | 单 uid -> 包名 | 完全没堵 |
| `getPackagesForUid(int)` | 单 uid -> 包名数组 | 完全没堵 |

于是检测器即使拿不到安装列表，也能靠枚举 uid 反查出「这个 uid 存在 / 属于哪个包」。
`PmsHookUidQuery` 把这三个方法在三个类上一起兜住：

- `com.android.server.pm.ComputerEngine`（进程内调用）
- `com.android.server.pm.PackageManagerService$IPackageManagerImpl`（应用 binder 调用的入口）
- `com.android.server.pm.IPackageManagerBase`（A14+ 之后实现真正所在的类）

所有返回值都走父类的 `applyPackageHidingLambda()`，因此和上游其它包查询共用同一套隐藏规则、
同一份调用方缓存和同一个过滤计数，不另起一套逻辑。

### 没加：hmaDetector 的 `checkUidPermission` / `checkPermission` 补丁

上游已经用 `PermissionManagerHook` 覆盖了这两条：

- `ActivityManagerService.checkPermissionForDevice` / `checkPermission`
- `PermissionManagerService.checkUidPermission`

并且 `HMAService` 里对 `CINNAMON_BUN`（Android 17 QPR2）之前的系统都会注册它，本机
Android 16 在覆盖范围内，所以不再重复打补丁。

### 没加：`getNamesForUids` 的重复实现

上游 `PmsHookPMN` 已覆盖 `package_native` 一侧，这里只补 PM 一侧，不去动它。

## 构建

### 方式一：GitHub Actions（推荐）

推到本仓库 `master` 即会触发 `.github/workflows/main.yml`：

1. `Actions` -> `Main` -> 最新一次运行
2. 运行结束在 `Artifacts` 里下载模块 zip（`hma_oss_zygisk-*.zip`）
3. 包内同时包含管理器 APK（`manager.apk`）

没有配置 `KEY_STORE` 等 secret 时，Gradle 会回落到 debug 签名，管理器 APK 与模块内嵌的
`manager.apk` 签名一致，可以直接配对使用。

### 方式二：本地构建

需要 JDK 21、Android SDK（`compileSdk 37`）、Gradle 9.8（wrapper 会自动下载）。

```bash
# 1. 拉代码（含子模块）
git clone --recursive https://github.com/SampleBlazkness/HMA-OSS.git
cd HMA-OSS
git checkout master

# 2. 写本地配置（不写会在配置阶段直接失败）
cat > local.properties <<'EOF'
sdk.dir=/path/to/android-sdk
EOF

# 3. 构建管理器 APK 与 Zygisk 模块
./gradlew :app:assemble :zygote:assemble

# 产物
#   app/build/outputs/apk/debug/*.apk
#   zygote/build/outputs/magisk/debug/*.zip
```

正式签名构建时，在 `local.properties` 里额外写：

```properties
officialBuild=true
fileDir=/绝对路径/key.jks
storePassword=...
keyAlias=...
keyPassword=...
```

`officialBuild=true` 会让版本名不附带 `分支名-提交号` 后缀。

## 安装

**必须先把旧的管理器 APK 卸掉再安装**，否则签名不一致，模块服务不认识管理器（服务会拒绝
状态同步，UI 上表现为一直「未激活 / 无服务」）：

```bash
adb uninstall org.frknkrc44.hma_oss
# 或者：设置 -> 应用 -> HMA-OSS -> 卸载
```

### 1. 装模块

- Magisk / KernelSU：直接刷入 `zygote/build/outputs/magisk/*/*.zip`
- KernelSU + Zygisk Next / ReZygisk：同上，刷完重启

模块目录：`/data/adb/modules/hma_oss_zygisk/`
运行状态：`/data/misc/hide_my_applist_*/`（`config.json`、`status.json`、`log/runtime.log`）

### 2. 装管理器

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

如果只有模块 zip，也可以从 zip 里取内嵌的管理器（签名一定对得上）：

```bash
unzip -o hma_oss_zygisk-*.zip manager.apk
adb install -r manager.apk
```

### 3. 验证 hook 是否真的加载

```bash
adb shell su -c 'tail -40 /data/misc/hide_my_applist_*/log/runtime.log'
```

应能看到：

```
(ZygoteEntry) ... Load hook
(HMA-Service) Hooks installed
```

并且**不应**出现：

```
Invalid hook removed: com.android.server.pm....
```

### 4. 生效与排错

- 改完作用域后需要**重启目标应用**（HMA 不允许对自身 hook，管理器自己也别勾）
- 隐藏列表里勾上要隐藏的应用，然后重启被隐藏的应用
- 用 HMA Detector / Duck Detector 复测；如果仍报 uid 泄漏，先看 `runtime.log` 里
  `PmsHookUidQuery` 有没有 `query from ...` 记录，没有就说明该设备的 PM 实现类名和上面三个不一样，
  需要在 `PmsHookUidQuery.kt` 的 `UID_QUERY_CLASSES` 里补上实际类名

## 免责

仅供学习与研究使用，请勿用于任何违反当地法律法规的用途。原始项目版权归
[`frknkrc44`](https://github.com/frknkrc44) 所有，许可条款见 `LICENSE.md`。
