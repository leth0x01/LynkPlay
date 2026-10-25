# USB 与地图权限直接授权 Implementation Plan

**Goal:** 用户明确点击授权后，已有系统权限的安装包直接完成授权，不强制连接本地 ADB。

**Architecture:** `UsbPermissionSetup.Operation` 先检查各项状态，再通过现有系统权限写入本应用所需设置；仍未授予的权限使用原有 ADB 流程。所有成功结果必须复查实际权限，保留其他无障碍服务，保留取消行为。

**Tech Stack:** Kotlin、Android Settings.Secure / AppOpsManager、Robolectric、JUnit。

---

### Task 1：回归测试

**Files:** `common/src/test/java/com/shilapi/xcertplay/UsbPermissionSetupTest.kt`

1. 增加所有权限已具备时不创建 ADB 客户端的测试，先执行并确认旧实现失败。
2. 增加直接授权完成、部分失败后仅通过 ADB 补足、直接授权异常及取消的测试。
3. 验证真实直接授权代码：安全权限门控、保留服务列表、避免重复、全局开关，以及两项 AppOps。

Run: `./gradlew :common:testDebugUnitTest --tests '*UsbPermissionSetupTest'`

### Task 2：最小修复

**Files:**
- `common/src/main/java/com/shilapi/xcertplay/UsbPermissionSetup.kt`
- `mobile/src/systemUid/AndroidManifest.xml`

1. 系统 UID 构建声明 `WRITE_SECURE_SETTINGS` 与 `MANAGE_APP_OPS_MODES`。
2. 写安全设置前检查权限并持有现有服务列表锁，只追加本应用 USB 服务。
3. 有管理 AppOps 权限时，设置本应用的使用情况与悬浮窗 AppOps；失败继续保留 ADB 后备。
4. Operation 先直接授权并复查，只在仍缺权限时创建 ADB 客户端。
5. 回归测试通过后检查差异，不改动其他授权入口或启动行为。

### Task 3：验证

Run:
```sh
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :home:testDebugUnitTest \
  :mobile:lintDebug :home:lintDebug :maphost:lintDebug \
  :mobile:assembleDebug :home:assembleDebug :maphost:assembleDebug
```

再执行 `git diff --check`。实车复验：正式系统 UID 包点击「设置 USB 与地图权限」，确认权限状态、无障碍服务绑定及没有不必要的 ADB 连接帮助弹窗。
