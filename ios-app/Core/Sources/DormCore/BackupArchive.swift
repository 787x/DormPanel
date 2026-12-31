import CommonCrypto
import CryptoKit
import Foundation
import Security

public enum BackupArchiveError: LocalizedError, Equatable {
  case emptyWorkspaceSelection
  case invalidPassword(String)
  case passwordRequired
  case wrongPasswordOrTampered
  case unsupportedFormat(String)
  case corruptArchive(String)
  case checksumMismatch(workspaceName: String)
  case cryptoFailure(String)
  case archiveTooLarge

  public var errorDescription: String? {
    switch self {
    case .emptyWorkspaceSelection:
      return "请至少选择一个要备份的课表空间"
    case .invalidPassword(let msg):
      return msg
    case .passwordRequired:
      return "此备份已加密，请输入备份密码"
    case .wrongPasswordOrTampered:
      return "密码错误或备份文件已损坏（身份校验失败），原数据未受影响"
    case .unsupportedFormat(let msg):
      return "不支持的备份格式：\(msg)"
    case .corruptArchive(let msg):
      return "备份文件损坏或格式无效：\(msg)"
    case .checksumMismatch(let name):
      return "备份校验失败：「\(name)」的数据摘要不匹配，已中止恢复"
    case .cryptoFailure(let msg):
      return "加密运算失败：\(msg)"
    case .archiveTooLarge:
      return "备份文件超过 64 MiB 限制"
    }
  }
}

public struct BackupKDFParams: Codable, Equatable, Sendable {
  public let algorithm: String
  public let iterations: Int
  public let saltBase64: String

  public init(algorithm: String = "PBKDF2-HMAC-SHA256", iterations: Int = 210_000, saltBase64: String) {
    self.algorithm = algorithm
    self.iterations = iterations
    self.saltBase64 = saltBase64
  }
}

/// Sanitized workspace entry stored inside a backup archive.
/// Strictly excludes sync credentials, writer IDs, device tokens, server URLs, and pending publish candidates.
public struct BackupWorkspaceEntry: Codable, Equatable, Identifiable, Sendable {
  public var id: String { "\(index)-\(stateSha256.prefix(12))" }
  public let index: Int
  public let name: String
  public let stateJson: String
  public let stateSha256: String
  public let days: Int
  public let periods: Bool
  public let term: String
  public let displayPrefs: WorkspaceDisplayPrefs
  public let originalModeHint: String

  public init(
    index: Int,
    name: String,
    stateJson: String,
    stateSha256: String,
    days: Int,
    periods: Bool,
    term: String,
    displayPrefs: WorkspaceDisplayPrefs,
    originalModeHint: String
  ) {
    self.index = index
    self.name = name
    self.stateJson = stateJson
    self.stateSha256 = stateSha256
    self.days = days
    self.periods = periods
    self.term = term
    self.displayPrefs = displayPrefs
    self.originalModeHint = originalModeHint
  }
}

public struct BackupPayload: Codable, Equatable, Sendable {
  public let createdAt: Date
  public let appVersion: String
  public let workspaces: [BackupWorkspaceEntry]

  public init(createdAt: Date, appVersion: String, workspaces: [BackupWorkspaceEntry]) {
    self.createdAt = createdAt
    self.appVersion = appVersion
    self.workspaces = workspaces
  }
}

public struct BackupInspection: Equatable, Sendable {
  public enum Kind: Equatable, Sendable {
    case v2Plain
    case v2Encrypted
    case legacyV1
  }

  public let kind: Kind
  public let version: Int
  public let createdAt: Date?
  public let workspaceCount: Int
  public let appVersion: String?
}

private struct BackupEnvelopeV2: Codable {
  let magic: String
  let version: Int
  let createdAt: Date
  let appVersion: String
  let encrypted: Bool
  let workspaceCount: Int
  let kdf: BackupKDFParams?
  let nonceBase64: String?
  let tagBase64: String?
  let ciphertextBase64: String?
  let payloadSha256: String?
  let payloadBase64: String?
}

private struct BackupAADHeader: Codable {
  let magic: String
  let version: Int
  let encrypted: Bool
  let workspaceCount: Int
  let kdf: BackupKDFParams?
}

public enum BackupArchive {
  public static let magicV2 = "DPBK-IOS-2"
  public static let currentVersion = 2
  public static let maxArchiveBytes = 64 * 1024 * 1024
  public static let defaultPBKDF2Iterations = 210_000
  public static let minPasswordLength = 6
  public static let maxPasswordBytes = 1024

  public static func sha256Hex(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  public static func sha256Hex(_ text: String) -> String {
    sha256Hex(Data(text.utf8))
  }

  private static func makeEncoder() -> JSONEncoder {
    let enc = JSONEncoder()
    enc.dateEncodingStrategy = .iso8601
    enc.outputFormatting = [.sortedKeys]
    return enc
  }

  private static func makeDecoder() -> JSONDecoder {
    let dec = JSONDecoder()
    dec.dateDecodingStrategy = .iso8601
    return dec
  }

  private static func randomBytes(_ count: Int) throws -> Data {
    var bytes = Data(count: count)
    let status = bytes.withUnsafeMutableBytes { ptr -> OSStatus in
      guard let base = ptr.baseAddress else { return errSecParam }
      return SecRandomCopyBytes(kSecRandomDefault, count, base)
    }
    guard status == errSecSuccess else {
      throw BackupArchiveError.cryptoFailure("安全随机数生成失败（\(status)）")
    }
    return bytes
  }

  private static func deriveKey(password: String, salt: Data, iterations: Int) throws -> SymmetricKey {
    let pwData = Data(password.utf8)
    guard pwData.count >= minPasswordLength, pwData.count <= maxPasswordBytes else {
      throw BackupArchiveError.invalidPassword("备份密码长度须为 \(minPasswordLength)–\(maxPasswordBytes) 字节")
    }
    guard iterations >= 10_000 && iterations <= 2_000_000 else {
      throw BackupArchiveError.corruptArchive("密钥派生迭代次数不在安全范围内")
    }
    let keyLength = 32
    var derived = Data(count: keyLength)
    let status = derived.withUnsafeMutableBytes { derivedPtr in
      salt.withUnsafeBytes { saltPtr in
        pwData.withUnsafeBytes { pwPtr in
          CCKeyDerivationPBKDF(
            CCPBKDFAlgorithm(kCCPBKDF2),
            pwPtr.bindMemory(to: Int8.self).baseAddress,
            pwData.count,
            saltPtr.bindMemory(to: UInt8.self).baseAddress,
            salt.count,
            CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256),
            UInt32(iterations),
            derivedPtr.bindMemory(to: UInt8.self).baseAddress,
            keyLength
          )
        }
      }
    }
    guard status == kCCSuccess else {
      throw BackupArchiveError.cryptoFailure("PBKDF2 派生失败（\(status)）")
    }
    return SymmetricKey(data: derived)
  }

  /// Creates a versioned, checksum-verified backup archive for one or more workspaces.
  /// Never writes Keychain secrets, device tokens, server URLs, writer IDs, or pending publish candidates.
  public static func create(
    books: [WorkspaceBook],
    password: String? = nil,
    appVersion: String = "0.1.0",
    now: Date = Date(),
    iterations: Int = defaultPBKDF2Iterations
  ) throws -> Data {
    guard !books.isEmpty else { throw BackupArchiveError.emptyWorkspaceSelection }

    let entries: [BackupWorkspaceEntry] = books.enumerated().map { idx, book in
      let hint: String
      switch book.mode {
      case "WebDAV": hint = "WebDAV"
      case "协同服务器": hint = "协同服务器"
      default: hint = "本机"
      }
      return BackupWorkspaceEntry(
        index: idx,
        name: book.name,
        stateJson: book.state,
        stateSha256: sha256Hex(book.state),
        days: book.days,
        periods: book.periods,
        term: book.term,
        displayPrefs: book.displayPrefs,
        originalModeHint: hint
      )
    }

    let payload = BackupPayload(createdAt: now, appVersion: appVersion, workspaces: entries)
    let encoder = makeEncoder()
    let payloadData = try encoder.encode(payload)
    let payloadHash = sha256Hex(payloadData)

    let envelope: BackupEnvelopeV2
    if let password, !password.isEmpty {
      let salt = try randomBytes(32)
      let kdf = BackupKDFParams(
        algorithm: "PBKDF2-HMAC-SHA256",
        iterations: iterations,
        saltBase64: salt.base64EncodedString()
      )
      let key = try deriveKey(password: password, salt: salt, iterations: iterations)
      let nonceBytes = try randomBytes(12)
      let nonce = try AES.GCM.Nonce(data: nonceBytes)
      let aad = try encoder.encode(
        BackupAADHeader(
          magic: magicV2,
          version: currentVersion,
          encrypted: true,
          workspaceCount: entries.count,
          kdf: kdf
        ))
      let sealed = try AES.GCM.seal(payloadData, using: key, nonce: nonce, authenticating: aad)
      envelope = BackupEnvelopeV2(
        magic: magicV2,
        version: currentVersion,
        createdAt: now,
        appVersion: appVersion,
        encrypted: true,
        workspaceCount: entries.count,
        kdf: kdf,
        nonceBase64: nonceBytes.base64EncodedString(),
        tagBase64: sealed.tag.base64EncodedString(),
        ciphertextBase64: sealed.ciphertext.base64EncodedString(),
        payloadSha256: nil,
        payloadBase64: nil
      )
    } else {
      envelope = BackupEnvelopeV2(
        magic: magicV2,
        version: currentVersion,
        createdAt: now,
        appVersion: appVersion,
        encrypted: false,
        workspaceCount: entries.count,
        kdf: nil,
        nonceBase64: nil,
        tagBase64: nil,
        ciphertextBase64: nil,
        payloadSha256: payloadHash,
        payloadBase64: payloadData.base64EncodedString()
      )
    }

    let output = try encoder.encode(envelope)
    guard output.count <= maxArchiveBytes else { throw BackupArchiveError.archiveTooLarge }
    return output
  }

  /// Inspects raw backup bytes without decrypting, distinguishing v2 encrypted, v2 plain, and legacy v1.
  public static func inspect(_ data: Data) throws -> BackupInspection {
    guard !data.isEmpty, data.count <= maxArchiveBytes else {
      throw BackupArchiveError.corruptArchive("文件为空或超过 64 MiB")
    }
    let decoder = makeDecoder()
    if let v2 = try? decoder.decode(BackupEnvelopeV2.self, from: data), v2.magic == magicV2 {
      guard v2.version == currentVersion else {
        throw BackupArchiveError.unsupportedFormat("未知备份版本 v\(v2.version)")
      }
      guard v2.workspaceCount >= 1 && v2.workspaceCount <= 256 else {
        throw BackupArchiveError.corruptArchive("备份空间数量异常")
      }
      return BackupInspection(
        kind: v2.encrypted ? .v2Encrypted : .v2Plain,
        version: v2.version,
        createdAt: v2.createdAt,
        workspaceCount: v2.workspaceCount,
        appVersion: v2.appVersion
      )
    }
    // Legacy v1 (.dormpanel): {"version": 1, "name": "...", "state": {...}}
    if let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let ver = obj["version"] as? Int, ver == 1,
      let state = obj["state"] as? [String: Any], state["entries"] != nil
    {
      return BackupInspection(
        kind: .legacyV1,
        version: 1,
        createdAt: nil,
        workspaceCount: 1,
        appVersion: nil
      )
    }
    throw BackupArchiveError.corruptArchive("无法识别为 DormPanel 备份文件（注意：ICS 文件请通过课表导入功能打开）")
  }

  /// Opens, decrypts (if encrypted), and verifies all checksums in a backup archive.
  /// Never mutates any database; caller validates each workspace's domain state before committing.
  public static func open(_ data: Data, password: String? = nil) throws -> BackupPayload {
    let info = try inspect(data)
    let decoder = makeDecoder()
    let encoder = makeEncoder()

    if info.kind == .legacyV1 {
      guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any],
        let stateObj = obj["state"] as? [String: Any]
      else {
        throw BackupArchiveError.corruptArchive("旧版备份缺少状态字段")
      }
      let stateBytes = try JSONSerialization.data(
        withJSONObject: stateObj, options: [.sortedKeys])
      let stateJson = String(decoding: stateBytes, as: UTF8.self)
      let rawName = (obj["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
      let name = rawName.isEmpty ? "旧版备份课表" : rawName
      let entry = BackupWorkspaceEntry(
        index: 0,
        name: name,
        stateJson: stateJson,
        stateSha256: sha256Hex(stateJson),
        days: 0,
        periods: false,
        term: "",
        displayPrefs: .defaults,
        originalModeHint: "本机"
      )
      return BackupPayload(createdAt: Date(), appVersion: "legacy-v1", workspaces: [entry])
    }

    let env = try decoder.decode(BackupEnvelopeV2.self, from: data)
    let payloadData: Data
    if env.encrypted {
      guard let password, !password.isEmpty else {
        throw BackupArchiveError.passwordRequired
      }
      guard let kdf = env.kdf,
        kdf.algorithm == "PBKDF2-HMAC-SHA256",
        let salt = Data(base64Encoded: kdf.saltBase64), salt.count >= 16,
        let nonceRaw = env.nonceBase64.flatMap({ Data(base64Encoded: $0) }),
        let tag = env.tagBase64.flatMap({ Data(base64Encoded: $0) }),
        let ct = env.ciphertextBase64.flatMap({ Data(base64Encoded: $0) })
      else {
        throw BackupArchiveError.corruptArchive("加密备份头字段不完整")
      }
      let key = try deriveKey(password: password, salt: salt, iterations: kdf.iterations)
      let aad = try encoder.encode(
        BackupAADHeader(
          magic: env.magic,
          version: env.version,
          encrypted: true,
          workspaceCount: env.workspaceCount,
          kdf: kdf
        ))
      do {
        let nonce = try AES.GCM.Nonce(data: nonceRaw)
        let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: ct, tag: tag)
        payloadData = try AES.GCM.open(box, using: key, authenticating: aad)
      } catch {
        throw BackupArchiveError.wrongPasswordOrTampered
      }
    } else {
      guard let b64 = env.payloadBase64, let raw = Data(base64Encoded: b64),
        let expectedHash = env.payloadSha256
      else {
        throw BackupArchiveError.corruptArchive("明文备份载荷缺失")
      }
      guard sha256Hex(raw) == expectedHash else {
        throw BackupArchiveError.corruptArchive("备份整体 SHA-256 校验失败，文件可能已损坏")
      }
      payloadData = raw
    }

    let payload: BackupPayload
    do {
      payload = try decoder.decode(BackupPayload.self, from: payloadData)
    } catch {
      throw BackupArchiveError.corruptArchive("备份内容解码失败：\(error.localizedDescription)")
    }

    guard payload.workspaces.count == env.workspaceCount, !payload.workspaces.isEmpty else {
      throw BackupArchiveError.corruptArchive("备份工作区数量与文件头不一致")
    }
    for entry in payload.workspaces {
      guard sha256Hex(entry.stateJson) == entry.stateSha256 else {
        throw BackupArchiveError.checksumMismatch(workspaceName: entry.name)
      }
    }
    return payload
  }

  /// Converts validated backup entries into fresh independent local WorkspaceBook instances.
  /// Strictly guarantees new UUIDs, mode="本机", no cloned writer/tokens/pending/sync bindings.
  public static func makeRestoredBooks(
    from payload: BackupPayload,
    selectedIndices: Set<Int>? = nil,
    validatedStates: [Int: String] = [:],
    nameSuffix: String = " · 恢复"
  ) -> [WorkspaceBook] {
    let now = Date()
    return payload.workspaces.compactMap { entry -> WorkspaceBook? in
      if let selectedIndices, !selectedIndices.contains(entry.index) { return nil }
      let state = validatedStates[entry.index] ?? entry.stateJson
      let baseName = entry.name.trimmingCharacters(in: .whitespacesAndNewlines)
      let finalName = (baseName.isEmpty ? "恢复课表" : baseName) + nameSuffix
      return WorkspaceBook(
        id: UUID(),
        name: finalName,
        state: state,
        localRevision: 0,
        mode: "本机",
        server: nil,
        dav: nil,
        savedServers: [],
        savedDavs: [],
        days: entry.days,
        periods: entry.periods,
        term: entry.term,
        displayPrefs: entry.displayPrefs,
        updatedAt: now,
        lastOpenedAt: now,
        isDefaultLaunch: false
      )
    }
  }
}
