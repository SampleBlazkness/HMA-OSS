# HMA-OSS（个人构建：future 基线 + uidhide / hmaDetector 补漏）

基线：上游 `future` = `5ccb9a7d`（含 `master` 全部内容，另多 76 个提交）。
只加一个 hook 文件 `PmsHookUidLeak.kt`（外加 `HMAService.kt` 注册一行），其余全部是上游原样。

## 补的就是上游还缺的两处

### 1. uid -> 包名（uidhide 那套）

上游 `PmsHookPMN` 只在 **`package_native`** 上挂了 `getNamesForUids`，那是 zygote / ActivityThread
走的路径；普通应用是走 binder 问 **`package` 服务**的，落到包管理实现类本身。

| 方法 | 处理方式 |
|---|---|
| `getNameForUid(int)` | 判定命中 → **执行前**直接返回 `null`（原方法不执行） |
| `getPackagesForUid(int)` | 同上 |
| `getNamesForUids(int[])` | 执行后把命中的下标置 `null` |

挂载类：`com.android.server.pm.ComputerEngine`、`com.android.server.pm.IPackageManagerBase`、
`com.android.server.pm.PackageManagerInternalBase`。

**每个类的每个同名重载都会挂**（自建 `declaredMethods` 遍历整条父类链 +
`addHookOnMethod`），这一点和 uidhide 用 `XposedBridge.hookAllMethods` 等价；
不是 HMA 默认那个「只取第一个匹配方法」的 `hookBefore(clazz, name, count)`。

### 2. `checkUidPermission`

调用方解析不出包名，却能从它问出某个 uid 持有什么权限——「uid 有权限但没包名」正是检测器判定
隐藏应用的依据。在 `IPackageManagerBase`、`ComputerEngine` 上过滤（`PermissionManagerService`
本身上游 `PermissionManagerHook` 已覆盖），命中返回 `PERMISSION_DENIED`。

## 判定规则：和 uidhide 一模一样，不用 HMA 的 `shouldHide`

- 隐藏集：直接读 HMA 的 `config.json`（`/data/misc/hide_my_applist_*/config.json`）
  —— 非白名单模板的 `appList` + `extraAppList`，减去 `extraOppositeAppList`；
  `useWhitelist` 的调用方直接空集。不走 `HMAService.shouldHide`，避免 GMS 例外、
  `packagesShouldNotHide`、白名单语义等前置条件把「该隐藏」判成「不隐藏」。
- uid ↔ 包名：读 `/data/system/packages.list`（mtime + size 双键缓存），
  **不回调 PackageManagerService**，避免在自己的 hook 里重入。
- 跳过系统 uid（< 10000）与调用方自身 uid。

## 构建

推到 `master` 自动跑 `.github/workflows/main.yml`，产物在 Actions → Main → Artifacts：
`HMA-OSS-ZYGISK-oss-*.zip`（内含 `manager.apk`）。

没有配置 `KEY_STORE` 等 secret 时，`build.gradle.kts` 会识别空的 `key.jks` 并回落到 debug 签名，
保证管理器与模块内嵌的 `manager.apk` 签名一致。

本地构建（需要 JDK 21 / Android SDK compileSdk 37 / Gradle 9.8）：

```bash
git clone --recursive https://github.com/SampleBlazkness/HMA-OSS.git
cd HMA-OSS && git checkout master
printf 'sdk.dir=/path/to/android-sdk\n' > local.properties
./gradlew :app:assemble :zygote:assemble
```

## 安装

先卸载旧管理器（签名不一致会导致服务认不到管理器）：

```bash
adb uninstall org.frknkrc44.hma_oss
```

然后刷模块 zip（KernelSU 可 `ksud module install <zip>`）+ 装 `manager.apk`，**之后重启才生效**
（Zygisk 模块在 system_server 里加载，必须重启）。

重启后验证：

```bash
adb shell su -c 'tail -60 /data/misc/hide_my_applist_*/log/runtime.log'
```

应出现：

```
(PmsHookUidLeak) Load hook
(PmsHookUidLeak) uid hiding hooks installed
```

命中时（把配置里 `detailLog` 设为 true 才会写日志）：

```
(PmsHookUidLeak) @getNameForUid: 10398 => 10333
(PmsHookUidLeak) @getNamesForUids: 10398 => [10300, 10301, ...]
```

若出现 `No com.android.server.pm.X.getNamesForUids to hook`，说明该 ROM 的类名不一样，
需要把实际类名加进 `UID_QUERY_CLASSES`。

## 免责

仅供学习与研究使用。原始项目版权归 [`frknkrc44`](https://github.com/frknkrc44)，条款见 `LICENSE.md`。