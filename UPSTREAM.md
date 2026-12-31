# momoBox 上游记录

- 上游仓库：https://github.com/Efah-Dev/NextBox-Android
- 上游版本：v3.0.7（NextBox-core 1.0.4，sing-box 1.15.0-beta.6）
- 上游 commit：231572fe95f93581f6c2a0c8169b5819c80bee57（2026-12-27）
- 许可证：GPL-3.0（仓库 LICENSE 完整保留）
- momoBox 版本：1.0.1 / versionCode 10002，包名 dev.momobox.app
- 同步方式：fetch 上游后 merge/rebase 上游新提交；品牌改动集中在
  app_name / 图标 / 主题 / 包名 / Updater 禁用 / 可见文案。
- libbox.aar：复用此前 NextBox-core 1.0.4 构建件（app/libs/libbox.aar，
  .gitignore 忽略，未入库）；正式发布前应从 core/ 源码重编。

## 本次 GitHub 快照未包含的二进制文件

2026-12-31 首次推送经 Muse GitHub 连接器 snapshot 完成，该通道仅支持
UTF-8 文本文件。以下 17 个二进制文件未包含，需从上游仓库同路径取回
（图标为 momoBox 银白猫新图标，需从本地构建产物恢复或重新生成）：

- docs/preview.png、docs/preview-en.png、docs/logo.png
- core/nextbox/internal/ruleset/data/geosite-geolocation-!cn.srs
- core/nextbox/internal/ruleset/data/geosite-cn.srs
- core/nextbox/internal/ruleset/data/geoip-cn.srs
- gradle/wrapper/gradle-wrapper.jar
- app/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png
- app/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher_round.png

图标的矢量源在 app/src/main/res/drawable/（ic_momocat 等），已随源码推送。
