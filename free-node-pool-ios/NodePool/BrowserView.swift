import SwiftUI
import WebKit

/// 内置浏览器：页面经选中 HTTP/SOCKS 代理抓取后渲染。
/// 说明：免费签名没有系统 VPN，WKWebView 本身不能配代理，
/// 所以走 URLSession connectionProxyDictionary 抓 HTML 再显示；
/// 页面里的图片/脚本等子资源可能直连，复杂网页显示不完整，这是 iOS 免费签名的限制。
struct BrowserView: View {
    var node: NodeItem
    @State private var urlText = "https://www.google.com"
    @State private var html = ""
    @State private var baseURL: URL? = nil
    @State private var loading = false
    @State private var errorText = ""

    var body: some View {
        VStack(spacing: 10) {
            Text("\(node.flag) \(node.countryName) · \(node.proto.rawValue) · \(node.host):\(node.port)")
                .font(.footnote)
                .foregroundColor(.secondary)
            HStack {
                TextField("输入网址", text: $urlText)
                    .textFieldStyle(.roundedBorder)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)
                    .keyboardType(.URL)
                Button(loading ? "加载中" : "打开") { Task { await load() } }
                    .disabled(loading)
            }
            if !errorText.isEmpty {
                Text(errorText).font(.footnote).foregroundColor(.red)
            }
            if loading {
                ProgressView("经代理加载中…")
                Spacer()
            } else if html.isEmpty {
                Text("点“打开”，页面会经这个代理加载。\n子资源（图片/脚本）可能直连，复杂网页可能显示不完整。")
                    .font(.footnote).foregroundColor(.secondary)
                    .multilineTextAlignment(.center)
                Spacer()
            } else {
                WebView(html: html, baseURL: baseURL)
            }
        }
        .padding()
        .navigationTitle("代理浏览器")
        .navigationBarTitleDisplayMode(.inline)
    }

    func load() async {
        var text = urlText.trimmingCharacters(in: .whitespaces)
        if !text.hasPrefix("http://") && !text.hasPrefix("https://") {
            text = "https://" + text
        }
        guard let url = URL(string: text) else {
            errorText = "网址不对"
            return
        }
        loading = true
        errorText = ""
        do {
            let (page, finalURL) = try await Proxy.fetchHTML(node: node, url: url)
            html = page
            baseURL = finalURL
            urlText = finalURL.absoluteString
        } catch {
            errorText = "经代理加载失败：\(error.localizedDescription)。换一个节点试试。"
        }
        loading = false
    }
}

struct WebView: UIViewRepresentable {
    var html: String
    var baseURL: URL?

    func makeUIView(context: Context) -> WKWebView {
        WKWebView()
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        webView.loadHTMLString(html, baseURL: baseURL)
    }
}
