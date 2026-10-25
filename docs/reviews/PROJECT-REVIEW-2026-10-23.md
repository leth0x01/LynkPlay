# DiPlay 项目级交叉评审

- 基线：`4acb15f569346bd1f4c36d66f4313a99c4eea2e2`。
- 后续独立复核与修复进度：[团队验收记录](REMEDIATION-2026-10-23.md)。下述为初评结论；二次复核已将 R08 原车残留/安全撤销语义降为待证，仅本地恢复节流缺陷可独立确认，不沿用“12 项全部已证实”的概括。
- 初评结论：**建议优先修复 P1 后再发布**。去重、主评审复核后保留 **3 项 P1、9 项 P2**，另有 **1 项条件性恢复风险**。
- 范围：当前项目核心执行路径，不限于提交差异；不是逐行安全审计，也不代表覆盖所有固件。
- 改动：只新增评审文档及被忽略的本地评审材料，没有修改业务代码、提交或操作车机。

## 团队与方法

六个独立评审角色分别检查连接与生命周期、协议与音视频、车机适配、安全隐私、UI 与测试、原车接口证据；主评审复核调用方、取消/清理路径及测试，合并重复发现并运行 CI 和小型边界探针。

按最终范围，不再追加逆向或运行车机应用，只核对已有源码、接口文档和采集/逆向归档。说明：早先启动的原车核验子任务在范围收紧前已完成少量本地 REA 静态检查；没有连接实车，后续未继续开展逆向。原始分组报告留在本地，不应未经检查公开。

### 证据等级

- **运行复现**：仅指本机探针确实产生对应结果，不意味着已在 Android/实车重现。
- **代码确认**：实际追踪实现、调用方和测试，缺口明确；具体发生频率和固件影响仍可能待验证。
- **条件性风险**：失败后的代码状态明确，但缺少该失败在目标固件上发生的证据，单独列出。

## 高优先级发现

### R01 · P1 · 完整认证前可请求麦克风上行

**位置**：`shared/src/main/java/com/shilapi/xcertplay/airplay/PairVerify.kt:49,99`；`airplay/AirPlaySession.kt:115,548`；`airplay/CarPlayMediaEngine.kt:211,247,611-658`。

**条件与影响**：对端能访问正在运行的 AirPlay 控制端口，应用的麦克风开关及 Android 权限允许录音。对端仅完成临时密钥交换，尚未提交有效的已配对设备签名，就可请求语音输入流；潜在结果是向未认证对端发送可由其解密的录音。**代码确认，未做真实录音或攻击流量验证。**

**依据**：M2 时已保存并公开 shared secret，M4 才设置 verified；SETUP 分派和媒体密钥派生没有检查 verified。语音识别流支持无下行音频约 500ms 后启动麦克风。`media/AndroidMediaSink.kt:536` 的后续启动路径及宿主的 microphoneAvailable 只处理设备/权限，不认证网络对端。此结论不意味着可以从公网访问车机。

**建议**：认证完成前禁止敏感 SETUP/命令；仅向已认证会话公开媒体秘密；重新握手或失败时清空旧状态。不要只以“有 DH 共享秘密”替代对端身份认证。

**回归测试**：仅 M1/M2、错误 M3、重新握手、正确 M4 四组流程；前三组不得创建媒体或调用录音 sink。现有测试直接注入 shared secret，不能证明认证门控有效。

### R02 · P1 · RTSP 长度溢出可由小请求直接触发 OOM

**位置**：`shared/src/main/java/com/shilapi/xcertplay/airplay/RtspMessage.kt:58-68`；`airplay/AirPlaySession.kt:458-542`；`network/CarPlayVpnService.kt:257-314`。

**条件与影响**：可访问控制端口的对端发送极大 Content-Length 声明。`bodyStart + contentLength` 使用 Int，溢出后绕过“不完整 body”判断，进入错误长度的数组复制。主评审本机探针仅发送小请求头，即得到 `OutOfMemoryError: Requested array size exceeds VM limit`，无须真正传输大 body。

控制线程仅捕获 Exception，不捕获该 Error；依据 Android 默认未捕获异常语义，存在应用进程退出风险，**未在实车验证退出表现**。

**同一资源边界的其他缺口**：不完整头/正文用 `accumulated += plaintext` 无界累积；每条控制连接创建线程，无未认证连接总数/握手期限限制。即使只修溢出，持续输入仍可耗尽资源。TCP keepalive 不能替代这些限制。

**建议**：分配前使用 Long 或安全减法检查长度；规定头部、路由正文、累计缓存、未认证连接和握手时限预算。超限立即关闭，避免反复全量复制。不能以 catch Throwable 代替边界验证。

**回归测试**：Int 上下边界、分片长头、超限正文声明、恰好达上限的合法请求、持续不完整输入、并发空闲连接。

### R03 · P1 · bplist 对象图缺少预算与循环检测

**位置**：`shared/src/main/java/com/shilapi/xcertplay/airplay/BplistCodec.kt:20-29,114-184`；`airplay/AirPlaySession.kt:662-668`。

**条件与影响**：可达控制端口的对端发送恶意 plist。对象数在验证输入与偏移表之前用于分配 LongArray；数组和字典递归展开，没有循环检测、深度或累计展开量限制。**本机 43 字节自引用 plist 已复现 StackOverflowError**。巨大对象数还可先触发大分配。

SETUP 入口不要求先认证；解码及外层控制循环仅捕获 Exception。真实车机进程退出未实测。

**建议**：先校验 trailer、对象数量与输入长度关系、偏移表、引用范围；设置递归深度和总展开预算，检测循环和共享子图放大。

**回归测试**：自引用、交叉循环、深层嵌套、重复子图、巨大对象数和截断表。现有 `BplistCodecDateTest` 只覆盖正常输入。

## 其他已确认代码问题

### R04 · P2 · 一条连接关闭会破坏另一活动会话的音频状态

**位置**：`shared/src/main/java/com/shilapi/xcertplay/airplay/CarPlayMediaEngine.kt:517-548`。

共享 media engine 对任意 session 关闭都全局 clear `audioMeta`、`pendingMicrophone` 和抓包集合。一个尚未建流的第二连接断开，即可清掉活动会话的反馈和待录音状态。更严重的是：已运行麦克风对应的 pending 条目被清掉后，活动会话后续 TEARDOWN 依赖该条目发出的 `onMicrophoneStopped` 通知也会丢失。宿主忽略非活动连接关闭，不会通过整体重建兜底。

**建议/测试**：按 StreamKey.session 隔离清理，确保所属流关闭时显式停止录音；增加 A 活跃、B 空连接关闭、A 随后 TEARDOWN 的测试，检查反馈、定时启动、停止通知和抓包所有权。当前同 session 不同流测试不足。

### R05 · P2 · 关闭后迟到的 USB 打开结果未释放

**位置**：`shared/src/main/java/com/shilapi/xcertplay/orchestration/CarPlayController.kt:2185-2195,2219-2223,2411-2413`。

USB 异步打开开始后控制器关闭，成功回调仍打开 NCM 并进入 runStack；runStack 发现 closed 后正常返回，finally 只关闭 NCM，尚未交给 mux 的 USB session 无人释放。`transport/IphoneUsbHost.kt:223-227` 仅在回调抛异常时兜底，不能保护正常返回。

**建议/测试**：在回调入口检查取消，明确 USB session 到 mux 的所有权转移；延迟 Connected 回调到 close 后，断言不打开 NCM、session 恰好关闭一次。

### R06 · P2 · MFi 探测结果安装与关闭存在竞态

**位置**：`shared/src/main/java/com/shilapi/xcertplay/orchestration/CarPlayController.kt:726-743,998-1007,1086-1113`。

关闭线程清理 mfiSession 后，探测线程仍可能写入新 session。CH341 检查在耗时扫描之前，Linux 路径也没有在安装时与 close 串行化。无线 startWireless 会因 closed 返回，并不补偿释放迟到的 MFi 资源；后续重复 close 又会提前返回。shutdownNow/限时 await 不是所有权交接屏障。

**建议/测试**：扫描在锁外，结果安装和关闭在同一生命周期锁内摘取/移交，拒绝安装时立即释放；在扫描完成、安装之前放屏障，与 close 交错，覆盖 Linux I²C 和 CH341。并发时序代码确认，未做 USB 实测。

### R07 · P2 · 视频数据端口可被陌生连接抢占

**位置**：`shared/src/main/java/com/shilapi/xcertplay/airplay/ScreenStream.kt:47,62-64,92`；`airplay/CarPlayMediaEngine.kt:149-159`。

视频服务监听通配地址并直接接收首个连接，不核对控制连接对端。陌生连接如在合法手机之前到达，可占住通道；直接 EOF 又经 onClosed 关闭合法 session。无需解密有效视频帧，但需能发现端口、网络可达并赢得连接竞态。

**建议/测试**：限制监听地址，校验预期对端/数据连接归属；拒绝陌生连接时继续等待合法连接，不关闭控制会话。覆盖陌生对端先连、无首帧、立即 EOF、合法连接随后到达。网络/固件影响未实测。

### R08 · P2 · 导航仍 active 时，失效提示未撤销原车卡片

**位置**：`common/src/main/java/com/shilapi/xcertplay/Lynk06ClusterLink.kt:121-123,293-294,404-412`。

`hud/BydHudRouteState.kt:116-123` 会让持续空列表/静默超时的提示返回 null；`BydNavigationOutputs` 和宿主继续传递该信号。领克 setGuidance 仅清本地值，pushNavigationInfo 遇 null 直接返回。重算路线等状态仍为导航中，不进入正常导航结束清理。因而应用认定提示失效后，没有通知原车撤销旧转向/距离卡片。

**证据边界**：缺少撤销调用已确认；固件会不会自行超时、旧卡片实际保留多久未验证。已有日志中的正常“结束导航卡片已发送”不能排除这个中途失效场景。

**建议/测试**：卡片有效性和导航 active 分开；有效→无效时只清卡片，不结束导航/投影，恢复时立即重发。增加有效卡片→null→相同提示恢复的贯穿测试。不要未经核验就把完整导航结束命令当作临时清卡片命令。

### R09 · P2 · 通知权限期间重建，会把 USB 请求恢复为无线

**位置**：`common/src/main/java/com/shilapi/xcertplay/DiPlayActivity.kt:206,332-333,491-500,5750-5756`。

Android 13+ 首次 USB 连接等待通知授权时，操作意图仅存 notificationTransport 字段，默认 true。重建/进程恢复后权限结果触发 connect(notificationTransport)，但保存状态未恢复这个字段，导致改走无线流程。Manifest 接管部分配置变化不能保护所有进程恢复场景。

**建议/测试**：在权限结果分发前恢复待执行 transport，不用默认无线替代遗失操作；覆盖 USB→权限等待→重建→允许/拒绝。现有测试预置 notification_asked，跳过了这个分支。

### R10 · P2 · Home 小组件配置结果在重建后被吞掉

**位置**：`samples/home/src/main/java/com/diplay/home/WidgetBoard.kt:32,82-84,104-134`；`HomeActivity.kt:121-123`。

绑定授权/配置期间 pendingId 只保存在实例中，Home 又没有把返回 Intent 传给 WidgetBoard。重建后收到结果直接返回 true：成功未收录组件，取消未释放 ID。restore 只遍历已保存 ID，不能清理该遗漏。

**建议/测试**：持久化待处理 ID/阶段，校验返回 Intent；提交或取消后清理，结合 stateNotNeeded 配置设计恢复。覆盖绑定和配置两阶段的成功、取消、重建、去重。本项影响示例 Home，不等于主 CarPlay 页面同样失效。

### R11 · P2 · Home 运行中旋转/多窗不会切换布局结构

**位置**：`samples/home/src/main/AndroidManifest.xml:16`；`samples/home/src/main/java/com/diplay/home/HomeActivity.kt:45,71-80`。

Manifest 接管 orientation、screenSize 等变化，布局方向却只在 onCreate 计算；没有 onConfigurationChanged 重建结构。横屏分栏会保留到窄竖窗，反之亦然，固定宽度按钮进一步挤压内容。

**建议/测试**：按当前窗口重新配置布局，保留 widget/map 绑定，或先完善恢复再交给系统重建。对同一 Activity 测横→竖→横、多窗、字体放大；修复时补 compact/full 大字体截图及涉及对齐时的 RTL 截图。本轮未修改 UI，不提供伪造截图。

### R12 · P2 · bplist 无符号整数编码没有补齐选定宽度

**位置**：`shared/src/main/java/com/shilapi/xcertplay/airplay/BplistCodec.kt:216-231`；`airplay/BufferedAudioStream.kt:376-380`。

encodeUnsignedInt 选择 4/8 字节后从 BigInteger 的最短表示切片，没有左补零。**本机 BigInteger 65536、4294967296 均复现 ArrayIndexOutOfBoundsException**；不是单纯假设中的工具调用：实验性缓冲音频把 networkTimeFrac 以 BigInteger 传给响应编码，小的非零 NTP fraction 可进入该范围，响应被外层转成 500 而非合法 anchor。

**建议/测试**：对齐到目标宽度并保留 UINT64 高位语义；覆盖 0、2^16、2^24、2^32、2^48、2^55、2^63、UINT64_MAX，增加真实 GETANCHOR 编解码往返。普通音频不一定触发，实际听感未验证。

## 单独列出的条件性风险

### C01 · HUD 连接成功但初始化失败后没有自恢复

**位置**：`shared/src/main/java/com/shilapi/xcertplay/hud/BydHudBridge.kt:61-64,113-121,217-227`。

Binder 已保存且 binding=true，若首次注册失败/启动返回失败，started=false；tick 只在无 binder 且不 binding 时重绑，发送又因 !started 返回。HAL ready 回调只记日志，重复 initialize 也不重试。恢复状态机缺口明确，但目标固件是否会出现“Binder 不死、初始化暂态失败”以及频率未知，因此不计入上面的 12 项已确认发现。

**建议/测试**：为已连接未启动状态设计退避重试；HAL ready 后重试，分别模拟首次失败、随后成功及 Binder 死亡，防止高频调用。

## 已有车机证据核对与误报排除

- 区分 BX11 实车资料与 IHU715P 原车 AppleCarPlay，不能把另一车型上的同名接口直接判作本车可用。
- 已有 stock-smali 的 DimInteractionHelper 进度转发为 `(J)V`，与项目 writeLong 一致；未发现该参数宽度不匹配。
- 原车图片关联键和项目 title/artist 身份策略不同，**不足以证明 Binder 合同被违反**，不报为接口错误。
- 邻曲封面 getter 返回 null 不能单独证明项目缺失必要接口，未列为缺陷。
- 封面 Provider 的导出声明不能脱离调用 UID、只读模式、规范化路径检查直接认定泄漏。
- 地图嵌入已有用户授权和撤销；更新有明确确认、校验及公开副本复核，未报成静默无确认安装。
- 正常导航结束存在清理日志；R08 特意限定在导航未结束而提示已失效的情况。
- 所有车机显示、录音、USB 和 HAL 实际后果均未在本轮实车验证；没有把静态引用关系说成运行时调用证据。

## 自动化验证

执行了 AGENTS.md / Android CI 的完整命令：

```sh
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :home:testDebugUnitTest \
  :mobile:lintDebug :home:lintDebug :maphost:lintDebug \
  :mobile:assembleDebug :home:assembleDebug :maphost:assembleDebug
```

**最终 BUILD SUCCESSFUL，6m 53s，259 个任务：61 executed、198 up-to-date。**

环境补救：首次执行因旧 Gradle daemon 使用已不存在的编辑器 JRE/jlink 路径失败；停止旧 daemon，使用已安装的完整 JDK 25 及命令行 toolchain 路径重跑成功，未修改项目或用户 Gradle 配置。首次失败不算代码发现。

| 检查 | 结果 |
| --- | --- |
| shared 单测 | Gradle UP-TO-DATE；现有匹配输入报告 1679 tests，0 failure/error |
| common 单测 | 本次执行；1779 tests，0 failure/error，1 skipped |
| home 单测 | Gradle UP-TO-DATE；报告 6 tests，0 failure/error |
| mobile/home/maphost lintDebug | 通过；不代表没有 warning |
| mobile/home/maphost assembleDebug | 通过；部分任务复用增量结果 |
| 公开源码防凭证文件检查 | 通过 |
| Python 打包脚本测试 | 本次运行 11 tests，全部通过 |
| 本机协议探针 | 复现 R02、R03 的自引用分支、R12 |

合计单测报告 **3464 tests，0 failure/error，1 skipped**；不是声称全部在本次强制重新执行。CI 通过仍不能覆盖当前缺失的对抗输入、跨会话和并发交错用例。

本轮未追加 automotive 的独立构建、Android instrumentation、模糊测试、长时压力、固件/实车回归，也未强制 rerun 所有增量任务。

本地材料：`.private/full-review/`，包括六组独立报告、主评审补充、CI 输出、脚本测试和 `ProtocolProbe.java` / `protocol-probe.log`。这些路径不会加入公开 Git；已有 `.pi/` 未跟踪内容未改动。

## 建议执行顺序

1. **发布前**：R01 认证门控；R02/R03 协议分配与对象图预算。
2. **连接/隐私可靠性**：R04 跨会话清理；R05/R06 取消与资源所有权；R07 视频连接归属。
3. **车机安全呈现**：R08 清除失效导航卡片，先通过既有接口证据确定“只清卡片”的语义，再安排实车验证。
4. **用户操作恢复与格式**：R09–R12；C01 在可模拟网关或获得固件失败证据后落实恢复策略。

每项先增加能失败的回归用例再修复；修复后重跑完整 CI。需要车机确认的项目应保留单独验收清单，不能以单测通过替代物理显示、录音停止和重连验收。
