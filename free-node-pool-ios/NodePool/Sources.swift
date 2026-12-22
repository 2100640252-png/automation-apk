import Foundation

struct NodeSource {
    var name: String
    var url: String
    var country: String // XX = 从名字猜
    var residential: Bool
    var fixedProtocol: NodeProtocol? // 代理列表 ip:port 行用
}

enum Sources {
    static func all() -> [NodeSource] {
        var list: [NodeSource] = []
        // 家宽分类源（六国，有文件自动收，404 跳过）
        for cc in kCountries {
            list.append(NodeSource(name: "freesub-v2-\(cc)家宽",
                url: "https://raw.githubusercontent.com/cheshi888/freesub-v2/main/output/residential-by-country/\(cc).txt",
                country: cc, residential: true, fixedProtocol: nil))
            list.append(NodeSource(name: "freeip-\(cc)家宽",
                url: "https://raw.githubusercontent.com/Butterfiy810906/freeip/main/output/residential-by-country/\(cc).txt",
                country: cc, residential: true, fixedProtocol: nil))
        }
        // 六国 HTTP/SOCKS 代理列表（可能住宅、混机房，不冒充家宽）
        for cc in kCountries {
            let lower = cc.lowercased()
            list.append(NodeSource(name: "proxyscrape-\(cc)-socks5",
                url: "https://raw.githubusercontent.com/ProxyScrape/free-proxy-list/main/proxies/countries/\(lower)/socks5/data.txt",
                country: cc, residential: false, fixedProtocol: .socks5))
            list.append(NodeSource(name: "proxyscrape-\(cc)-http",
                url: "https://raw.githubusercontent.com/ProxyScrape/free-proxy-list/main/proxies/countries/\(lower)/http/data.txt",
                country: cc, residential: false, fixedProtocol: .http))
            list.append(NodeSource(name: "vmheaven-\(cc)-socks5",
                url: "https://raw.githubusercontent.com/vmheaven/VMHeaven.io-Free-Proxy-List/main/Country/\(cc)/socks5.txt",
                country: cc, residential: false, fixedProtocol: .socks5))
            list.append(NodeSource(name: "mzyui-\(cc)-socks5",
                url: "https://raw.githubusercontent.com/mzyui/proxy-list/main/output/by-country/\(lower)-socks5.txt",
                country: cc, residential: false, fixedProtocol: .socks5))
            list.append(NodeSource(name: "mzyui-\(cc)-http",
                url: "https://raw.githubusercontent.com/mzyui/proxy-list/main/output/by-country/\(lower)-http.txt",
                country: cc, residential: false, fixedProtocol: .http))
        }
        // 公开订阅（协议节点 iOS 内只能列表查看，连通靠安卓版/付费签名）
        let subs: [(String, String)] = [
            ("acaesub", "https://raw.githubusercontent.com/meroseem/acaesub/main/output/v2ray.txt"),
            ("SS-Collector", "https://raw.githubusercontent.com/lagzian/SS-Collector/main/configs/subscription-all.b64"),
            ("0xRadikal-top100", "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/top100.txt"),
            ("iboxz-mix", "https://raw.githubusercontent.com/iboxz/free-v2ray-collector/main/main/mix.txt"),
            ("Pawdroid", "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/static/sub_en"),
        ]
        for (name, url) in subs {
            list.append(NodeSource(name: name, url: url, country: "XX", residential: false, fixedProtocol: nil))
        }
        return list
    }

    /// raw.githubusercontent 大陆直连慢/不通，镜像竞速：谁先成功用谁。
    static func mirrorURLs(_ raw: String) -> [URL] {
        var urls: [URL] = []
        let prefix = "https://raw.githubusercontent.com/"
        if raw.hasPrefix(prefix) {
            let rest = String(raw.dropFirst(prefix.count))
            let parts = rest.split(separator: "/", maxSplits: 2).map(String.init)
            if parts.count == 3 {
                let user = parts[0], repo = parts[1], tail = parts[2]
                // tail = branch/path
                if let slash = tail.firstIndex(of: "/") {
                    let branch = String(tail[..<slash])
                    let path = String(tail[tail.index(after: slash)...])
                    for host in ["cdn.jsdelivr.net", "fastly.jsdelivr.net", "gcore.jsdelivr.net"] {
                        if let u = URL(string: "https://\(host)/gh/\(user)/\(repo)@\(branch)/\(path)") { urls.append(u) }
                    }
                    if let u = URL(string: "https://cdn.statically.io/gh/\(user)/\(repo)/\(branch)/\(path)") { urls.append(u) }
                }
            }
            if let u = URL(string: "https://gh-proxy.com/\(raw)") { urls.append(u) }
        }
        if let u = URL(string: raw) { urls.append(u) }
        return urls
    }

    static func fetchFirst(_ urls: [URL]) async -> String? {
        // 顺序竞速的简化版：并发发，取第一个成功（用 task group 收集全部再挑最快成功）
        await withTaskGroup(of: (Int, String?).self) { group in
            for (i, url) in urls.enumerated() {
                group.addTask {
                    var req = URLRequest(url: url)
                    req.timeoutInterval = 8
                    req.setValue("NodePool-iOS", forHTTPHeaderField: "User-Agent")
                    do {
                        let (data, resp) = try await URLSession.shared.data(for: req)
                        if let http = resp as? HTTPURLResponse, http.statusCode != 200 {
                            return (i, nil)
                        }
                        return (i, String(data: data, encoding: .utf8))
                    } catch {
                        return (i, nil)
                    }
                }
            }
            var results: [(Int, String)] = []
            for await (i, text) in group {
                if let text = text, !text.isEmpty {
                    results.append((i, text))
                    group.cancelAll()
                    break
                }
            }
            return results.first?.1
        }
    }

    static func refresh(progress: @escaping (Int, Int) -> Void) async -> (nodes: [NodeItem], okSources: Int, totalSources: Int) {
        let sources = all()
        var nodes: [NodeItem] = []
        var seen = Set<String>()
        var ok = 0
        var done = 0
        // 分批并发 8 个源
        var index = 0
        while index < sources.count {
            let batch = Array(sources[index..<min(index + 8, sources.count)])
            index += batch.count
            let batchResults = await withTaskGroup(of: (NodeSource, String?).self) { group in
                for src in batch {
                    group.addTask { (src, await fetchFirst(mirrorURLs(src.url))) }
                }
                var out: [(NodeSource, String?)] = []
                for await r in group { out.append(r) }
                return out
            }
            for (src, text) in batchResults {
                done += 1
                progress(done, sources.count)
                guard let text = text else { continue }
                let parsed = Parser.parse(text: text, source: src)
                if !parsed.isEmpty { ok += 1 }
                for node in parsed where !seen.contains(node.rawLink) {
                    seen.insert(node.rawLink)
                    nodes.append(node)
                }
            }
        }
        // 只保留六国 + 待确认里能用的，家宽排前
        nodes.sort {
            if $0.residential != $1.residential { return $0.residential }
            if $0.proto.usableInApp != $1.proto.usableInApp { return $0.proto.usableInApp }
            return $0.name < $1.name
        }
        return (nodes, ok, sources.count)
    }
}

enum Parser {
    static func parse(text: String, source: NodeSource) -> [NodeItem] {
        var body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        // 整包 base64 订阅
        if !body.contains("://"), let decoded = base64Decode(body), decoded.contains("://") {
            body = decoded
        }
        var out: [NodeItem] = []
        for rawLine in body.split(separator: "\n") {
            let line = rawLine.trimmingCharacters(in: .whitespaces)
            if line.isEmpty { continue }
            if let fixed = source.fixedProtocol {
                if let node = parseHostPort(line, proto: fixed, source: source) { out.append(node) }
            } else if line.contains("://") {
                if let node = parseLink(line, source: source) { out.append(node) }
            } else if let node = parseHostPort(line, proto: .socks5, source: source) {
                out.append(node)
            }
            if out.count >= 300 { break } // 单源上限，防列表爆炸
        }
        return out
    }

    static func base64Decode(_ s: String) -> String? {
        var t = s.replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        while t.count % 4 != 0 { t += "=" }
        guard let data = Data(base64Encoded: t) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func parseHostPort(_ line: String, proto: NodeProtocol, source: NodeSource) -> NodeItem? {
        // 形如 ip:port 或 socks5://ip:port 或 http://user:pass@ip:port
        var s = line
        if let range = s.range(of: "://") { s = String(s[range.upperBound...]) }
        if let at = s.lastIndex(of: "@") { s = String(s[s.index(after: at)...]) }
        s = s.split(separator: "/").first.map(String.init) ?? s
        let parts = s.split(separator: ":")
        guard parts.count == 2, let port = Int(parts[1]), port > 0, port < 65536 else { return nil }
        let host = String(parts[0])
        guard host.contains(".") else { return nil }
        let link = "\(proto == .socks5 ? "socks5" : "http")://\(host):\(port)"
        return NodeItem(name: "\(host):\(port)", proto: proto, host: host, port: port,
                        country: source.country, source: source.name,
                        residential: source.residential, rawLink: link)
    }

    static func parseLink(_ line: String, source: NodeSource) -> NodeItem? {
        guard let schemeEnd = line.range(of: "://") else { return nil }
        let scheme = String(line[..<schemeEnd.lowerBound]).lowercased()
        let proto: NodeProtocol
        switch scheme {
        case "vless": proto = .vless
        case "vmess": proto = .vmess
        case "trojan": proto = .trojan
        case "ss": proto = .shadowsocks
        case "hysteria2", "hy2": proto = .hysteria2
        case "tuic": proto = .tuic
        case "socks5", "socks": proto = .socks5
        case "http": proto = .http
        case "https": proto = .https
        default: return nil
        }
        var rest = String(line[schemeEnd.upperBound...])
        var name = ""
        if let hash = rest.firstIndex(of: "#") {
            name = String(rest[rest.index(after: hash)...]).removingPercentEncoding ?? ""
            rest = String(rest[..<hash])
        }
        if proto == .vmess {
            // vmess://base64(json)
            if let jsonText = base64Decode(rest),
               let data = jsonText.data(using: .utf8),
               let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               let host = obj["add"] as? String {
                let port = (obj["port"] as? Int) ?? Int(obj["port"] as? String ?? "") ?? 443
                let ps = (obj["ps"] as? String) ?? name
                return NodeItem(name: ps.isEmpty ? host : ps, proto: proto, host: host, port: port,
                                country: guessCountry(name: ps, fallback: source.country),
                                source: source.name, residential: source.residential, rawLink: line)
            }
            return nil
        }
        var authority = rest
        if let slash = authority.firstIndex(of: "/") { authority = String(authority[..<slash]) }
        if let q = authority.firstIndex(of: "?") { authority = String(authority[..<q]) }
        if let at = authority.lastIndex(of: "@") { authority = String(authority[authority.index(after: at)...]) }
        let parts = authority.split(separator: ":")
        guard parts.count >= 2, let port = Int(parts[parts.count - 1]) else { return nil }
        let host = parts.dropLast().joined(separator: ":")
            .replacingOccurrences(of: "[", with: "").replacingOccurrences(of: "]", with: "")
        guard !host.isEmpty else { return nil }
        return NodeItem(name: name.isEmpty ? "\(host):\(port)" : name, proto: proto, host: host, port: port,
                        country: guessCountry(name: name, fallback: source.country),
                        source: source.name, residential: source.residential, rawLink: line)
    }

    static func guessCountry(name: String, fallback: String) -> String {
        if fallback != "XX" { return fallback }
        let upper = name.uppercased()
        let keywords: [(String, [String])] = [
            ("HK", ["香港", "HONG KONG", "🇭🇰"]),
            ("JP", ["日本", "JAPAN", "TOKYO", "🇯🇵"]),
            ("US", ["美国", "USA", "UNITED STATES", "🇺🇸"]),
            ("DE", ["德国", "GERMANY", "🇩🇪"]),
            ("CA", ["加拿大", "CANADA", "🇨🇦"]),
            ("CN", ["中国", "CHINA", "🇨🇳"]),
        ]
        for (cc, words) in keywords {
            for w in words where upper.contains(w) { return cc }
        }
        return "XX"
    }
}
