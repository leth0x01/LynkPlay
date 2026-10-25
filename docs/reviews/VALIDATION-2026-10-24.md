# 续接验证：2026-10-24

基线 `4acb15f569346bd1f4c36d66f4313a99c4eea2e2`；沿用主工作区，不重套旧 worktree 补丁。本文是 [交接](HANDOFF-2026-10-24.md) 之后的实际结果，不改变旧失败的历史记录。

**验收结论：完整 CI、限定范围独立复审、各组最终确认及最后独立门禁均 APPROVE；允许按 51 个精确交付文件本地提交，不 push。R08 等明确残余保持开放，本文不构成全部问题关闭声明。**

## 失败闭环

| 实测 | 结果与处置 |
| --- | --- |
| shared 定向第一轮 | 21 项、1 失败。GETANCHOR 的内部 `Response.status=null` 按生产合同由 buildResponse 默认编码为 200；改断言实际 wire 的 RTSP/1.0、200、OK，保留四组 fraction 位模式和字段断言，不修改生产返回语义 |
| common 定向第一轮 | 权限测试引用隐藏 SDK getter 导致编译失败；精确断言 Robolectric 4.17 固定的 permission-controller 包名，保留 action、权限 extras、无重复/提前投影断言 |
| common 定向第二轮 | DashboardContentDeliveryTest 15 项、NotificationPermissionRecoveryTest 12 项，全部通过；最新 common fixture 真实 M1–M4 和加密 OPTIONS，无反射认证态 |
| Home 定向第一、二轮 | 32 项中 2 失败。Host 夹具仅写真实 mAppWidgetId 未同步 shadow ID；补 setAppWidget 后 provider 检查通过，继而暴露 options 合同差异：框架将外部尺寸扣除 host padding 后发布给 provider |
| Home 定向第三轮 | 32 项全部通过。保留 provider 字段/绑定 ID/持久状态断言，增加 ID>0 且等于真实分配 ID；actual options 按框架 padding 合同精确检查，不删除断言 |
| shared 扩展定向 | Buffered 12、HUD 9、Connection 15、CH341 3、CurrentScreen 10、ScreenAdmission 12，共 61 项全部通过 |
| HUD 顺序回归 | 与旧 BydHudBridgeTest 同跑，重现全部 9 项 setUp NPE：旧测试保留单例 application context，新的 wrapper 未接到 bind。仅隔离夹具 context/binding，新增 initialize 确实一次绑定断言，并健壮清理 setUp 失败路径；重跑 10 项全部通过，真实 Binder/Parcel 断言保留 |

本次续接源码编辑限于上述测试，未降低生产认证、安全门控或固件命令约束。交接前集成的生产补丁仍需结合下述范围复审验收。

## 完整验证

使用 SDK `D:/AndroidSdk` 和完整 JDK 25，串行调度一个 Gradle 进程，执行 AGENTS.md 全部任务：

```sh
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :home:testDebugUnitTest \
  :mobile:lintDebug :home:lintDebug :maphost:lintDebug \
  :mobile:assembleDebug :home:assembleDebug :maphost:assembleDebug \
  -Porg.gradle.java.installations.auto-detect=false \
  -Porg.gradle.java.installations.paths="$JAVA_HOME" --stacktrace
uv run --locked scripts/check_public_tree.py
uv run --locked python -m unittest discover -s scripts/tests -v
```

实际结果：**BUILD SUCCESSFUL in 6m 16s**；259 个任务（53 executed、206 up-to-date）。三个单测任务本轮均执行，不是沿用交接旧 XML。

| 模块/检查 | 实际结果 |
| --- | --- |
| shared | 1774 tests，0 failure/error，0 skipped |
| common | 1797 tests，0 failure/error，1 skipped |
| home | 38 tests，0 failure/error，0 skipped |
| 合计 | 3609 tests，3608 通过、1 跳过 |
| mobile/home/maphost lintDebug | 全部通过；不代表没有 warning |
| mobile/home/maphost assembleDebug | 全部通过，含增量复用 |
| 公开树检查 | 通过；新增交付文件另扫未发现凭证容器或私钥块；精确暂存 51 项后再次检查通过，无 .pi/、.private/ 或构建产物 |
| Python 打包脚本 | 11 项全部通过 |
| diff whitespace | 工作区及暂存差异检查均无空白错误；暂存时 Git 对部分 LF 文件提示将转 CRLF，不是测试/空白失败 |

唯一 skip 是原有 `Lynk06VehicleProbeReportTest.reportDoesNotFollowUuidSymlinks`：Windows 无符号链接创建权限，测试原有 Assume 路径。未新增 skip 或削弱 symlink 断言；Linux CI 仍应执行此项。

本地溯源日志位于被忽略的 `.private/remediation/continue-*`，不提交日志、会话或构建产物。

## 截图实际检查

主评审在定向测试及完整 CI 后，均用 read 逐张查看 `samples/home/build/reports/home-ui/` 四张新 PNG：

- compact-ltr / compact-rtl-fallback：360×800dp、fontScale 1.5。CarPlay 单词完整，按钮竖排且地图保留空间；RTL action 顺序/时钟对齐确实镜像。
- full-ltr / full-rtl-fallback：1280×720dp、fontScale 1.5。按钮文字完整；RTL 两列及导航按钮、widget action 顺序镜像，不是仅改文件名。
- RTL 使用 Arabic 布局方向及英文 fallback；Home 无 Arabic 翻译。本证据不覆盖阿拉伯文字排版、Surface 地图内容、远端 widget 或实车。

| 图 | SHA-256 |
| --- | --- |
| compact-ltr-font150.png | e35fdfc83be5a0acb25ab183c07dd035955ba165a8e981836693c9ef96ff5c4e |
| compact-rtl-fallback-font150.png | ee63c030ba6e1ce7dc192426c6601cba4f5ab35875ea4a9c3c5a81c3542efa5b |
| full-ltr-font150.png | c8549bf89df7d0a4b5d1654d1781948ab8674411f3013cdb9a1eabf060a1b62c |
| full-rtl-fallback-font150.png | 3c348afba9fcfe1f4ea57e86e7930c6bed40d65cdd8c1b222a1638f021113acd |

PNG 不进入源码提交；CI 已配置收集 home-ui 报告。

## 独立复审关卡

| 范围 | 状态 |
| --- | --- |
| R01 认证、R02/R03/R12 协议、R04 音频 | 团队最终限定 APPROVE：结合交接前静态批准与本次完整实跑结果，未发现范围内提交阻断 |
| R05/R06 最新连接返工 | 独立 APPROVE：reconnectIphone 不携 lifecycleLock 进入阻塞 close；startIphone 锁内摘取、锁外关闭、关闭后重查代次；真实 CSM 屏障回归通过 |
| R07 最新 handler 返工 | 独立 APPROVE：安装成功后在 callbacks 串行锁中逐次当前代检查；sink 不在 ownership 锁内调用；A取消/B成功/A迟到的真实 recovery 路由回归通过 |
| R08 本地恢复/C01 | 团队最终有限范围 APPROVE：HUD 顺序回归与完整 CI 通过；仅限局部软件补丁，原车撤销/实车恢复不在关闭范围 |
| 最新 Home/RTL | 新独立限定 APPROVE：文字按实测宽度分配/必要时竖排、320dp/2.0 保留地图空间、真实 RTL 配置与镜像断言；不沿用旧 UI APPROVE |
| 本轮测试修正/fixture/测试 JVM 配置 | 独立限定 APPROVE：确认未弱化断言、真实认证握手、widget 尺寸合同，以及 add-exports 仅作用于测试 JVM |
| 团队最终确认/提交前检查 | 最后独立门禁 APPROVE：复核各组签字、CI exit=0/日志/XML、主评审文字校正；51 项 manifest 与工作树一致且排除 .pi/、.private/、密钥/APK/构建输出。仅放行限定补丁，不关闭外部待证项 |

两项 Kimi 复审曾因 429 配额失败，空报告未计入签字；已用有界 DeepSeek 任务取得新的明确结论。另一个超出小任务预算的 UI 只读探索被终止，亦未计入批准。

主评审接受的非阻断后续建议：增加地图最小可用 dp 下限、M4 flush 阻塞/抛错与 M3+tail 确定性分块测试、首次 pair-setup 全流程覆盖。本轮不为清除非阻断建议而扩展改动。

主评审对测试复审文字的校正：完整 shared 测试通过不保证全部在同一个 JVM；实际另有两类 HUD 同跑的 10 项顺序回归通过。认证 fixture 预存已知 controller 公钥再完成真实 pair-verify，证明密钥持有者认证，不代表验证首次 pair-setup 或用户准入。复审中“connection 可能 null”的提示不成立：它是生产单例构造时初始化的非空 `val`；未据此添加无依据的生产/测试改动。

## 明确保留的边界

- **R08 原车“仅撤销卡片”接口仍待证，未完整解决**。本轮只修本地失效后同值恢复的节流，并保留诚实诊断；无 stopped、导航状态0、空假卡片等试探。
- C01 只对确认注册后的 start 失败退避恢复；真实网关恢复尚未实车验收，注册结果不明不盲重注册。
- R01 证明已配对密钥持有者认证，不证明用户授权；固定 pair-setup PIN/首次配对准入策略未改变。
- 首帧 5 秒默认期限等真实固件兼容性未验证。没有新增厂商接口/固件逆向、REA、采集或车机操作；为定位测试夹具合同，核对了本机已安装 Robolectric/Android 测试依赖的字节码实现，未触及厂商资料或推导新车机指令。
- 本轮只可能验收已限定、可证实的软件修复，不能宣称全部风险清零或完整实车验证。
