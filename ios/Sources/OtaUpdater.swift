import Foundation
import CryptoKit
import Compression

final class OtaUpdater {
    static let bundledVersion = "2.3.0"
    private let versionFile = AppPaths.otaUiDir.appendingPathComponent("ota-version.txt")

    var isCustomBundleActive: Bool {
        FileManager.default.fileExists(atPath: AppPaths.otaUiDir.appendingPathComponent("index.html").path)
    }

    var activeVersion: String {
        if isCustomBundleActive,
           let v = try? String(contentsOf: versionFile, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines),
           !v.isEmpty {
            return v
        }
        return Self.bundledVersion
    }

    func resetToBundled() {
        try? FileManager.default.removeItem(at: AppPaths.otaUiDir)
        try? FileManager.default.createDirectory(at: AppPaths.otaUiDir, withIntermediateDirectories: true)
    }

    func checkAndApply(manifestUrlStr: String) async -> (updated: Bool, version: String?, notes: String, status: String) {
        guard let url = URL(string: manifestUrlStr.trimmingCharacters(in: .whitespacesAndNewlines)) else {
            return (false, nil, "", "Link OTA manifest không hợp lệ.")
        }

        do {
            var req = URLRequest(url: url)
            req.cachePolicy = .reloadIgnoringLocalCacheData
            req.timeoutInterval = 15
            let (data, resp) = try await URLSession.shared.data(for: req)
            guard let http = resp as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                return (false, nil, "", "Không tải được manifest OTA.")
            }
            guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let remoteVersion = json["version"] as? String,
                  let bundleUrlStr = json["bundleUrl"] as? String,
                  let bundleUrl = URL(string: bundleUrlStr) else {
                return (false, nil, "", "Manifest OTA thiếu thông tin version/bundleUrl.")
            }
            let notes = (json["notes"] as? String) ?? ""
            let expectedSha = (json["sha256"] as? String)?.lowercased()

            if remoteVersion == activeVersion {
                return (false, remoteVersion, notes, "Giao diện đã là bản mới nhất (\(remoteVersion)).")
            }

            let (zipData, zipResp) = try await URLSession.shared.data(from: bundleUrl)
            guard let zHttp = zipResp as? HTTPURLResponse, (200...299).contains(zHttp.statusCode) else {
                return (false, remoteVersion, notes, "Không tải được gói giao diện OTA.")
            }

            if let sha = expectedSha, !sha.isEmpty {
                let actual = SHA256.hash(data: zipData).map { String(format: "%02x", $0) }.joined()
                if actual != sha {
                    return (false, remoteVersion, notes, "Kiểm tra SHA-256 thất bại, đã hủy cập nhật.")
                }
            }

            let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("109hz_ota_\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
            defer { try? FileManager.default.removeItem(at: tempDir) }

            try MiniZipExtractor.extract(zipData: zipData, to: tempDir)

            guard FileManager.default.fileExists(atPath: tempDir.appendingPathComponent("index.html").path) else {
                return (false, remoteVersion, notes, "Gói OTA không chứa index.html.")
            }

            resetToBundled()
            let items = try FileManager.default.contentsOfDirectory(at: tempDir, includingPropertiesForKeys: nil)
            for item in items {
                let dst = AppPaths.otaUiDir.appendingPathComponent(item.lastPathComponent)
                try? FileManager.default.removeItem(at: dst)
                try FileManager.default.copyItem(at: item, to: dst)
            }
            try remoteVersion.write(to: versionFile, atomically: true, encoding: .utf8)
            return (true, remoteVersion, notes, "Đã cập nhật giao diện OTA \(remoteVersion).")
        } catch {
            return (false, nil, "", "Lỗi OTA: \(error.localizedDescription)")
        }
    }
}

/// Minimal pure-Swift ZIP extractor supporting Stored (0) and Deflate (8) entries via Apple Compression.
enum MiniZipExtractor {
    enum ZipError: Error { case invalidArchive, unsupportedCompression, decompressFailed }

    static func extract(zipData: Data, to destination: URL) throws {
        let bytes = [UInt8](zipData)
        let count = bytes.count
        var offset = 0

        while offset + 30 <= count {
            // Local file header signature: 0x04034b50
            guard bytes[offset] == 0x50, bytes[offset + 1] == 0x4b,
                  bytes[offset + 2] == 0x03, bytes[offset + 3] == 0x04 else {
                break
            }
            let compression = readUInt16(bytes, offset + 8)
            let compSize = Int(readUInt32(bytes, offset + 18))
            let uncompSize = Int(readUInt32(bytes, offset + 22))
            let nameLen = Int(readUInt16(bytes, offset + 26))
            let extraLen = Int(readUInt16(bytes, offset + 28))

            let nameStart = offset + 30
            let dataStart = nameStart + nameLen + extraLen
            let dataEnd = dataStart + compSize
            guard dataEnd <= count else { throw ZipError.invalidArchive }

            let nameBytes = bytes[nameStart..<(nameStart + nameLen)]
            let fileName = String(bytes: nameBytes, encoding: .utf8) ?? ""
            offset = dataEnd

            if fileName.isEmpty || fileName.contains("..") || fileName.hasSuffix("/") {
                continue
            }

            let outUrl = destination.appendingPathComponent(fileName)
            try FileManager.default.createDirectory(at: outUrl.deletingLastPathComponent(), withIntermediateDirectories: true)

            if compression == 0 {
                let raw = Data(bytes[dataStart..<dataEnd])
                try raw.write(to: outUrl)
            } else if compression == 8 {
                let compSlice = Array(bytes[dataStart..<dataEnd])
                let dstCapacity = max(uncompSize, 1024)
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
                try Data(dstBuffer[0..<decodedSize]).write(to: outUrl)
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
