import SwiftUI

@MainActor
final class PoolViewModel: ObservableObject {
    @Published var nodes: [NodeItem] = []
    @Published var status = "未刷新。点下面大按钮，联网拉节点并测速。"
    @Published var busy = false
    @Published var progressText = ""
    @Published var countryFilter = "ALL"
    @Published var onlyUsable = true

    var filtered: [NodeItem] {
        nodes.filter { node in
            if countryFilter != "ALL" && node.country != countryFilter { return false }
            if onlyUsable && !node.proto.usableInApp { return false }
            return true
        }
    }

    var aliveCount: Int { nodes.filter { $0.alive }.count }

    func refreshAndTest() async {
        guard !busy else { return }
        busy = true
        status = "刷新节点源中（大陆镜像竞速）…"
        progressText = ""
        let (fetched, ok, total) = await Sources.refresh { done, all in
            Task { @MainActor in self.progressText = "源 \(done)/\(all)" }
        }
        nodes = fetched
        status = "刷新成功 \(ok)/\(total) 源，拉到 \(fetched.count) 条。测速中…"

        // 只测 App 内能用的 HTTP/SOCKS，家宽优先，上限 120，并发 10
        var candidates = fetched.filter { $0.proto.usableInApp }
        candidates.sort { a, b in
            if a.residential != b.residential { return a.residential }
            return a.country < b.country
        }
        candidates = Array(candidates.prefix(120))
        var testedCount = 0
        var index = 0
        while index < candidates.count {
            let batch = Array(candidates[index..<min(index + 10, candidates.count)])
            index += batch.count
            let results = await withTaskGroup(of: NodeItem.self) { group in
                for node in batch {
                    group.addTask { await Proxy.test(node) }
                }
                var out: [NodeItem] = []
                for await r in group { out.append(r) }
                return out
            }
            for r in results {
                testedCount += 1
                if let i = nodes.firstIndex(where: { $0.id == r.id }) {
                    nodes[i] = r
                }
            }
            progressText = "已测 \(testedCount)/\(candidates.count) · 通 \(aliveCount)"
            sortNodes()
        }
        progressText = ""
        if aliveCount > 0 {
            status = "测速完成：\(aliveCount) 个能用。点节点用代理浏览器打开网页。"
        } else {
            status = "测速完成：这批没有测通的。免费节点存活低，过会儿再刷新，或关掉“只看能用”看全部。"
        }
        busy = false
    }

    func sortNodes() {
        nodes.sort { a, b in
            if a.alive != b.alive { return a.alive }
            let sa = a.speedMBps ?? -1, sb = b.speedMBps ?? -1
            if sa != sb { return sa > sb }
            if a.residential != b.residential { return a.residential }
            return a.name < b.name
        }
    }
}

struct ContentView: View {
    @StateObject var vm = PoolViewModel()

    var body: some View {
        NavigationView {
            ZStack {
                Color(red: 0.05, green: 0.07, blue: 0.12).ignoresSafeArea()
                VStack(spacing: 14) {
                    Text(vm.aliveCount > 0 ? "已找到 \(vm.aliveCount) 个可用" : "节点池")
                        .font(.system(size: 30, weight: .bold))
                        .foregroundColor(.white)
                    Text(vm.status)
                        .font(.subheadline)
                        .foregroundColor(.white.opacity(0.75))
                        .multilineTextAlignment(.center)
                    if !vm.progressText.isEmpty {
                        Text(vm.progressText)
                            .font(.footnote)
                            .foregroundColor(.cyan)
                    }

                    Button(action: { Task { await vm.refreshAndTest() } }) {
                        ZStack {
                            Circle()
                                .fill(LinearGradient(colors: [.cyan, .blue],
                                                     startPoint: .topLeading, endPoint: .bottomTrailing))
                                .frame(width: 150, height: 150)
                                .shadow(color: .cyan.opacity(0.5), radius: 18)
                            Text(vm.busy ? "测速中…" : "刷新测速")
                                .font(.system(size: 22, weight: .bold))
                                .foregroundColor(.white)
                        }
                    }
                    .disabled(vm.busy)

                    // 国家筛选
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            chip("全部", "ALL")
                            ForEach(kCountries, id: \.self) { cc in
                                chip(cc, cc)
                            }
                            Toggle("只看能用", isOn: $vm.onlyUsable)
                                .toggleStyle(.button)
                                .font(.footnote)
                        }
                        .padding(.horizontal, 4)
                    }

                    List(vm.filtered) { node in
                        NavigationLink(destination: destination(for: node)) {
                            NodeRow(node: node)
                        }
                        .listRowBackground(Color.white.opacity(0.06))
                    }
                    .listStyle(.plain)
                    .scrollContentBackground(.hidden)

                    NavigationLink(destination: WarpInfoView()) {
                        Text("WARP 说明 · iOS 限制说明")
                            .font(.footnote)
                            .foregroundColor(.cyan)
                    }
                }
                .padding()
            }
            .navigationBarHidden(true)
        }
        .navigationViewStyle(.stack)
    }

    @ViewBuilder
    func destination(for node: NodeItem) -> some View {
        if node.proto.usableInApp {
            BrowserView(node: node)
        } else {
            NodeDetailView(node: node)
        }
    }

    func chip(_ title: String, _ value: String) -> some View {
        Button(title) { vm.countryFilter = value }
            .font(.footnote.bold())
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(vm.countryFilter == value ? Color.cyan : Color.white.opacity(0.12))
            .foregroundColor(vm.countryFilter == value ? .black : .white)
            .cornerRadius(14)
    }
}

struct NodeRow: View {
    var node: NodeItem

    var speedColor: Color {
        guard let s = node.speedMBps else { return .gray }
        if s >= 2.0 { return .green }
        if s >= 0.5 { return .yellow }
        return .orange
    }

    var body: some View {
        HStack(spacing: 12) {
            Text(node.flag).font(.system(size: 26))
            VStack(alignment: .leading, spacing: 3) {
                Text(node.name)
                    .font(.subheadline.bold())
                    .foregroundColor(.white)
                    .lineLimit(1)
                HStack(spacing: 6) {
                    tag(node.countryName)
                    tag(node.proto.rawValue)
                    if node.residential { tag("家宽") }
                    if !node.proto.usableInApp { tag("仅列表") }
                }
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 3) {
                if let s = node.speedMBps {
                    Text(String(format: "%.1f MB/s", s))
                        .font(.subheadline.bold())
                        .foregroundColor(speedColor)
                } else if node.alive {
                    Text("能用").font(.subheadline.bold()).foregroundColor(.green)
                } else if node.tested {
                    Text("不通").font(.footnote).foregroundColor(.gray)
                } else {
                    Text("未测").font(.footnote).foregroundColor(.gray)
                }
                if let ms = node.latencyMs {
                    Text("\(ms) ms").font(.caption).foregroundColor(.white.opacity(0.6))
                }
            }
        }
        .padding(.vertical, 4)
    }

    func tag(_ text: String) -> some View {
        Text(text)
            .font(.caption2)
            .padding(.horizontal, 6).padding(.vertical, 2)
            .background(Color.white.opacity(0.12))
            .foregroundColor(.white.opacity(0.85))
            .cornerRadius(6)
    }
}

struct NodeDetailView: View {
    var node: NodeItem

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("\(node.flag) \(node.name)").font(.headline)
            Text("协议 \(node.proto.rawValue) · \(node.host):\(node.port)")
            Text("来源 \(node.source)")
            Text("这个协议在 iOS 免费签名下连不了：系统 VPN 需要苹果的 Network Extension 权限，免费个人签名没有。节点链接可以复制到安卓版节点池用。")
                .foregroundColor(.secondary)
            Button("复制节点链接") {
                UIPasteboard.general.string = node.rawLink
            }
            .buttonStyle(.borderedProminent)
            Spacer()
        }
        .padding()
        .navigationTitle("节点详情")
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct WarpInfoView: View {
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("先说清 iOS 限制").font(.title3.bold())
                Text("免费个人签名（AltStore 用自己的 Apple ID 签）没有 Network Extension 权限，所以这个 App 做不了系统级 VPN，其他 App 的流量不会走这里。能用的是：刷新节点、HTTP/SOCKS 节点测速、App 内置代理浏览器。")
                Text("WARP 怎么用").font(.title3.bold())
                Text("WARP 是 Cloudflare 的免费服务。iOS 上直接装官方 App「1.1.1.1: Faster Internet」，它有正式签名和 VPN 权限，打开就能全系统走 WARP，不用这个 App 生成。安卓版节点池里的自建 WARP 线路是机房出口，不算住宅。")
                Text("签名说明").font(.title3.bold())
                Text("AltStore 免费签名 7 天过期。电脑开着 AltServer、手机和电脑同一 WiFi 时 AltStore 会自动续签；过期打不开就重新用 AltStore 装一次。")
                Spacer()
            }
            .padding()
        }
        .navigationTitle("说明")
        .navigationBarTitleDisplayMode(.inline)
    }
}
