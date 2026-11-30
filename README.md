# dynamic-bot-heibox

[小黑盒社区](https://www.xiaoheihe.cn/app/bbs/home) 动态源插件，用于让 [dynamic-bot](https://github.com/Colter23/dynamic-bot) 订阅 小黑盒 用户的动态，并支持 小黑盒社区 链接解析

## 使用

### 安装

1. 从 Releases 中下载最新的版本
2. 放入 `./plugins` 中
3. 在 动态Bot后台 的 系统设置 - 插件管理 中扫描新插件

> 建议登录后再使用其他功能

### 订阅

在 内容管理 - 发布者和目标 中点击添加，发布者平台选择 `heibox · 小黑盒社区` 并填写UID/用户名点击搜索

### 构建

使用 JDK 21 构建，JAR 可以在 Java 17 或以上的 dynamic-bot 实例中运行。

```powershell
.\gradlew.bat test fatJar
```

---

欢迎提交 Issue 或 PR