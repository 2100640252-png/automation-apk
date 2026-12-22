# 节点池 iOS 版（AltStore 免费签名自用）

## 先认清限制（重要）

- **系统级 VPN 做不了。** iOS 的 VPN 需要苹果的 Network Extension 权限，免费个人签名（AltStore 用自己的 Apple ID 签）没有这个权限，签了名也连不了系统 VPN，其他 App 的流量不会走这个 App。
- 本 App 能做的：联网刷新节点源（大陆镜像竞速）、节点列表按国家/协议筛选、HTTP/SOCKS 节点测速（延迟+下载速度）、内置浏览器经选中 HTTP/SOCKS 代理打开网页。
- VLESS/VMess/Trojan/Shadowsocks/Hysteria2/TUIC 节点只能列表查看和复制链接，要连通请用安卓版节点池。
- 内置浏览器经 URLSession `connectionProxyDictionary` 抓页面渲染；页面子资源（图片/脚本）可能直连，复杂网页显示不完整。
- WARP：iOS 直接装 Cloudflare 官方 App「1.1.1.1: Faster Internet」，有正式签名和 VPN 权限，全系统可用；本 App 不生成 WARP 线路（安卓版的自建 WARP 是机房出口，不算住宅）。

## 功能

- 刷新：家宽分类源（freesub-v2/freeip 六国）+ 六国 HTTP/SOCKS 代理列表 + 公开订阅，jsDelivr 三域名/statically/gh-proxy 镜像竞速，未连 VPN 时大陆直连可刷。
- 国家只做 DE/CA/US/JP/HK/CN，界面深色大按钮+卡片列表，与安卓版风格一致。
- 测速：HTTP/SOCKS 节点经代理请求 generate_204 测延迟，通了下载 2MB 测速度，速度颜色分级（≥2.0 绿 / ≥0.5 黄 / 更慢橙）。

## 构建未签名 IPA

GitHub Actions macOS 工作流 `.github/workflows/build-ipa.yml`：XcodeGen 生成工程 → xcodebuild 关签名构建 → 打包 `NodePool.ipa`（未签名，AltStore 安装时用你的 Apple ID 自签）。本地有 Mac 也可：

```bash
brew install xcodegen
xcodegen generate
xcodebuild -project NodePool.xcodeproj -scheme NodePool -sdk iphoneos -configuration Release CODE_SIGNING_ALLOWED=NO build
```

## AltStore 安装步骤（中文）

1. 电脑（Windows/Mac）装 AltServer：官网 altstore.io 下载，Windows 还需从苹果官网装 iTunes 和 iCloud（不要用微软商店版）。
2. 手机用数据线连电脑，信任电脑；电脑 AltServer 图标菜单选 Install AltStore → 你的 iPhone，输入 Apple ID 和密码（只发给苹果签名用）。建议用小号 Apple ID。
3. 手机装好 AltStore 后，到「设置 → 通用 → VPN与设备管理」信任你的 Apple ID 开发者证书。
4. 把 `节点池-iOS.ipa` 传到手机（微信文件/隔空投送/文件 App 都行），在 AltStore 的 My Apps 页点左上角 +，选这个 IPA 安装，输入 Apple ID 签名。
5. **7 天过期**：免费签名 7 天后打不开。电脑开着 AltServer、手机和电脑同一 WiFi 时，AltStore 会自动续签（AltStore 设置里开 Background Refresh）；过期了就重复第 4 步重装，数据一般还在。
6. 免费 Apple ID 同时最多签 3 个 App（含 AltStore 本身），超了先删不用的。

## 说明

- Bundle ID `com.nodepool.ios`，AltStore 签名时会改成带你 Apple ID 后缀的 ID，正常。
- 节点都是公开免费源，存活率低、速度不保证；不要用免费节点登录重要账号。
