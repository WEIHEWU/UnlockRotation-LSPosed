# UnlockRotation-LSPosed

一个基于 **libxposed API 102** 的极简 LSPosed 模块（~10 KB，无界面、无后台服务、无多余权限），用于在 Android 12+（尤其是三星 One UI）上**跟随系统“自动旋转”开关解除第三方 App 的竖屏锁定**，同时保留桌面、锁屏、相机、通话界面的系统原生方向逻辑。

## 设计理念：克制与纯粹

Android 12+ 提供了底层命令 `wm set-ignore-orientation-request true` 来忽略应用请求的固定方向，但如果直接全局死锁为 `true`，会导致两个问题：

1. 三星原生的**主屏幕旋转**、**锁定屏幕旋转**开关失效，相机与通话界面也会出现异常旋转；
2. 当你在控制中心**关掉系统“自动旋转”**（锁定竖屏）时，横屏游戏或视频 App 的“全屏播放”按钮也会因为方向请求被忽略而被迫缩在竖屏里。

**UnlockRotation-LSPosed** 仅在 `system_server`（`staticScope=true`）中精准拦截 `DisplayArea#getIgnoreOrientationRequest()`，只做一件事：

```text
DisplayArea#getIgnoreOrientationRequest()
 ├─ 系统已关闭“自动旋转” (DisplayRotation#isRotationFrozen == true) ──▶ 保持原值 false（不干预，视频全屏/横屏游戏正常横屏）
 ├─ 锁屏显示或焦点属于桌面 / 相机 / 通话 / SystemUI ──▶ 保持原值 false（交还三星原生开关控制）
 └─ 其他所有应用 ──▶ 返回 true（解除竖屏死锁，随重力自由旋转）
```

## 核心优势

- **极致轻量（~10 KB）**：无 Activity、无桌面图标、无 ContentProvider、无额外权限，零后台驻留；
- **零侵入第三方应用**：作用域固定为 `system`，不注入任何第三方 App 进程，不触发任何注入检测；
- **高频反射二级缓存**：内置无锁 `ConcurrentHashMap` 缓存反射 `Field`/`Method` 元数据，在 `system_server` 窗口方向查询中零重复查找、零异常栈分配。

## 环境要求

- **系统版本**：Android 12 及以上（推荐三星 One UI）
- **框架要求**：支持 **libxposed API 102** 的 LSPosed 框架（如 LSPosed 2.x 维护分支）

## 安装与使用

1. 从 [Releases](https://github.com/WEIHEWU/UnlockRotation-LSPosed/releases) 下载最新正式签名版 `UnlockRotation-v1.6-release.apk` 并安装；
2. 在 LSPosed 管理器中启用 **解锁旋转** 模块（`staticScope=true` 已自动绑定 `system` 作用域，无需手动勾选应用）；
3. **重启手机**即可生效：
   - 打开系统控制中心**“自动旋转”**：所有第三方 App 均可自由旋转；
   - 关闭系统控制中心**“自动旋转”**：恢复系统默认竖屏锁定，且不影响视频全屏与横屏游戏。

## 本地构建

```bash
# Debug 构建
gradle assembleDebug

# Release 签名构建（在 local.properties 或环境变量中配置签名信息）
gradle assembleRelease
```
