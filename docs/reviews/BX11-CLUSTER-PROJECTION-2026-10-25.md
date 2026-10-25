# BX11 仪表飞屏显示原车高德：调查记录

日期：2026-10-25
范围：领克 06 / BX11 / IHU514G / Android 9 / DiPlay 0.2.6-uidtest。
结论：**根因机制已定位，真正修复未完成，未提交产品代码。**
原始报告、用户数据和完整固件只在私有目录，不进入公开树。

## 现象

CarPlay 导航中三指飞屏后，物理仪表立即并持续显示原车高德地图，CarPlay 地图没有出现；CarPlay 导航结束后高德地图消失。此前为偶现，2026-10-24 15:49–15:50 取得一次确认现场。

这不是 R08 的“导航仍 active 时转向卡片未撤销”问题，而是仪表**地图画面来源**问题。

## 现场证据

第 12 份诊断报告（私有，未提交）记录：

- 15:49:51 本地 CarPlay 仪表窗口显示；
- 15:49:51.899 解码器配置，15:49:52.726 输出 1920×720 AVC；
- 15:49:55.775 观察到 MCU `INFO_ID_MMI_NAVSYNCDISPLAY open`；
- 15:59–16:06 期间 stream 111 的 shown 为 20.6–23.6 fps，窗口在 display 1 可见；
- 16:06:52 导航结束，窗口隐藏、Surface 销毁、结束卡片发送、导航状态结束、投影声明关闭。

缺口：15:49–15:50 的逐行日志已被媒体日志挤出 512 KiB × 8 的轮转文件，最早保留的是 15:59:56。报告顶部“导航已结束、窗口隐藏”是导出时快照，不能作为 15:49 现场。

`shown` 是解码器向非空、非 parking Surface `releaseOutputBuffer(render=true)` 的提交计数，不是 SurfaceFlinger 或物理仪表像素回执。

## 固件级结论

完整 BX11 `system.img` 已离线解析（私有）：

- `DimInteraction.create()` 返回 `com.ecarx.xui.adaptapi.dim.impl.DimInteractionImpl`。
- `setPresentationToDimSwitch(I,String,String,Z)` 在该实现中只有 `return-void`。
- `getShowPresentationOption()` 固定返回 `0`；`registerInteractionCallback()` 为空。
- `DimMenuInteraction.switchNaviMode()` 固定返回 `true`，`getNaviMode()` 只读本地字段。
- 完整 system.img 与旧采集的 `boot-AdapterAPIImpl.vdex` 哈希一致，不是旧包或缓存差异。

真正的投影启停：

```text
NaviInteractionImpl.updateNavigationInfo
  -> notifyCallBack
  -> ECarXPowerOperation.disableScreenProjection(false/true, 2)
  -> ECarXScreenProjectionService.startScreenProjection(boolean)
  -> MCU 678428780 = 1(open) / 2(close)
```

该通道只开关“导航同步显示”，没有包名、Presentation、Surface 或来源参数。

因此：

- 应用日志中的“投影声明开启/关闭成功”只表示空方法调用未抛异常；
- 本地窗口可见、stream 正常，不等于物理仪表选择了 CarPlay；
- 结束 CarPlay 导航关闭 MCU 同步显示，原车高德随之消失，与用户观察一致。

## EAS/DIM 与高德

`ecarx.naviservice` 的 OEM 代码也调用 `setPresentationToDimSwitch(1,"com.autonavi.amapauto",...)`，但目标方法仍为空。OEM 另走 EAS/DIM 焦点体系：

- `DimDisplayMode`
- `MapFocusChanged.showDimFocusMap`
- `RspShowOnDimFocus(focusMapVendor, focusMapPackage)`
- `IMapInteraction.requestShowOnDimFocus` / `switchDimNaviMode`
- `IDisplayClient.applyDisplayMode` / `requestSwitchDisplayMode`

限制：

- 焦点按 `mapVendor + 包名` 仲裁；
- `IMapInteraction` / `IDisplayClient` 是 SDK 纯接口，当前反编译中没有对应 `$Stub`；
- EAS 服务受 `ecarx.oem.permission.OPENAPI_NAVI_PERMISSION`（signature|privileged）保护；
- 当前测试包在该机器上确实被授予该权限，但这只是单机/单安装状态，不等于量产包名或 vendor 合同；
- 未找到 `requestShowOnDimFocus` / `switchDimNaviMode` 的可执行调用点。接口存在不能证明可以直接切源。

原车高德 APK 已采集并反编译（私有）：Manifest 申请 `CAR_DISPLAY_IN_CLUSTER`、`CAR_INSTRUMENT_CLUSTER_CONTROL`、`CAR_NAVIGATION_MANAGER`，Java 层使用 `AutoCarAppFocusManager` 请求 `APP_FOCUS_TYPE_NAVIGATION`；实际地图/仪表实现主要在 native 库。

## 本地诊断实验

两个本地 probe 已运行通过（不是修复）：

1. 首次投影声明失败后，同一导航内没有重试入口；但 BX11 的声明是空实现，重试空调用没有修复价值。
2. 一次 `getNaviMode` 读取异常会发布隐藏状态，下一次刷新恢复；probe 没有创建真实 OEM 画面，不能声称拍到高德。

原有 41 项仪表相关测试仍通过；现有测试不覆盖上述行为。

## 独立意见

GPT-6.1-sol 与 Kimi K3 分别审阅了完整固件、当前代码和报告，结论一致：

- 当前公开 AdapterAPI 没有可用的 CarPlay 投影源绑定；
- 真正修复只能走 ECARX EAS/DIM 地图客户端/焦点合同，或 OEM 系统侧桥接；
- 不能重试空声明、猜 MCU 参数、强制 Z-order、禁用高德/naviservice、绕过 UID/权限；
- 安全降级只能停止假成功、保留真实导航卡片/清理，并明确仪表地图不可用，不能声称修复。

## 可能的下一步

### 候选 1：系统 Car API 导航焦点原型

高德使用 `CAR_NAVIGATION_MANAGER` / `CAR_DISPLAY_IN_CLUSTER` / `CAR_INSTRUMENT_CLUSTER_CONTROL` 和 `CarAppFocusManager`。DiPlay 系统签名构建尚未申请这些权限，也未请求导航焦点。

可做可回退原型：

1. 系统构建增加上述 Car 权限；
2. CarPlay 导航开始时请求 `APP_FOCUS_TYPE_NAVIGATION`；
3. 保留现有 Presentation / stream 111；
4. 导航结束 `abandonAppFocus`，保留现有清理。

**未验证**：请求导航焦点是否会让 OEM/仪表选择 CarPlay 的 display 1 Presentation。若失败，不能继续猜参数。

### 候选 2：ECARX EAS/OpenAPI 接入

需要 `mapVendor` 注册、包名授权、`eCarX_OpenAPI_AppId/AppKey`、焦点/释放合同。没有这些不能实现。

### 候选 3：OEM 系统侧窄桥接

由厂商提供“按包/Presentation 选源、owner 回执、释放/恢复”接口。

## 边界

- 未实现真修复，未实车验证 CarAppFocus/EAS。
- 未改产品代码，未提交。
- 第 12 份报告和固件不进入公开树。
- R08 原车卡片撤销仍待证，不因本文关闭。
