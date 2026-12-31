# momoBox 上游记录

- 上游仓库：https://github.com/Efah-Dev/NextBox-Android
- 上游版本：v3.0.7（NextBox-core 1.0.4，sing-box 1.15.0-beta.6）
- 上游 commit：231572fe95f93581f6c2a0c8169b5819c80bee57（2026-12-27）
- 许可证：GPL-3.0（仓库 LICENSE 完整保留）；第三方声明见 THIRD_PARTY_NOTICES.md
- momoBox 仓库：https://github.com/momo4898723/momoBox（独立分支，非 NextBox 官方原版）
- momoBox 版本：1.0.3 / versionCode 10004，包名 dev.momobox.app
- 同步方式：fetch 上游后 merge/rebase 上游新提交；品牌改动集中在
  app_name / 图标 / 主题 / 包名 / Updater 禁用 / 可见文案 / README。

## momoBox 修改内容（相对上游 v3.0.7）

- 品牌：应用名 momoBox，银白猫 + 暖金光晕图标（矢量源
  app/src/main/res/drawable/ic_momocat.xml），深色启动页，粉色爪印删除。
- 主题：默认深色，暖金 #D4A24E + 银白 #C0C8D4 双色；背景 #10131A、
  卡片 #1A1E27、文字 #E8ECF1。内核默认值在
  core/nextbox/internal/store/model.go（DefaultSettings）与 store.go
  （新装 duo）；旧版粉色默认由 ThemeMigration 一次性迁移，保存失败重试，
  不覆盖用户自定义颜色。
- 独立性：包名 dev.momobox.app，与原版共存、数据不共享。
- 更新：上游自动更新禁用（Updater no-op，关于页无更新入口），避免覆盖成原版。
- README/README_EN 改为 momoBox，下载/Issue 指向本仓库，上游署名保留。

## 构建依赖与可复现构建

- `app/libs/libbox.aar` 不入库（.gitignore 忽略），由源码生成：
  `bash core/build-core.sh`（需 Go 1.25+、Android NDK r28+、
  gomobile/gobind v0.1.12），产物为 NextBox-core 1.0.4 内核库。
- GitHub Actions `.github/workflows/build.yml`（手动触发）完整复现：
  Go 单元测试 → 从源码重编 libbox.aar → assembleRelease → 上传 APK artifact。
  无签名 secrets 时为 debug 签名，仅作内测；正式签名需 KEYSTORE_* secrets
  或本地 keystore.properties（均不入库）。
- 本地构建：`bash core/build-core.sh && ./gradlew assembleRelease`
  （JDK 21、Android SDK Platform 37、build-tools 36+）。
- 二进制资源（mipmap 图标 PNG、.srs 规则集、docs 图片、gradle-wrapper.jar）
  已全部入库；图标矢量源在 drawable/ 可重新生成。
