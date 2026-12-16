# 109 Hz — Trình phát nhạc ngoại tuyến (Android & iOS)

**109 Hz** là ứng dụng nghe nhạc ngoại tuyến dùng chung giao diện WebView (`app/src/main/assets/ui/`) trên cả **Android native** (Kotlin, Media3 ExoPlayer, Room) và **iOS native** (Swift, AVFoundation), hỗ trợ cập nhật giao diện OTA có chữ ký số ECDSA P-256 qua GitHub Pages.

> **Lưu ý sử dụng cá nhân & bản quyền:** Ứng dụng này được phát triển phục vụ nhu cầu nghe nhạc cá nhân. Người dùng tự chịu trách nhiệm tuân thủ Điều khoản Dịch vụ của YouTube và luật bản quyền tại địa phương khi tải hoặc lưu trữ nội dung ngoại tuyến.

---

## Kiến trúc & tính năng chính

- **Một nguồn phiên bản duy nhất:** file [`VERSION`](VERSION) ở thư mục gốc đồng bộ cho Gradle (`BuildConfig.APP_VERSION`), Android/iOS OTA, `ui-version.txt`, và tag phát hành CI.
- **Lưu trữ an toàn dữ liệu:**
  - Android dùng Room (`exportSchema = true`, `@Upsert`, transaction khi nhập/khôi phục) và dọn file mồ côi tự động.
  - iOS dùng `library.json` có `schemaVersion`, tự sao lưu file hỏng trước khi ghi đè, đếm tham chiếu khi xoá cache, và đánh dấu thư mục cache không sao lưu lên iCloud (`isExcludedFromBackup = true`).
- **Tải ngoại tuyến ổn định:**
  - Android hỗ trợ tạm dừng / tiếp tục từ file `.part` qua HTTP `Range`, khoá theo `videoId` chống ghi đè đồng thời, hàng đợi đồng bộ nhiều playlist, và xử lý `onTimeout` cho Android 15 (`dataSync`).
  - iOS hỗ trợ đọc playlist dài qua continuation, tải nền bằng `URLSessionConfiguration.background`, và gộp ghi đĩa trên `@MainActor`.
- **Phát nhạc & điều khiển:**
  - **Android:** Media3 `ExoPlayer` + `MediaSessionService` (custom commands + `onPlaybackResumption`), hẹn giờ ngủ "Hết bài" dùng `pauseAtEndOfMediaItems`, Smart Shuffle chọn ngẫu nhiên bài mở đầu.
  - **iOS:** `AVPlayer` + `AVAudioSession`, tự tạm dừng khi rút tai nghe / có cuộc gọi, lưu tốc độ & chế độ lặp, khôi phục thứ tự hàng đợi gốc khi tắt Smart Shuffle.
- **Lưu ý kỹ thuật thực tế về âm thanh:**
  - Tuỳ chọn 32-bit float output của Media3 (`setEnableFloatOutput(true)`) chỉ áp dụng khi giải mã nguồn PCM độ phân giải cao; các luồng nén tiêu chuẩn (AAC/Opus) vẫn được giải mã theo pipeline chuẩn của thiết bị.
  - Tính năng **Crossfade** hiện hoạt động theo cơ chế **fade-out / fade-in âm lượng** trên một player duy nhất (không chồng phát hai luồng âm thanh cùng lúc).
- **Giao diện hiện đại & hiệu năng cao:**
  - Tách kênh trạng thái `__onPlayback` (nhẹ, chỉ chạy khi đang phát) và `__onLibrary` (chỉ chạy khi thư viện thay đổi), ảo hoá danh sách dài (>80 bài) với keyed DOM reconciliation.
  - 21 bảng màu trung tính tối ưu độ tương phản WCAG AA, hỗ trợ song ngữ **Tiếng Việt / English**.
- **Bảo mật OTA:**
  - Mọi gói UI OTA đều phải có chữ ký số **ECDSA P-256** (`SHA256withECDSA`) hợp lệ cho `109hz-ota-v1\n{version}\n{sha256}\n{minNativeVersion}`, chặn hạ cấp, chặn redirect HTTPS → HTTP, giới hạn kích thước/số entry ZIP, và tự động rollback sau 8 giây nếu UI mới không gọi `requestState()`.

---

## Kiểm thử & Build

### Android
```bash
# Chạy toàn bộ unit test (Robolectric + JUnit), Android Lint và build debug APK
./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon

# Build bản release đã bật R8 minify & shrinkResources
./gradlew assembleRelease --no-daemon
```

### Giao diện Web (Playwright)
```bash
cd web-tests
npm install
npm test
```

### iOS (macOS / XcodeGen)
```bash
cd ios
xcodegen generate
xcodebuild -project 109Hz.xcodeproj -scheme 109Hz -configuration Debug -sdk iphonesimulator test
```

---

## Thiết lập ký OTA (GitHub Pages)

Workflow [`.github/workflows/publish-ui-ota.yml`](.github/workflows/publish-ui-ota.yml) ký `manifest.json` bằng ECDSA P-256:

1. Tạo cặp khoá ECDSA P-256:
   ```bash
   openssl ecparam -name prime256v1 -genkey -noout -out ota-private.pem
   openssl ec -in ota-private.pem -pubout -out ota-public.pem
   ```
2. Thêm nội dung `ota-private.pem` vào GitHub Repository Secret tên `OTA_SIGNING_PRIVATE_KEY_PEM`.
3. Cập nhật khoá công khai `ota-public.pem` vào `DEFAULT_OTA_PUBLIC_KEY_PEM` trong `OtaUiUpdater.kt` và `defaultPublicKeyPem` trong `OtaUpdater.swift`.

---

## Ghi nhận mã nguồn mở (Open-Source Attributions)

Repo hiện chưa đính kèm file `LICENSE` riêng. Dự án sử dụng các thư viện mã nguồn mở sau:

- **[NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor)** — cấp phép theo **GPL-3.0** (trích xuất metadata & luồng âm thanh trên Android).
- **AndroidX Media3, Room, WebKit, Core, AppCompat** — Apache-2.0.
- **OkHttp** — Apache-2.0.
- **Kotlin Coroutines** — Apache-2.0.
