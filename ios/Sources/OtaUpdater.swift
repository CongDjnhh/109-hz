import Foundation
import CryptoKit
import Compression

struct OtaManifestData {
    let version: String
    let bundleUrl: URL
    let sha256: String
    let minNativeVersion: String
    let signature: String
    let notes: String
}

private final class SafeRedirectDelegate: NSObject, URLSessionTaskDelegate {
    let allowDebugHttp: Bool

    init(allowDebugHttp: Bool) {
        self.allowDebugHttp = allowDebugHttp
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let nextUrl = request.url else {
            completionHandler(nil)
            return
        }
        let prevScheme = task.originalRequest?.url?.scheme?.lowercased()
        let nextScheme = nextUrl.scheme?.lowercased()
        if prevScheme == "https" && nextScheme == "http" {
            completionHandler(nil)
            return
        }
        guard OtaUpdater.isValidOtaUrl(nextUrl.absoluteString, allowDebugHttp: allowDebugHttp) else {
            completionHandler(nil)
            return
        }
        completionHandler(request)
    }
}

final class OtaUpdater {
    static let bundledVersion: String = {
        if let ver = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String {
            let trimmed = ver.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        return "3.3.3"
    }()
    static let defaultManifestUrl = "https://congdjnhh.github.io/109-hz/manifest.json"
    static let maxManifestBytes = 256 * 1024
    static let maxDownloadBytes = 15 * 1024 * 1024
    static let maxUncompressedBytes = 30 * 1024 * 1024
    static let maxZipEntries = 200
    static let verifyTimeoutSeconds: TimeInterval = 8.0

    /// Embedded ECDSA P-256 public key (SPKI PEM). Must match the private key in `OTA_SIGNING_PRIVATE_KEY_PEM`.
    static let defaultPublicKeyPem = """
    -----BEGIN PUBLIC KEY-----
    MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEPboyTRVrBAe1h+rSiI2YfBxHGXGb
    WAErb0RxPSBPeTQy+nPVzZkk4gHUh/zb4VwZ2/ARhkPG2eRCo+0erfs36A==
    -----END PUBLIC KEY-----
    """

    private let otaDir: URL
    private let prevDir: URL
    private let versionFile: URL
    private let minNativeFile: URL
    private let prevVersionFile: URL
    private let pendingFlagFile: URL
    private let bundledVer: String
    private let publicKeyPem: String
    let allowDebugCustomUrls: Bool

    init(
        otaDir: URL = AppPaths.otaUiDir,
        bundledVersion: String = OtaUpdater.bundledVersion,
        allowDebugCustomUrls: Bool? = nil,
        publicKeyPem: String = OtaUpdater.defaultPublicKeyPem
    ) {
        self.otaDir = otaDir
        self.prevDir = otaDir.deletingLastPathComponent().appendingPathComponent("ota_ui_prev", isDirectory: true)
        self.versionFile = otaDir.appendingPathComponent("ota-version.txt")
        self.minNativeFile = otaDir.appendingPathComponent("ota-min-native.txt")
        self.prevVersionFile = prevDir.appendingPathComponent("ota-version.txt")
        self.pendingFlagFile = otaDir.deletingLastPathComponent().appendingPathComponent(".ota_pending_verify")
        self.bundledVer = bundledVersion
        self.publicKeyPem = publicKeyPem
        #if DEBUG
        self.allowDebugCustomUrls = allowDebugCustomUrls ?? true
        #else
        self.allowDebugCustomUrls = allowDebugCustomUrls ?? false
        #endif

        startupSanityCheck()
    }

    private func startupSanityCheck() {
        if isPendingVerification {
            _ = rollbackFailedBundle()
        }
        guard isCustomBundleActive else { return }
        let savedVer = activeVersion
        let savedMin = (try? String(contentsOf: minNativeFile, encoding: .utf8))?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? "0.0.0"
        if Self.compareVersions(bundledVer, savedVer) >= 0 || Self.compareVersions(bundledVer, savedMin) < 0 {
            resetToBundled()
        }
    }

    var isCustomBundleActive: Bool {
        FileManager.default.fileExists(atPath: otaDir.appendingPathComponent("index.html").path)
    }

    var isPendingVerification: Bool {
        FileManager.default.fileExists(atPath: pendingFlagFile.path)
    }

    var activeVersion: String {
        if isCustomBundleActive,
           let v = try? String(contentsOf: versionFile, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines),
           !v.isEmpty {
            return v
        }
        return bundledVer
    }

    func markCurrentBundleVerified() {
        let fm = FileManager.default
        if fm.fileExists(atPath: pendingFlagFile.path) {
            try? fm.removeItem(at: pendingFlagFile)
        }
        if fm.fileExists(atPath: prevDir.path) {
            try? fm.removeItem(at: prevDir)
        }
    }

    @discardableResult
    func rollbackFailedBundle() -> Bool {
        let fm = FileManager.default
        guard isPendingVerification || isCustomBundleActive else { return false }
        try? fm.removeItem(at: pendingFlagFile)

        let prevVer = (try? String(contentsOf: prevVersionFile, encoding: .utf8))?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let hasPrev = fm.fileExists(atPath: prevDir.appendingPathComponent("index.html").path)
            && prevVer != nil
            && Self.compareVersions(prevVer!, bundledVer) > 0

        if fm.fileExists(atPath: otaDir.path) {
            try? fm.removeItem(at: otaDir)
        }
        if hasPrev {
            do {
                try fm.moveItem(at: prevDir, to: otaDir)
                return true
            } catch {
                resetToBundled()
                return true
            }
        } else {
            resetToBundled()
            return true
        }
    }

    func resetToBundled() {
        let fm = FileManager.default
        try? fm.removeItem(at: otaDir)
        try? fm.removeItem(at: prevDir)
        try? fm.removeItem(at: pendingFlagFile)
        try? fm.createDirectory(at: otaDir, withIntermediateDirectories: true)
    }

    func checkAndApply(manifestUrlStr: String) async -> (updated: Bool, version: String?, notes: String, status: String) {
        let effectiveInput = allowDebugCustomUrls ? manifestUrlStr : Self.defaultManifestUrl
        let normalized = Self.normalizeInputUrl(effectiveInput)
        guard Self.isValidOtaUrl(normalized, allowDebugHttp: allowDebugCustomUrls),
              let manifestUrl = URL(string: normalized) else {
            return (false, nil, "", "Link OTA manifest không hợp lệ.")
        }

        let delegate = SafeRedirectDelegate(allowDebugHttp: allowDebugCustomUrls)
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 45
        let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }

        do {
            var req = URLRequest(url: manifestUrl)
            req.cachePolicy = .reloadIgnoringLocalCacheData
            let (data, resp) = try await session.data(for: req)
            guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                return (false, nil, "", "Không tải được manifest OTA.")
            }
            guard data.count <= Self.maxManifestBytes else {
                return (false, nil, "", "Manifest OTA vượt quá kích thước cho phép.")
            }

            let manifest = try Self.parseManifest(data: data, manifestUrl: manifestUrl)
            guard Self.verifyManifestSignature(manifest: manifest, publicKeyPem: publicKeyPem) else {
                return (false, manifest.version, manifest.notes, "Chữ ký số ECDSA P-256 của manifest không hợp lệ.")
            }
            guard Self.compareVersions(bundledVer, manifest.minNativeVersion) >= 0 else {
                return (false, manifest.version, manifest.notes, "Bản UI \(manifest.version) yêu cầu app tối thiểu v\(manifest.minNativeVersion).")
            }
            if Self.compareVersions(manifest.version, activeVersion) <= 0 {
                return (false, manifest.version, manifest.notes, "Giao diện đã là bản mới nhất (\(activeVersion)).")
            }
            guard Self.isValidOtaUrl(manifest.bundleUrl.absoluteString, allowDebugHttp: allowDebugCustomUrls) else {
                return (false, manifest.version, manifest.notes, "URL gói UI trong manifest không hợp lệ.")
            }

            let (zipData, zipResp) = try await session.data(from: manifest.bundleUrl)
            guard let zHttp = zipResp as? HTTPURLResponse, (200...299).contains(zHttp.statusCode) else {
                return (false, manifest.version, manifest.notes, "Không tải được gói giao diện OTA.")
            }
            guard zipData.count <= Self.maxDownloadBytes else {
                return (false, manifest.version, manifest.notes, "Gói giao diện OTA vượt quá giới hạn dung lượng.")
            }

            let actualSha = SHA256.hash(data: zipData).map { String(format: "%02x", $0) }.joined()
            guard actualSha == manifest.sha256 else {
                return (false, manifest.version, manifest.notes, "Kiểm tra SHA-256 thất bại, đã hủy cập nhật.")
            }

            let fm = FileManager.default
            let stagingDir = otaDir.deletingLastPathComponent().appendingPathComponent("ota_ui_staging_\(UUID().uuidString)", isDirectory: true)
            try fm.createDirectory(at: stagingDir, withIntermediateDirectories: true)
            defer { try? fm.removeItem(at: stagingDir) }

            try MiniZipExtractor.extract(
                zipData: zipData,
                to: stagingDir,
                maxEntries: Self.maxZipEntries,
                maxTotalBytes: Self.maxUncompressedBytes
            )

            guard fm.fileExists(atPath: stagingDir.appendingPathComponent("index.html").path) else {
                return (false, manifest.version, manifest.notes, "Gói OTA không chứa index.html.")
            }

            try manifest.version.write(to: stagingDir.appendingPathComponent("ota-version.txt"), atomically: true, encoding: .utf8)
            try manifest.minNativeVersion.write(to: stagingDir.appendingPathComponent("ota-min-native.txt"), atomically: true, encoding: .utf8)

            // Preserve previous bundle for rollback and swap staging into place
            if fm.fileExists(atPath: prevDir.path) {
                try? fm.removeItem(at: prevDir)
            }
            if isCustomBundleActive {
                try? fm.moveItem(at: otaDir, to: prevDir)
            } else if fm.fileExists(atPath: otaDir.path) {
                try? fm.removeItem(at: otaDir)
            }
            try fm.moveItem(at: stagingDir, to: otaDir)
            try "pending".write(to: pendingFlagFile, atomically: true, encoding: .utf8)

            return (true, manifest.version, manifest.notes, "Đã cập nhật giao diện OTA \(manifest.version).")
        } catch {
            return (false, nil, "", "Lỗi OTA: \(error.localizedDescription)")
        }
    }

    // MARK: - Static Helpers

    static func normalizeInputUrl(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        if trimmed.lowercased().hasSuffix(".json") {
            return trimmed
        }
        return "\(trimmed.trimmingCharacters(in: CharacterSet(charactersIn: "/")))/manifest.json"
    }

    static func isValidOtaUrl(_ rawUrl: String, allowDebugHttp: Bool) -> Bool {
        guard let url = URL(string: rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = url.scheme?.lowercased(),
              let host = url.host?.lowercased(), !host.isEmpty else {
            return false
        }
        if scheme == "https" { return true }
        guard scheme == "http" && allowDebugHttp else { return false }
        return isLocalLanHost(host)
    }

    static func isLocalLanHost(_ host: String) -> Bool {
        if host == "localhost" || host.hasSuffix(".local") {
            return true
        }
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        var octets: [Int] = []
        for p in parts {
            guard !p.isEmpty, p.count <= 3, p.allSatisfy({ $0.isNumber }),
                  let v = Int(p), (0...255).contains(v) else {
                return false
            }
            octets.append(v)
        }
        let a = octets[0], b = octets[1]
        return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && (16...31).contains(b))
    }

    static func signingPayload(version: String, sha256: String, minNativeVersion: String) -> Data {
        let canonical = "109hz-ota-v1\n\(version.trimmingCharacters(in: .whitespacesAndNewlines))\n\(sha256.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())\n\(minNativeVersion.trimmingCharacters(in: .whitespacesAndNewlines))"
        return Data(canonical.utf8)
    }

    static func verifyManifestSignature(manifest: OtaManifestData, publicKeyPem: String) -> Bool {
        guard !manifest.signature.isEmpty,
              manifest.sha256.count == 64,
              let sigData = Data(base64Encoded: manifest.signature),
              let pubKey = try? P256.Signing.PublicKey(pemRepresentation: publicKeyPem),
              let sig = try? P256.Signing.ECDSASignature(derRepresentation: sigData) else {
            return false
        }
        let payload = signingPayload(version: manifest.version, sha256: manifest.sha256, minNativeVersion: manifest.minNativeVersion)
        return pubKey.isValidSignature(sig, for: payload)
    }

    static func parseManifest(data: Data, manifestUrl: URL) throws -> OtaManifestData {
        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let version = (json["version"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !version.isEmpty else {
            throw NSError(domain: "109Hz.OTA", code: 1, userInfo: [NSLocalizedDescriptionKey: "Manifest thiếu version."])
        }
        let rawBundle = ((json["bundleUrl"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { $0.isEmpty ? nil : $0 } ?? "ui-bundle.zip"
        guard let resolvedBundle = URL(string: rawBundle, relativeTo: manifestUrl)?.absoluteURL else {
            throw NSError(domain: "109Hz.OTA", code: 2, userInfo: [NSLocalizedDescriptionKey: "bundleUrl không hợp lệ."])
        }
        let sha = ((json["sha256"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let isHex64 = sha.count == 64 && sha.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
        guard isHex64 else {
            throw NSError(domain: "109Hz.OTA", code: 3, userInfo: [NSLocalizedDescriptionKey: "Manifest thiếu hoặc sai định dạng sha256."])
        }
        let minNative = ((json["minNativeVersion"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { $0.isEmpty ? nil : $0 } ?? "0.0.0"
        let signature = ((json["signature"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let notes = ((json["notes"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

        return OtaManifestData(
            version: version,
            bundleUrl: resolvedBundle,
            sha256: sha,
            minNativeVersion: minNative,
            signature: signature,
            notes: notes
        )
    }

    static func compareVersions(_ a: String, _ b: String) -> Int {
        let pa = parseVersion(a)
        let pb = parseVersion(b)
        for i in 0..<3 {
            if pa.core[i] != pb.core[i] {
                return pa.core[i] < pb.core[i] ? -1 : 1
            }
        }
        if pa.ota != pb.ota {
            return pa.ota < pb.ota ? -1 : 1
        }
        return 0
    }

    private static func parseVersion(_ raw: String) -> (core: [Int], ota: Int) {
        var clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.hasPrefix("v") || clean.hasPrefix("V") { clean.removeFirst() }
        let pieces = clean.split(separator: "-", maxSplits: 1)
        let coreNums = pieces.first.map { $0.split(separator: ".").map { Int($0) ?? 0 } } ?? []
        let core = [
            coreNums.count > 0 ? coreNums[0] : 0,
            coreNums.count > 1 ? coreNums[1] : 0,
            coreNums.count > 2 ? coreNums[2] : 0
        ]
        var ota = 0
        if pieces.count > 1 {
            let suffix = String(pieces[1]).lowercased()
            let digits = suffix.replacingOccurrences(of: "ota.", with: "").replacingOccurrences(of: "ota", with: "")
            ota = Int(digits) ?? 1
        }
        return (core, ota)
    }
}

/// Hardened ZIP extractor supporting Stored (0) and Deflate (8) entries with entry count, size, and path-traversal limits.
enum MiniZipExtractor {
    enum ZipError: Error {
        case invalidArchive
        case unsupportedCompression
        case decompressFailed
        case unsafePath
        case limitExceeded
    }

    static func extract(
        zipData: Data,
        to destination: URL,
        maxEntries: Int = OtaUpdater.maxZipEntries,
        maxTotalBytes: Int = OtaUpdater.maxUncompressedBytes
    ) throws {
        let bytes = [UInt8](zipData)
        let count = bytes.count
        var offset = 0
        var entries = 0
        var totalUncompressed = 0
        let destStd = destination.standardizedFileURL.path + "/"

        while offset + 30 <= count {
            guard bytes[offset] == 0x50, bytes[offset + 1] == 0x4b,
                  bytes[offset + 2] == 0x03, bytes[offset + 3] == 0x04 else {
                break
            }
            entries += 1
            guard entries <= maxEntries else { throw ZipError.limitExceeded }

            let compression = readUInt16(bytes, offset + 8)
            let compSize = Int(readUInt32(bytes, offset + 18))
            let uncompSize = Int(readUInt32(bytes, offset + 22))
            let nameLen = Int(readUInt16(bytes, offset + 26))
            let extraLen = Int(readUInt16(bytes, offset + 28))

            let nameStart = offset + 30
            let dataStart = nameStart + nameLen + extraLen
            let dataEnd = dataStart + compSize
            guard compSize >= 0, uncompSize >= 0, dataEnd <= count else { throw ZipError.invalidArchive }
            guard uncompSize <= maxTotalBytes, totalUncompressed + uncompSize <= maxTotalBytes else {
                throw ZipError.limitExceeded
            }

            let nameBytes = bytes[nameStart..<(nameStart + nameLen)]
            let fileName = String(bytes: nameBytes, encoding: .utf8) ?? ""
            offset = dataEnd

            if fileName.isEmpty || fileName.hasSuffix("/") { continue }
            if fileName.hasPrefix("/") || fileName.contains("..") { throw ZipError.unsafePath }

            let outUrl = destination.appendingPathComponent(fileName).standardizedFileURL
            guard outUrl.path.hasPrefix(destStd) else { throw ZipError.unsafePath }
            try FileManager.default.createDirectory(at: outUrl.deletingLastPathComponent(), withIntermediateDirectories: true)

            if compression == 0 {
                totalUncompressed += compSize
                guard totalUncompressed <= maxTotalBytes else { throw ZipError.limitExceeded }
                try Data(bytes[dataStart..<dataEnd]).write(to: outUrl, options: .atomic)
            } else if compression == 8 {
                let compSlice = Array(bytes[dataStart..<dataEnd])
                let dstCapacity = max(uncompSize, 1024)
                guard dstCapacity <= maxTotalBytes else { throw ZipError.limitExceeded }
                var dstBuffer = [UInt8](repeating: 0, count: dstCapacity)
                let decodedSize = compSlice.withUnsafeBufferPointer { srcPtr in
                    dstBuffer.withUnsafeMutableBufferPointer { dstPtr in
                        compression_decode_buffer(
                            dstPtr.baseAddress!, dstCapacity,
                            srcPtr.baseAddress!, compSlice.count,
                            nil, COMPRESSION_ZLIB
                        )
                    }
                }
                guard decodedSize > 0 else { throw ZipError.decompressFailed }
                totalUncompressed += decodedSize
                guard totalUncompressed <= maxTotalBytes else { throw ZipError.limitExceeded }
                try Data(dstBuffer[0..<decodedSize]).write(to: outUrl, options: .atomic)
            } else {
                throw ZipError.unsupportedCompression
            }
        }
    }

    private static func readUInt16(_ b: [UInt8], _ i: Int) -> UInt16 {
        UInt16(b[i]) | (UInt16(b[i + 1]) << 8)
    }

    private static func readUInt32(_ b: [UInt8], _ i: Int) -> UInt32 {
        UInt32(b[i]) | (UInt32(b[i + 1]) << 8) | (UInt32(b[i + 2]) << 16) | (UInt32(b[i + 3]) << 24)
    }
}
