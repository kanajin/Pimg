# Pimg Android 本地优先客户端

## 0.13.0 大图整理（2026-12-01）

手机桌面启动 Pimg 后，有可读取的照片时直接进入整理页。照片按原比例完整显示，左右滑动翻张，轻点画面可收起或恢复工具栏和系统栏。左上角返回图库，轻点照片缩略图打开大图，长按可多选。图库的“整理照片”沿用当前分组和搜索条件，只浏览照片，左右翻张可跨越图库每页 72 项的边界。

底部横向分组栏可以新建或追加分组。复制经原有队列核验完成后显示下一张，最后一张停留在原位。已加入的分组带勾，复制失败会显示原因。上滑照片进入整份回收确认，取消会回到当前照片。“素材操作”提供标签与分组、图片裁剪和文件信息。图库的“图库操作”可授权、刷新或连接 NAS，底部保留本机、NAS 和传输入口。

安装包支持 Android 14 及以上。720 × 1600 的 Android 14 模拟器上，整理页为照片留出 720 × 1344 的区域，收起工具后为 720 × 1600。图片按比例居中，长宽比不同的部分留黑。一加 12 上新版界面的手势和显示效果待验收。[0.13 试用 APK](https://github.com/kanajin/Pimg/releases/download/android-v0.13.0/Pimg-Android-0.13.0.apk) · [整理页截图](evidence/android-photo-sort/portrait.png) · [图库截图](evidence/android-photo-sort/gallery.png) · [整理交互测试](evidence/android-photo-sort/PhotoSortAcceptance.txt)

在 Android 14 模拟器上从 0.12 覆盖升级后，测试照片保留了原分组和标签。最终安装包通过 206 项界面与本机媒体断言，覆盖整理手势、全屏旋转、多选拖放、音视频预览，以及分组改名和移除。[全屏截图](evidence/android-photo-sort/fullscreen.png) · [升级记录](evidence/android-photo-sort/upgrade.txt) · [完整测试记录](evidence/android-photo-sort/)



## 构建

在项目根目录加载 direnv 环境。构建脚本使用 Android SDK Platform 37.0、Build Tools 36.0.0，编译目标为 Java 17。本次发布的构建环境使用 JDK 25。可通过 `PIMG_ANDROID_SDK` 和 `PIMG_ANDROID_JDK` 指定两者的安装路径。

```sh
direnv allow
direnv exec . sh apps/android/build.sh
direnv exec . sh apps/android/build-tests.sh
```

应用输出到 `apps/android/artifacts/Pimg-Android-test.apk`。首次本地构建会生成独立签名，覆盖安装要求新旧 APK 使用同一签名。发行附件提供已签名的应用、对应的 Android 源码和 SHA-256 校验和。第三方 MP3 编码库的许可证和源代码随项目分发。[第三方组件](../apps/android/vendor/jump3r/)
