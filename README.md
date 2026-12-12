# HMA-OSS（个人构建：release 基线 + 两个补丁）

基线是上游 **release 分支 `master`**（`dc745901`，版本 `oss-179`），只多打两个补丁：
**hmaDetector 的权限通道** 和 **uid -> 包名 通道**。上游文件、许可、版权一律保留原样。

- 上游：`https://github.com/frknkrc44/HMA-OSS.git`（`future` 分支当前是 `5ccb9a7d`，比 release 多 76 个提交，没有拿来当基线）
- 版本号按上游 release 的算法自动生成（`git rev-list origin/master --count`），所以装完不会提示“发现新版本”

## 两个补丁，都只堵上游没堵的部分

### 1. hmaDetector：`checkUidPermission` / `checkPermission`

改在 `PmsHookTarget33.kt`：`checkUidPermission` 是唯一「不是包查询、但能泄露 uid」的入口——
调用方解析不出包名，却能从它问到某个 uid 持有什么权限。检测器把「uid 有权限、uid 没包名」
当成隐藏应用。补丁在三个能回答它的类上做过滤：

- `com.android.server.pm.IPackageManagerBase`（AIDL 实现，应用 binder 调用落点）
- `com.android.server.pm.ComputerEngine`（进程内调用）
- `com.android.server.pm.permission.PermissionManagerService`（`(userId, permName, uid)` 重载，uid 是最后一个 int）

### 2. uidhide：uid -> 包名 反向查询

同样在 `PmsHookTarget33.kt` 的 `loadUidReverseLookupHooks()`：

| 方法 | 处理 |
|---|---|
| `getNameForUid(int)` | 命中隐藏就从**执行前**返回 `null` |
| `getPackagesForUid(int)` | 同上 |
| `getNamesForUids(int[])` | 执行后把命中的条目置 `null` |

三个类都挂：`ComputerEngine`、`IPackageManagerBase`、`PackageManagerInternalBase`。

判定用 `UidPackageIndex`（读 `/data/system/packages.list`，按 mtime + size 缓存），
**不回调 PackageManagerService**，避免在自己的 hook 里重入；隐藏规则仍用 HMA 自己的
`shouldHide` / `shouldHideFromUid`，和其它包查询共用同一套规则与过滤计数。

上游 `PmsHookPMN` 只挂了 `package_native` 的 `getNamesForUids`（zygote / ActivityThread 路径），
应用走的是 `package` 服务，所以这一层必须由本补丁补上。

## 构建

### GitHub Actions（推荐）

推到本仓库 `master` 会自动跑 `.github/workflows/main.yml`，产物在 Actions -> Main -> Artifacts：

- `HMA-OSS-ZYGISK-oss-*.zip`（Zygisk 模块，内含 `manager.apk`）

没有配置 `KEY_STORE` / `ALIAS` 等 secret 时，`build.gradle.kts` 会检测到空的 `key.jks`
并回落到 debug 签名，管理器与模块内嵌的 `manager.apk` 签名一致。

### 本地构建

需要 JDK 21、Android SDK（`compileSdk 37`）、Gradle 9.8（wrapper 自动下载）。

```bash
git clone --recursive https://github.com/SampleBlazkness/HMA-OSS.git
cd HMA-OSS && git checkout master

cat > local.properties <<'EOF'
sdk.dir=/path/to/android-sdk
EOF

./gradlew :app:assemble :zygote:assemble
# app/build/outputs/apk/debug/*.apk
# zygote/build/outputs/magisk/debug/*.zip
```

正式签名时在 `local.properties` 里加：

```properties
officialBuild=true
fileDir=/绝对路径/key.jks
storePassword=...
keyAlias=...
keyPassword=...
```

## 安装

**必须先卸载旧的管理器 APK**，否则签名不一致，模块服务不认管理器：

```bash
adb uninstall org.frknkrc44.hma_oss
```

1. 刷模块：Magisk / KernelSU 里刷入 `HMA-OSS-ZYGISK-oss-*.zip`（KernelSU 也可以
   `ksud module install <zip>`），然后重启
2. 装管理器：模块自带 `manager.apk` 会自动安装；手动装也一样，从 zip 里解出来即可
   （`unzip -o HMA-OSS-ZYGISK-oss-*.zip manager.apk`）
3. 验证：

```bash
adb shell su -c 'tail -40 /data/misc/hide_my_applist_*/log/runtime.log'
```

应看到 `(PmsHookTarget33) Load hook` 与 `(HMA-Service) Hooks installed`，
不应出现 `Invalid hook removed`。

4. 复测前把 HMA 的日志级别调到 `detailLog`（配置里 `detailLog: true`），命中时会出现：

```
[DEBUG] (PmsHookTarget33) @getNameForUid uid query: com.wuying.hmadetector => 10333 (...)
[DEBUG] (PmsHookTarget33) @getNamesForUids uid query: ... 
```

## 免责

仅供学习与研究使用，请勿用于违反当地法律法规的用途。原始项目版权归
[`frknkrc44`](https://github.com/frknkrc44) 所有，条款见 `LICENSE.md`。