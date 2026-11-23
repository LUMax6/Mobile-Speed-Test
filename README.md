# 手机 GNSS 测速与记录

基于 Blue Square Speedometer 开发的 Android 测速工具，用于骑行场景下查看、记录和分析手机系统输出的速度。

## 主要功能

- GNSS 定位来源选择，支持 km/h、m/s、mph 和节，两位小数速度显示及全屏测速。
- 显示系统提供的速度精度估计和每条定位样本的接收年龄。
- 手动开始、停止记录，每次开始创建独立 CSV，文件名包含开始日期和时间。
- 选择本地记录、导出 CSV、通过 Android 分享交给其他应用上传。
- 导入或选择 CSV 绘制时间—速度曲线，支持旧版记录。
- 灰白主题，使用项目中的 Speed_signal.png 作为启动图标。

## 使用方法

1. 安装运行，开启手机定位并授予精确位置权限。
2. 选择 GNSS 定位来源，等待定位更新。
3. 点击开始记录，在主测速页或全屏测速页采集，结束后点击停止记录。
4. 打开“记录与分析”，选择文件，分析、导出或分享。

采集依赖测速页面的定位回调，切后台或进入分析页期间暂停采集。更新频率取决于系统和设备。记录存储在应用内部，卸载前应导出需要保留的数据。

## CSV 字段

|字段|含义|单位或格式|
|---|---|---|
|time_unix_ms|定位测量时间|Unix 毫秒|
|local_time|测量时间的本地时分秒|HH:mm:ss|
|latitude_deg|纬度|度|
|longitude_deg|经度|度|
|speed_m_s|系统地面速度|m/s|
|speed_accuracy_m_s|系统速度不确定度估计，约 68% 置信水平|m/s|
|data_age_ms|测量到回调接收的时间差|毫秒|
|fix_elapsed_realtime_ns|测量时刻的设备单调时间|纳秒|
|received_elapsed_realtime_ns|回调接收时刻的设备单调时间|纳秒|

未提供的速度、精度或无效年龄留空。年龄按两个单调时间戳相减计算，时间戳用于同一设备、同一开机周期内比较。数据年龄不等于系统全部动态滞后。旧文件可能缺少新增字段。

## 原理与实验说明

APP 读取 Android Location 中已解算的速度，界面的 GNSS 对应系统内部 GPS_PROVIDER，可使用设备支持的卫星系统。当前应用未实现逐星原始 GNSS 或 RINEX 采集。

速度精度估计与保留小数位均不能代替独立参考设备的实测验证。骑行时需考虑时间同步、动态滞后、安装点运动、遮挡及多路径。

汇报与原理材料位于 [specification](specification/)，阶段汇报见 [Speed.ipynb](specification/Speed.ipynb)。Notebook 查看需要支持 Jupyter 的阅读器。

## 构建

当前项目 compileSdk / targetSdk 为 37，minSdk 为 23，Java/Kotlin 目标版本为 17。使用 Android Studio 同步项目，并安装所需 Android SDK。

Windows 构建及单元测试：

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

Debug APK 位于 app/build/outputs/apk/debug/app-debug.apk。启动图标资源在构建时从根目录 Speed_signal.png 生成，该图片需随源码一起保留。

## 上游项目

本项目基于 [nhirokinet/bluesquarespeedometer](https://github.com/nhirokinet/bluesquarespeedometer)。上游发行版本可在 [Google Play](https://play.google.com/store/apps/details?id=net.nhiroki.bluesquarespeedometer) 和 [F-Droid](https://f-droid.org/en/packages/net.nhiroki.bluesquarespeedometer/) 获取，本仓库新增功能以本仓库构建结果为准。

上游截图：

<img src="./fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="240"> <img src="./fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="360">
