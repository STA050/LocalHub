# LocalHub Android App

零依赖原生客户端（框架 API，无 WebView），服务端仍跑在 NAS/电脑上，App 通过 REST API 连接。文件/剪贴板/图床/我的 四个原生页面。

功能：
- 记住多个服务器地址（家里局域网、Tailscale、DDNS…），打开时按顺序探测，自动连能通的那个
- 顶栏「切换地址」手动切换 / 管理地址（添加、修改、长按删除）
- 系统分享：相册/文件管理器分享文件或文字到 LocalHub，自动上传到当前能连上的服务器
- 网页内上传选文件、下载到系统「下载」目录、登录 Cookie 持久化

构建（不用 Gradle）：

```bash
JAVA_HOME=... ANDROID_HOME=... KEYSTORE=... KEYSTORE_PASS=... OUT=LocalHub.apk bash build-apk.sh
```

需要 JDK 17、Android SDK platform 34 + build-tools 34。签名密钥请妥善保管，
丢了就无法覆盖升级已安装的 App。也可以用 Android Studio 打开本目录走 Gradle 构建。
