import Foundation

enum NodeProtocol: String, CaseIterable, Identifiable {
    case http = "HTTP"
    case https = "HTTPS"
    case socks5 = "SOCKS5"
    case vless = "VLESS"
    case vmess = "VMess"
    case trojan = "Trojan"
    case shadowsocks = "Shadowsocks"
    case hysteria2 = "Hysteria2"
    case tuic = "TUIC"
    var id: String { rawValue }
    /// iOS 免费签名下只有 HTTP/SOCKS 能在 App 内真正走代理测速和浏览。
    var usableInApp: Bool { self == .http || self == .https || self == .socks5 }
}

struct NodeItem: Identifiable, Hashable {
    var id: String { rawLink }
    var name: String
    var proto: NodeProtocol
    var host: String
    var port: Int
    var country: String // DE/CA/US/JP/HK/CN/XX
    var source: String
    var residential: Bool
    var rawLink: String
    var latencyMs: Int? = nil
    var speedMBps: Double? = nil
    var tested: Bool = false
    var alive: Bool = false

    var flag: String {
        let cc = country.uppercased()
        guard cc.count == 2, cc != "XX" else { return "🌐" }
        var s = ""
        for ch in cc.unicodeScalars {
            if let scalar = UnicodeScalar(0x1F1E6 + (ch.value - 65)) {
                s.unicodeScalars.append(scalar)
            }
        }
        return s.isEmpty ? "🌐" : s
    }

    var countryName: String {
        switch country {
        case "DE": return "德国"
        case "CA": return "加拿大"
        case "US": return "美国"
        case "JP": return "日本"
        case "HK": return "香港"
        case "CN": return "中国"
        default: return "待确认"
        }
    }
}

let kCountries = ["DE", "CA", "US", "JP", "HK", "CN"]
