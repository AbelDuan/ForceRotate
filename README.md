# ForceRotate

一个 LSPosed 模块：**忽略所有应用的横竖屏声明，让它们跟随系统当前的方向策略**。

系统开自动旋转 → 应用跟传感器转；系统锁定一个方向 → 应用跟着锁定。等价于把每个 Activity 的
`screenOrientation` 都改写成 `unspecified`。

## 原理

Android 里一个 Activity 最终朝哪边，取决于 WMS 里 `WindowContainer.mOverrideOrientation` 的值：

| 值 | 含义 |
| --- | --- |
| `-2` | 未设置，向上递归到父容器 |
| `-1` | `SCREEN_ORIENTATION_UNSPECIFIED`，交给系统（自动旋转 / 旋转锁定） |
| `0/1/6/7/8/...` | 应用声明的固定方向（manifest 或 `setRequestedOrientation`） |

manifest 的 `android:screenOrientation` 在 `ActivityRecord` 构造时被写进
`info.screenOrientation` 和 `mOverrideOrientation`，之后就一直影响旋转计算。

模块在 **system_server** 里 hook 五个位置，把整条方向链都钉在 `-1`：

1. `ActivityRecord` 的构造器 — 新建 Activity 时把 `info.screenOrientation` 和
   `mOverrideOrientation` / `mLastOrientation` 直接写成 `-1`；
2. `WindowContainer.setOverrideOrientation(int)` — 任何写入 override 的路径都改参数；
3. `WindowContainer.getOverrideOrientation()` — 读取恒返回 `-1`（热路径，命中时不执行原方法）；
4. `WindowContainer.setOrientation(int, WindowContainer)` — ActivityRecord 的入口参数改写；
5. `ActivityRecord.setRequestedOrientation(int)` 和
   `ActivityTaskManagerService.setRequestedOrientation(IBinder, int)` — 应用运行时请求一律改掉。

之所以不直接改 `ActivityInfo`，是因为它是 `final` 引用且可能被 PackageManager 缓存共享；
只动 `ActivityRecord` 自己的副本，粒度更准。

## 环境要求

- Android 15+（`minSdk 35`）；在 **Android 17 / API 37 + LSPosed 2.2.2** 上实测
- LSPosed **API 102** 模块（`minApiVersion=102`）
- 作用域必须包含 **系统框架**

## 安装

1. 安装 APK；
2. LSPosed 管理器里启用模块，作用域勾「系统框架」（`system`）；
3. 重启手机让 lspd 重新扫描并加载到 system_server。

> LSPosed 的模块列表由 lspd 在启动时扫描生成。用 `pm install` 装完如果列表里没有，
> 重启一次手机即可；管理器里勾选后也需要重启作用域进程。

## 配置

远程 SharedPreferences，文件名 `forcerotate`（可在模块设置界面或通过管理器写入）：

| key | 类型 | 默认 | 说明 |
| --- | --- | --- | --- |
| `mode` | int | `-1` | 目标方向：`-1` 交给系统；`4` 强制跟传感器（无视自动旋转开关）；`13` 跟传感器但允许倒置 |
| `exclude` | string | 空 | 排除的包名，逗号分隔，支持 `com.foo.*` 前缀通配；常排除桌面、系统界面 |
| `verbose` | bool | `false` | 打印每个被改写的 ActivityRecord |

## 已知限制

- 桌面、状态栏、锁屏同样会被改写；如果不想让它们转，用 `exclude` 排除
  （如 `com.miui.home,com.android.systemui`）。
- 只处理 Activity 级方向。多窗口 / 分屏里由窗口容器另作约束的情况不在覆盖范围内。
- 应用自己用 `configChanges="orientation"` 自行处理旋转时，布局由应用自己决定。
- 系统版本差异通过反射容错：找不到方法或字段时只跳过该项，不影响其他 hook。

## 构建

```bash
./build.sh          # 需要 aapt2 / d8 / apksigner / android.jar / libxposed-api-102.jar
```

也可以直接用 Android Studio 打开 `app/`（Gradle 配置仅作参考，仓库以离线脚本为准）。

## License

MIT
