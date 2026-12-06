# GPS 与 Garmin 轮速对比实验

## 页面与操作

启动后有“实时对比”“实验记录”“设置”三个入口。旧 IMU 和独立 GNSS 工具保留在设置中。

1. 在设置中启用实时采集，允许精确定位与附近设备权限，按需允许通知。打开手机定位和蓝牙。转动车轮唤醒 Garmin Speed Sensor 2，扫描选择设备，等待已连接。服务发现阶段确认标准 CSC 1816 / 2A5B 与通知订阅。扫描显示的候选设备不代表已通过 Garmin 品牌认证。
2. 设置有效滚动轮周长，单位 mm。记录期间限制修改关键配置；停止后修改只影响实时预览和下一次实验，历史元数据保持原值。
3. 实时页同等显示蓝色 GPS 和橙色 Garmin 轮速，单位 km/h。无效或超过 3 秒的新鲜度阈值显示“—”。同时显示连接、记录状态、最近更新年龄、GPS 有效计数、BLE 通知数及最新交付延迟。
4. 点击固定底部“开始记录”，填写名称、场景（加速、减速、匀速、混合）及备注。每次产生独立 UUID 和文件夹。开始时重新建立轮速基准，不把前次数据拼入新实验。
5. 点击“停止并保存记录”，等待保存结束后使用“查看本次实验”，或在实验记录中打开历史实验。
6. 详情可编辑名称、场景及备注、选择时间范围、查看明细、分享 ZIP，也可以经过确认删除实验。

## 记录生命周期

GPS 和 CSC 采集已从 Activity 移入 ComparisonService，复用原有 WheelCalculator、ExperimentFiles 和 ImuArchive。前台服务声明 location 与 connectedDevice 类型，显示持续通知，使用部分唤醒锁。用户在前台授权后启动，切换页面、旋转屏幕或锁屏不会主动停止实验。通知的结束采集和设置中的结束后台采集会停止并关闭数据文件。系统强杀可能导致尾部未刷新数据丢失，不自动重启或伪装连续数据。

服务未运行而历史 metadata 仍标记 recording 时，界面提示异常中断。存储不足或写入队列溢出时停止并提示。真机后台策略、通知权限和低电量模式仍需专项验证。实时监测本身也会使用定位，结束后可在设置关闭后台采集。

UI 每 500 ms 更新显示，服务每 250 ms 发布状态快照。原始回调与后台文件写入独立于界面刷新。实际定位更新频率和 Garmin 通知频率由系统与设备决定。

## 曲线与配对

实时图展示最近 60 秒，横轴为相对当前实验起点的手机接收时间，单位 s；未开始实验时相对本次实时监测起点。纵轴为 km/h，GPS 蓝色、轮速橙色。无效值、分段变化和超过 3 秒的原始缺口断线。点击可查看接收时间附近 ±1 秒内的最近值。

详情图支持拖动、双指缩放和按钮缩放，滑块选择分析及明细范围。大记录仅图形采用分桶极值简化，遇到混合缺口的桶断开，明细与原始文件不减少。图中不声称已经同步传感器事件时钟。“测量时间对比”入口保持禁用，原因是尚无可信时钟映射。

明细以每条 GPS 原始样本为一行，Garmin 采用手机接收时间 ±1 秒内最近值配对，允许多条 GPS 对应同一轮速值，无插值。最近记录无效时不跨越该无效记录寻找远处的有效值。过期或缺失显示“—”及原因。差值为 GPS − Garmin，单位 km/h，明确属于接收时间口径。

默认紧凑明细每页 25 条。点击单条显示 GPS 测量时间、接收时间、交付延迟和轮速区间。完整表格可横向滚动，左侧时间列固定。列表本身每页 20 个实验。CSV 读取、配对、统计索引及导出在 IO 执行器完成。

## 文件与单位

每次实验写入应用私有 wheel/experiment_日期毫秒_UUID 目录，导出 ZIP：

- metadata.json 保存 UUID、名称、场景、备注、手机型号、Android 与 App 版本、设备标识、轮周长 mm、定位请求配置、起止单调时间、日期时间及采样计数。schema_version 为 2，兼容旧版本记录。
- gps_raw.csv 每次定位回调一行，原有字段保留。received_ns 为回调入口单调纳秒；fix_ns 为 Location.elapsedRealtimeNanos；fix_unix_ms 为日期时间；delivery_ns = received_ns − fix_ns。经纬度单位度，speed_m_s 与 speed_accuracy_m_s 单位 m/s，horizontal_accuracy_m 与 altitude_m 单位 m，bearing_deg 单位度。has_speed、valid、is_mock 分别标记速度存在性、速度数值与样本时间有效性、模拟定位来源。交付时间超过 3 秒或为负的 GPS 样本仍保留原始速度，但不进入有效曲线与配对。合法零速度保留。
- ble_raw.csv 每次 CSC 通知一行，包括 received_ns、原始十六进制 hex、parse_status、flags、累计车轮转数 uint32、最近车轮事件时间 uint16 及可选曲柄字段。计时 tick 单位为 1/1024 秒。
- wheel.csv 保存接收时间、segment、status、区间起止相对 tick、中点相对秒、m/s 和 km/h 速度。速度是两次事件之间的平均速度。重复通知保留状态行，速度为空。
- events.csv 保存连接、订阅、断线、GPS 开关和开始停止等事件与手机单调纳秒时间。
- aligned.csv 在分享时按选定范围重新生成，包含每条 GPS 的时间、速度、配对轮速、速度差、轮速区间、配对方式、插值标记和有效性。选定范围仅影响派生表，完整原始文件始终导出。
- analysis.json 在分享时生成，保存待分析状态、原因、正负号约定、时间范围、配对数量及 GPS 交付延迟均值。没有伪造的响应延迟结果。

原始时间戳以 Long 整数直接写出，导入分析工具时使用 int64。缺失数值为空，不把缺失当零。墙钟仅辅助关联和显示，时间差统一使用 elapsedRealtimeNanos。墙钟采样区间半宽只反映本机读取映射的不确定性，不代表跨设备同步误差。

## CSC 有效性与恢复

继续使用标准 Flags 和小端无符号解析。轮速 = 轮周长 m × 转数增量 ÷ 事件时间增量 s。uint16 事件时间每 64 秒回绕。超过 20 秒没有新事件、接收时间倒退、明显重置、不一致或超过 50 m/s 时重建基准。新连接、重新订阅和新实验均清除基准，先等待事件字段变化建立新基准，再从下一新事件计算速度。

标准 CSC 不允许累计车轮转数自然回绕，极靠近 uint32 边界的兼容处理保留 valid_counter_wrap_assumed 标记，新的界面配对排除该类假设样本，原始计算记录仍保留。长时间重复通知无法维持原计时连续性，断线和缺通知不写入实测零速度。

## 两种延迟

GPS 交付延迟是本机回调接收时间减去定位样本测量时间，界面按 ms 展示，可独立统计。它不能代表整个 GPS 速度响应延迟。

GPS 相对轮速响应延迟需通过一段加减速曲线评估，正数表示 GPS 滞后。目前未实现经过验证的响应时延算法，详情和列表诚实显示待分析；数据不足时给出原因。轮速计内部时钟与手机没有共同起点，接收时间配对混入了蓝牙传输影响。不能通过曲线平移校准时钟之后，声称得到了独立的 GPS 绝对延迟。

## 主要修改文件

- HomeActivity.kt 为实时对比、实验记录、设置三个入口。
- ComparisonService.kt 接管前台 GPS / CSC 采集及状态快照；WheelExperimentActivity.kt 保留旧入口跳转。
- ComparisonUi.kt 与 ComparisonChart.kt 提供主题感知的界面组件和接收时间双曲线。
- ComparisonDetailActivity.kt 实现实验概览、范围选择、分析状态和分页明细。
- ComparisonData.kt、ComparisonRangeIndex.kt、ComparisonRepository.kt 实现配对、后台统计、元数据编辑、删除及派生导出。
- AndroidManifest.xml 增加前台服务类型、权限及详情页；values/themes.xml、values/colors.xml 与 values-night/colors.xml 提供日夜主题及固定通道颜色。
- ExperimentUi.kt、ImuActivity.kt 和 MainActivity.kt 配合新主题与 GPS 通道颜色。
- ComparisonDataTest.kt 与 ComparisonFlowTest.kt 覆盖纯逻辑和 Android 流程，MainActivityTest.kt 明确设置并恢复定位来源以隔离首次弹窗。
- 本说明及 IMU采集操作与验证.md 更新新入口与操作方式。

## 构建与验证

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
.\gradlew.bat :app:connectedDebugAndroidTest
```

新增单元测试验证接收时间配对阈值、无效样本阻断、新鲜度、纳秒整数精度、CSV 缺失、重复轮速跳过、分段与图形缺口、极值保留、范围计数及交付统计。原 CSC、IMU 与 ZIP 测试继续执行。

模拟器用于页面导航、空状态、深色模式、小屏和字体放大检查。传感器真实吞吐、GPS 与 Garmin 同车采集、蓝牙断线重连、轮周长标定、锁屏长时间记录、系统省电及存储不足，需要真机与 Garmin 完成。没有注入生产演示速度，也没有承诺未经测量的精度或响应延迟。
