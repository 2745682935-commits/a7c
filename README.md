# Sony A7C 极简 USB 监看 App（免采集卡）

专为索尼 A7C 打造的轻量级安卓实时预览监看 App，直接通过 **Type-C 数据线（USB PTP 电脑遥控协议）** 连接，不需要采集卡，不走延迟高的 Wi-Fi。

## 云端免费编译出 APK 步骤（无需安装 Android Studio）
1. 登录 [GitHub](https://github.com)，点右上角 `+` → **New repository**，建一个空仓库（如 `a7c-monitor`）。
2. 解压本压缩包，把里面的所有文件和文件夹（**注意包含 `.github` 文件夹**）上传到仓库并提交。
3. 点仓库顶部的 **Actions**，等 1~2 分钟构建变绿后点进去。
4. 在页面最底部 **Artifacts** 点击 **`SonyA7C-LiveMonitor-APK`** 下载，解压出 `app-debug.apk` 传到手机安装。

## 索尼 A7C 相机端设置
1. `MENU` → 网络 → **使用智能手机控制**：设为 **关**
2. `MENU` → 网络 → **电脑遥控功能** → **电脑遥控**：设为 **开**（连接方式选 **USB**）
3. `MENU` → 设置 → **USB电源供给**：设为 **关**（防止相机抢手机电导致断开）
4. 安卓手机开启 OTG，用双头 Type-C 数据线连上相机，打开 App 点允许 USB 权限即可。
