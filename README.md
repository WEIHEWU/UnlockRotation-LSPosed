# UnlockRotation-LSPosed

一个基于 **libxposed API 102** 的轻量级 LSPosed 模块，用于在 Android 12+（尤其是三星 One UI）上**按前台焦点应用动态启用系统底层 `ignoreOrientationRequest`**，解除第三方 App 强制锁死竖屏的限制，同时保留系统原生的桌面旋转、锁屏旋转以及相机/通话等组件的方向控制。

## 为什么需要这个模块？

Android 12+ 提供了原生命令 `wm set-ignore-orientation-request true` 来忽略应用请求的固定方向，实现全局自由旋转。但直接全局开启存在明显痛点：

- 三星原生**“主屏幕旋转”**、**“锁定屏幕旋转”**开关会失效；
- 相机、通话界面、拨号盘、Samsung Pay、AOD 等强依赖竖屏布局的系统组件容易出现异常旋转或 UI 错位；
- 某些特定第三方 App（如横屏游戏、扫码页、人脸识别页、自带全屏切换的视频应用）需要保持自身方向策略。

与传统需要注入各个第三方应用进程去 Hook `Activity#setRequestedOrientation` 的模块不同，**UnlockRotation-LSPosed 仅作用于 `system_server`（`staticScope=true`）**：

- **零侵入第三方应用**：不注入任何第三方 App 进程，内存开销极低，且不触发应用内注入检测；
- **系统级原生体验**：直接复现 `DisplayArea#getIgnoreOrientationRequest`，与系统自动旋转开关无缝配合。

## 核心特性

- **高频零异常反射缓存**：使用双层 `ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>>` 缓存反射 `Field`/`Method` 元数据，避免在 `system_server` 窗口布局高频查询时反复遍历继承链与构造 `NoSuchFieldException`；
- **防 ART 方法内联**：主动对 `DisplayArea` / `TaskDisplayArea` / `DisplayContent` 中的方向计算调用者方法执行 `deoptimize`，确保 `getIgnoreOrientationRequest` 不会被 AOT/JIT 内联绕过；
- **转场防闪屏兜底**：在 Activity 切换瞬间 `mFocusedApp` 短暂为空时，通过 `topRunningActivity` 回退链与 1.5 秒最近焦点兜底窗口，避免横屏跳页面时闪回竖屏；
- **动态识别默认桌面**：通过 `ActivityRecord#isActivityTypeHome()` 自动识别当前默认桌面，无论使用三星 One UI Home 还是第三方启动器均可交还原生桌面旋转开关管理；
- **内置三星系统组件默认排除**：默认排除相机、One UI 桌面、通话界面、拨号盘、SystemUI（含锁屏）、AOD、Samsung Pay 与侧边面板；
- **可视化排除列表（实时热更新）**：基于 `libxposed:service` 的 `RemotePreferences`，打开模块应用即可开关总功能、搜索并勾选需要排除的任意 App，**修改后实时生效，无需重启手机**。

## 工作原理

```text
system_server
 └─ DisplayArea#getIgnoreOrientationRequest()
     ├─ 总开关关闭 / 系统原生已返回 true ──▶ 直接放行原值
     ├─ 锁屏显示 (DisplayPolicy#isKeyguardShowing) ──▶ 保持 false（交还锁屏原生开关）
     ├─ 当前焦点为默认桌面 (isActivityTypeHome) ──▶ 保持 false（交还桌面原生开关）
     ├─ 当前焦点应用位于排除列表 ──▶ 保持 false（维持应用原始方向策略）
     └─ 其他第三方应用 ──▶ 返回 true（解除竖屏锁定，允许随传感器自由旋转）
```

## 环境要求

- **系统版本**：Android 12 及以上（推荐三星 One UI，同时兼容其他 AOSP/类原生 ROM）
- **框架要求**：支持 **libxposed API 102** 的 LSPosed 框架（如最新维护分支；注意已停更的公版 LSPosed 1.9.2 仅支持到 API 100）

## 安装与使用

1. 从 [Releases](https://github.com/WEIHEWU/UnlockRotation-LSPosed/releases) 下载最新 APK 并安装；
2. 打开 LSPosed 管理器，启用 **解锁旋转** 模块（模块已声明 `staticScope=true`，默认自动勾选 `系统框架 (system)`，无需勾选任何第三方 App）；
3. **重启手机** 使 `system_server` Hook 生效；
4. 在 LSPosed 管理器中点击 **解锁旋转** 的设置入口打开配置页（无桌面图标）：
   - 确认顶部横幅显示“已激活 · 修改实时生效”；
   - 可随时开启/关闭总开关、默认桌面排除开关，或按需勾选/取消任意第三方应用，所有更改即时生效。

## 本地构建与签名

### Debug 构建

```bash
gradle assembleDebug
```

### Release 签名构建

在项目根目录创建 `local.properties`（已被 `.gitignore` 忽略，切勿提交到仓库）：

```properties
sdk.dir=/path/to/Android/sdk
release.keystore=app/release.keystore
release.keystore.password=your_store_password
release.key.alias=unlockrotation
release.key.password=your_key_password
```

或通过环境变量注入 `RELEASE_KEYSTORE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`，然后运行：

```bash
gradle assembleRelease
```

### GitHub Actions 自动发版

推送 `v*` 格式的 Tag（例如 `git tag v1.5 && git push origin v1.5`）会自动触发构建并创建 GitHub Release。如需发布正式签名版 Release APK，请在仓库 `Settings -> Secrets and variables -> Actions` 中配置以下 Secrets：

- `RELEASE_KEYSTORE_BASE64`（Keystore 文件的 Base64 编码）
- `RELEASE_STORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`
