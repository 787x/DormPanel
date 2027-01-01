import Foundation

public struct ValidatedEndpoint: Equatable, Sendable {
  public let url: URL
  public let isHTTPS: Bool
  public let isPrivateOrLocal: Bool
  public let isKnownECSDefault: Bool
}

public enum EndpointPolicyError: LocalizedError, Equatable {
  case invalidURL
  case credentialsInURLNotAllowed
  case queryOrFragmentNotAllowed
  case unsupportedScheme
  case publicHTTPNotAllowed(host: String)
  case localHTTPRequiresConfirmation(host: String)

  public var errorDescription: String? {
    switch self {
    case .invalidURL:
      return "服务器地址格式无效，请输入完整地址（如 https://example.com）"
    case .credentialsInURLNotAllowed:
      return "地址中不得包含用户名或密码，请在下方表单输入"
    case .queryOrFragmentNotAllowed:
      return "地址中不得包含查询参数或锚点（? / #）"
    case .unsupportedScheme:
      return "仅支持 https:// 或受信任内网的 http:// 地址"
    case .publicHTTPNotAllowed(let host):
      return "公网地址 \(host) 必须使用 HTTPS，禁止明文 HTTP 传输凭据"
    case .localHTTPRequiresConfirmation(let host):
      return "地址 \(host) 使用明文 HTTP，请先确认内网安全风险后再继续"
    }
  }
}

public enum EndpointPolicy {
  public static let defaultECSHost = "100.93.75.119"

  public static func normalize(_ raw: String) -> String {
    raw.trimmingCharacters(in: .whitespacesAndNewlines)
  }

  public static func isPrivateOrLocalHost(_ rawHost: String) -> Bool {
    let host = rawHost.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
    if host == "localhost" || host == "::1" || host.hasSuffix(".local")
      || host.hasSuffix(".lan") || host.hasSuffix(".internal") || host.hasSuffix(".home.arpa")
    {
      return true
    }
    // IPv6 ULA (fc00::/7) and link-local (fe80::/10)
    if host.contains(":") {
      if host.hasPrefix("fc") || host.hasPrefix("fd") || host.hasPrefix("fe8")
        || host.hasPrefix("fe9") || host.hasPrefix("fea") || host.hasPrefix("feb")
      {
        return true
      }
      return false
    }
    // IPv4 private / loopback / link-local / CGNAT (Tailscale 100.64.0.0/10)
    let parts = host.split(separator: ".").compactMap { Int($0) }
    guard parts.count == 4, parts.allSatisfy({ $0 >= 0 && $0 <= 255 }) else { return false }
    let (a, b) = (parts[0], parts[1])
    if a == 10 { return true }
    if a == 127 { return true }
    if a == 192 && b == 168 { return true }
    if a == 172 && (16...31).contains(b) { return true }
    if a == 169 && b == 254 { return true }
    if a == 100 && (64...127).contains(b) { return true }
    return false
  }

  public static func validate(
    _ raw: String,
    allowInsecureLocalHTTP: Bool = false
  ) throws -> ValidatedEndpoint {
    let trimmed = normalize(raw)
    guard let url = URL(string: trimmed),
      let scheme = url.scheme?.lowercased(),
      let host = url.host,
      !host.isEmpty
    else {
      throw EndpointPolicyError.invalidURL
    }
    guard url.user == nil && url.password == nil else {
      throw EndpointPolicyError.credentialsInURLNotAllowed
    }
    guard url.query == nil && url.fragment == nil else {
      throw EndpointPolicyError.queryOrFragmentNotAllowed
    }
    guard scheme == "https" || scheme == "http" else {
      throw EndpointPolicyError.unsupportedScheme
    }
    let isPrivate = isPrivateOrLocalHost(host)
    let isDefaultECS = host.lowercased() == defaultECSHost
    if scheme == "https" {
      return ValidatedEndpoint(
        url: url, isHTTPS: true, isPrivateOrLocal: isPrivate, isKnownECSDefault: isDefaultECS)
    }
    guard isPrivate else {
      throw EndpointPolicyError.publicHTTPNotAllowed(host: host)
    }
    guard allowInsecureLocalHTTP else {
      throw EndpointPolicyError.localHTTPRequiresConfirmation(host: host)
    }
    return ValidatedEndpoint(
      url: url, isHTTPS: false, isPrivateOrLocal: true, isKnownECSDefault: isDefaultECS)
  }
}

public struct NetworkDiagnostic: Equatable, Sendable {
  public let category: String
  public let summary: String
  public let suggestion: String

  public init(category: String, summary: String, suggestion: String) {
    self.category = category
    self.summary = summary
    self.suggestion = suggestion
  }

  public static func diagnose(error: Error) -> NetworkDiagnostic {
    if let policyError = error as? EndpointPolicyError {
      return NetworkDiagnostic(
        category: "地址安全策略",
        summary: policyError.localizedDescription,
        suggestion: "公网部署请使用有效的 HTTPS 证书；局域网或加密内网部署可在确认风险后启用 HTTP。"
      )
    }
    if let urlError = error as? URLError {
      switch urlError.code {
      case .appTransportSecurityRequiresSecureConnection:
        return NetworkDiagnostic(
          category: "ATS 传输安全拦截",
          summary: "iOS 系统阻止了该地址的明文 HTTP 连接",
          suggestion: "iOS ATS 仅放行标准局域网（192.168.x.x / 10.x.x.x / .local），不支持为 IP 字面量（含 Tailscale 100.x）添加例外。请为服务器配置 HTTPS 域名反代。"
        )
      case .serverCertificateUntrusted, .serverCertificateHasBadDate,
        .serverCertificateNotYetValid, .serverCertificateHasUnknownRoot, .secureConnectionFailed:
        return NetworkDiagnostic(
          category: "TLS / 证书错误",
          summary: "HTTPS 证书校验失败（代码 \(urlError.code.rawValue)）",
          suggestion: "请检查服务器证书是否过期、域名是否匹配，或在系统设置中信任自签根证书（不建议关闭 TLS 验证）。"
        )
      case .cannotFindHost, .dnsLookupFailed:
        return NetworkDiagnostic(
          category: "DNS 解析失败",
          summary: "找不到服务器主机名",
          suggestion: "请核对域名拼写，并确认当前 Wi-Fi / 蜂窝网络或内网 VPN 已连接。"
        )
      case .cannotConnectToHost:
        return NetworkDiagnostic(
          category: "无法建立连接",
          summary: "服务器端口拒绝连接或不可达",
          suggestion: "请确认服务端已启动、端口号正确且防火墙已放行。"
        )
      case .timedOut:
        return NetworkDiagnostic(
          category: "连接超时",
          summary: "等待服务器响应超时",
          suggestion: "请检查网络延迟或服务端负载，确认内网隧道是否在线。"
        )
      case .notConnectedToInternet, .networkConnectionLost:
        return NetworkDiagnostic(
          category: "离线或网络中断",
          summary: "当前设备离线或网络已断开",
          suggestion: "本机修改已安全保存，网络恢复后将自动继续同步。"
        )
      default:
        return NetworkDiagnostic(
          category: "网络错误",
          summary: urlError.localizedDescription,
          suggestion: "请检查网络与服务器状态后重试。"
        )
      }
    }
    return NetworkDiagnostic(
      category: "同步错误",
      summary: error.localizedDescription,
      suggestion: "本机数据已保留，可查看同步诊断日志或稍后重试。"
    )
  }

  public static func diagnoseHTTPStatus(_ code: Int, serverMessage: String = "") -> NetworkDiagnostic {
    let suffix = serverMessage.isEmpty ? "" : "：\(serverMessage)"
    switch code {
    case 401:
      return NetworkDiagnostic(
        category: "凭据失效（401）",
        summary: "认证未通过或设备令牌已被撤销\(suffix)",
        suggestion: "请在同步中心重新登录或重新配对，待上传数据会完整保留。"
      )
    case 403:
      return NetworkDiagnostic(
        category: "权限不足（403）",
        summary: "当前令牌无权执行此操作\(suffix)",
        suggestion: "部分管理操作（设备列表、配对码、重命名）需要账号会话验证，请在服务器管理页进行账号验证或打开 Web 管理端。"
      )
    case 404:
      return NetworkDiagnostic(
        category: "资源不存在（404）",
        summary: "目标空间、目录或接口不存在\(suffix)",
        suggestion: "请核对服务器地址、WebDAV 根目录或目标课表空间是否已被删除。"
      )
    case 412:
      return NetworkDiagnostic(
        category: "条件写入冲突（412）",
        summary: "远端已存在同路径对象\(suffix)",
        suggestion: "系统将自动回读核验内容一致性，不会盲目覆盖。"
      )
    case 429:
      return NetworkDiagnostic(
        category: "请求受限（429）",
        summary: "服务器限流\(suffix)",
        suggestion: "请稍候片刻再重试。"
      )
    case 500...599:
      return NetworkDiagnostic(
        category: "服务端异常（\(code)）",
        summary: "服务器内部错误\(suffix)",
        suggestion: "请检查服务端日志，本机数据已保留。"
      )
    default:
      return NetworkDiagnostic(
        category: "HTTP \(code)",
        summary: "请求返回异常状态码 \(code)\(suffix)",
        suggestion: "请检查服务器配置与网络连接。"
      )
    }
  }
}
