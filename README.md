# 109 Hz — Offline YouTube Music Player

Ứng dụng Android nghe nhạc offline trọn bộ danh sách phát YouTube, kết hợp lõi phát **32-bit Pure Audio Engine** & lưu trữ **Native Android** với giao diện **109 Hz (Obsidian & Champagne Gold)** có thể cập nhật **OTA qua GitHub Pages hoặc Wi-Fi LAN** mà không cần cài lại `.apk`.

## Tính năng chính

- **Lõi âm thanh & đồng bộ Native Android:**
  - `NewPipeExtractor v0.27.1` đọc toàn bộ playlist YouTube nhiều trang và tách luồng `bestaudio` trực tiếp trên máy (tải phân đoạn `Range` 512 KB, tự động retry khi rớt mạng, kiểm tra toàn vẹn dung lượng tải, hỗ trợ Tạm dừng / Tiếp tục).
  - Lưu cache riêng trong `filesDir/offline_audio` + `.nomedia` (không xuất file rời ra thư mục Downloads/Music).
  - Tùy chọn chất lượng: **Gốc tối đa (Best Original)** hoặc **Tiết kiệm (~64 kbps)**.
- **Trình phát Media3 Pure Audio & Studio DSP:**
  - Mặc định ở chế độ **Pure Direct** (32-bit float PCM output, tắt hoàn toàn hiệu ứng can thiệp để giữ âm thanh trong, không rè).
  - Tùy chọn bật **Studio DSP** với Equalizer 5 băng tần, Bass Boost, Loudness Enhancer, Soft Limiter (-0.5 dBFS trên Android 9+) và tự động bù headroom.
  - **Smart Shuffle** (Fisher-Yates theo chu kỳ + giãn cách cùng nghệ sĩ), **Sleep Timer** (`15 / 30 / 60 phút` hoặc `Hết bài hiện tại`), tốc độ `0.75x – 2.0x` và tự động lưu vị trí nghe dở.
- **Cập nhật UI OTA qua GitHub Pages:**
  - GitHub Actions workflow `.github/workflows/publish-ui-ota.yml` tự động đóng gói `app/src/main/assets/ui/**` thành `ui-bundle.zip` + `manifest.json` (kèm SHA-256) và deploy lên GitHub Pages mỗi khi bạn cập nhật giao diện trên nhánh `main`.
  - Mở tab **Cài đặt** trong app 109 Hz → kiểm tra & cập nhật UI trực tiếp trên điện thoại mà không cần laptop hay cài lại APK.

## Build & Test trên Windows

```bat
gradlew.bat testDebugUnitTest assembleDebug
```

File `.apk` đầu ra: `app\build\outputs\apk\debug\app-debug.apk`.
