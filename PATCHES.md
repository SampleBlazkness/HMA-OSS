# 本 fork 的补丁说明

本仓库是 [frknkrc44/HMA-OSS](https://github.com/frknkrc44/HMA-OSS) 的 fork，在同步上游最新 `master`
的基础上额外维护两个补丁。**你不需要先去读补丁的 diff**，照下面的命令挑就行。

| # | 提交 | 解决的问题 | 改动的文件 | 所在分支 |
|---|---|---|---|---|
| 1 | `9d9c06e2` | **调用开销**：每次 PM hook 里的 `getPackagesForUid` 都是一次同步 binder 往返，高频应用列表查询会把 system_server 拖慢。补丁加了 5 秒 TTL、最多 256 条的 `uid -> packages` 缓存。 | `zygote/src/main/java/org/frknkrc44/hma_oss/zygote/util/ServiceUtils.kt` | `perf/calling-apps-cache`，也是 `sync-oss177-patched` 的一部分 |
| 2 | `8237deb5` | **UID 泄露**：`getNameForUid` / `getPackagesForUid` / `getNamesForUids` 能把 UID 反查成隐藏应用的包名，只要藏不住反查，隐藏就形同虚设。补丁用与其它 PM hook 相同的隐藏规则过滤这三个查询。 | `zygote/src/main/java/org/frknkrc44/hma_oss/zygote/hook/PmsHookTarget33.kt`、`.../util/ZygoteConstants.kt` | `sync-oss177-patched` |

两个补丁互相独立，可以只挑一个。

> 分支名里不要带 `/`：`zygote` 模块会用分支名拼 APK 路径，`sync/oss177-patched`
> 这种名字会变成 `app/build/outputs/apk/debug/HMA-OSS-sync/oss177-patched-....apk`，
> 直接导致 `:zygote:copyDebugManagerApp` 找不到文件而编译失败。本仓库用的是 `sync-oss177-patched`。

## 如何复用（cherry-pick）

首次准备：

```bash
git remote add fork https://github.com/SampleBlazkness/HMA-OSS.git   # 已经有就不用加
git fetch fork origin --tags
git checkout -b my/patched origin/master        # 基于上游最新 master
```

两个补丁都要：

```bash
git cherry-pick 9d9c06e2 8237deb5
```

只要某一个：

```bash
git cherry-pick 9d9c06e2      # 只要「调用开销」
git cherry-pick 8237deb5      # 只要「UID 反查隐藏」
```

也可以直接从 fork 的分支拉出来用：

```bash
git fetch fork sync-oss177-patched
git merge fork/sync-oss177-patched
```

冲突提示：如果上游改了 `ServiceUtils.kt` 的 `getPackagesForUidLocal`，或改了
`PmsHookTarget33.load()` 的末尾（`checkUidPermission` 那一块），冲突只会在这些地方，
保留上游其它改动、只把补丁的两段逻辑重新接上去就行。

## 生效范围

- 补丁 1：所有调用 `getPackagesForUidLocal()` 的 hook 路径受益，不改变隐藏结果。
- 补丁 2：位于 `PmsHookTarget33`，适用于 Android 13+（34/35/36 直接继承它）。
  hook 的目标类只在 `ComputerEngine` 上注册一次，靠父类链覆盖到
  `IPackageManagerBase`，不会重复 hook 同一个方法。
- 补丁 2 的过滤会跳过：system uid（1000）、非应用 uid（< 10000）、以及应用查自己的 uid，
  避免把正常的自省调用打断。
- 补丁 2 内部调用 `getPackagesForUidLocal()` 会重入被 hook 的 `getPackagesForUid`，
  所以加了 `ThreadLocal` 重入护栏，理论上不会递归。

## 如何验证补丁真的在跑

```bash
# 应用侧触发一次 UID 反查（比如某个保活/检测 App 扫应用列表），然后：
su -c "logcat -d -s PmsHookTarget33" | grep 'uid query'
```

有输出即命中：

```
@getNameForUid uid query: 10227 => 10156 (com.example.hidden)
```

同时 HMA 界面的「过滤统计」里该调用方的计数会增长。补丁 1 没有日志，
但同一个调用短时间内重复出现时不再有 binder 往返（可用 `dumpsys` 抓 binder 次数对比）。

## 编译

本地：

```bash
./gradlew :app:assembleDebug :zygote:assembleDebug
# 产物：zygote/build/outputs/magisk/debug/*.zip（模块）、app/build/outputs/apk/debug/*.apk
```

不想在本地拉依赖的话，用 CI：把分支 push 到 fork，然后开一个到 `master` 的 PR，
仓库自带的 `Pull Request` workflow 会编译 `:app:assembleDebug` 和 `:zygote:assembleDebug`，
产物（模块 debug zip 与 APK）在 Actions 页的 artifacts 里，不会生成 release。
不需要 PR 了直接关掉即可。

## 没包含的东西

上游分支里的 `219e4c16`（feat: 用 `AppsFilterImpl` 缓存替代逐次查询的 hook）是另一个独立的性能优化，
不在这两个补丁里。需要的话单独 cherry-pick，改动面比这两个大（新增 `AppsFilterCache.kt`）。
