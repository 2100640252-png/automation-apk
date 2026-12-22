import Foundation

enum Proxy {
    /// 给 URLSession 配代理：HTTP 走 HTTP/HTTPS 代理键，SOCKS5 走 SOCKS 键。
    static func session(for node: NodeItem, timeout: TimeInterval = 6) -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeout
        config.timeoutIntervalForResource = timeout + 4
        var dict: [String: Any] = [:]
        if node.proto == .socks5 {
            dict["SOCKSEnable"] = 1
            dict["SOCKSProxy"] = node.host
            dict["SOCKSPort"] = node.port
        } else {
            dict["HTTPEnable"] = 1
            dict["HTTPProxy"] = node.host
            dict["HTTPPort"] = node.port
            dict["HTTPSEnable"] = 1
            dict["HTTPSProxy"] = node.host
            dict["HTTPSPort"] = node.port
        }
        config.connectionProxyDictionary = dict
        return URLSession(configuration: config)
    }

    /// 经代理请求 generate_204 测延迟，通了再下载 2MB 测速度。
    static func test(_ node: NodeItem) async -> NodeItem {
        var result = node
        result.tested = true
        guard node.proto.usableInApp else { return result }
        let session = session(for: node)
        let start = Date()
        do {
            var req = URLRequest(url: URL(string: "https://www.gstatic.com/generate_204")!)
            req.timeoutInterval = 6
            let (_, resp) = try await session.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            guard code == 204 || code == 200 else { return result }
            result.alive = true
            result.latencyMs = Int(Date().timeIntervalSince(start) * 1000)
        } catch {
            return result
        }
        // 下载测速（限时，下载多少算多少）
        do {
            var req = URLRequest(url: URL(string: "https://speed.cloudflare.com/__down?bytes=2000000")!)
            req.timeoutInterval = 8
            let dlStart = Date()
            let (data, _) = try await session.data(for: req)
            let secs = max(Date().timeIntervalSince(dlStart), 0.05)
            if data.count > 10_000 {
                result.speedMBps = Double(data.count) / 1_000_000.0 / secs
            }
        } catch {
            // 速度测不出不影响连通结论
        }
        return result
    }

    /// 经代理抓网页（内置浏览器用）。返回 HTML 文本和最终 URL。
    static func fetchHTML(node: NodeItem, url: URL) async throws -> (String, URL) {
        let session = session(for: node, timeout: 15)
        var req = URLRequest(url: url)
        req.timeoutInterval = 15
        req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15",
                     forHTTPHeaderField: "User-Agent")
        let (data, resp) = try await session.data(for: req)
        let finalURL = resp.url ?? url
        let html = String(data: data, encoding: .utf8)
            ?? String(data: data, encoding: .isoLatin1)
            ?? "<html><body>页面内容无法解码（\(data.count) 字节）</body></html>"
        return (html, finalURL)
    }
}
