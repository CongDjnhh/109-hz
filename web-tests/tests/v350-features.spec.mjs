import { test, expect } from "@playwright/test";
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const UI_ROOT = path.resolve(__dirname, "../../app/src/main/assets/ui");

const MIME = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".txt": "text/plain; charset=utf-8"
};

let server;
let baseUrl;

test.beforeAll(async () => {
  server = http.createServer((req, res) => {
    const cleanPath = (req.url || "/").split("?")[0];
    const rel = cleanPath === "/" ? "index.html" : cleanPath.replace(/^\/+/, "");
    const target = path.resolve(UI_ROOT, rel);
    if (!target.startsWith(UI_ROOT) || !fs.existsSync(target) || !fs.statSync(target).isFile()) {
      res.writeHead(404);
      res.end("Not Found");
      return;
    }
    const ext = path.extname(target).toLowerCase();
    res.writeHead(200, { "Content-Type": MIME[ext] || "application/octet-stream" });
    fs.createReadStream(target).pipe(res);
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  baseUrl = `http://127.0.0.1:${server.address().port}`;
});

test.afterAll(async () => {
  if (server) {
    await new Promise((resolve) => server.close(resolve));
  }
});

function buildV350State(overrides = {}) {
  return {
    activePlaylistId: "pl_chill",
    isImporting: false,
    toast: null,
    audioQuality: "BEST_ORIGINAL",
    cacheBytes: 48_600_000,
    launcherPreset: "emerald",
    playlists: [
      {
        id: "pl_chill",
        title: "Midnight Chill",
        uploader: "109 Hz",
        sourceUrl: "https://youtube.com/playlist?list=pl_chill",
        thumbnail: null,
        trackCount: 2,
        cachedCount: 1,
        failedCount: 0
      }
    ],
    tracks: [
      {
        id: "pl_chill__v1",
        playlistId: "pl_chill",
        videoId: "v1",
        title: "Elegie",
        artist: "MCK",
        durationSec: 204,
        durationText: "3:24",
        thumbnail: null,
        codec: "opus",
        bitrateKbps: 160,
        fileSizeBytes: 6_200_000,
        cacheProgress: 100,
        cacheState: "CACHED",
        isFavorite: true,
        lastPlayedAt: 1700000000000,
        playCount: 4,
        error: null
      },
      {
        id: "pl_chill__v2",
        playlistId: "pl_chill",
        videoId: "v2",
        title: "Chìm Sâu",
        artist: "MCK ft. Trung Trần",
        durationSec: 156,
        durationText: "2:36",
        thumbnail: null,
        codec: "opus",
        bitrateKbps: 158,
        fileSizeBytes: 0,
        cacheProgress: 0,
        cacheState: "PENDING",
        isFavorite: false,
        lastPlayedAt: 0,
        playCount: 0,
        error: null
      }
    ],
    downloadedTracks: [
      {
        id: "pl_chill__v1",
        playlistId: "pl_chill",
        videoId: "v1",
        title: "Elegie",
        artist: "MCK",
        durationSec: 204,
        durationText: "3:24",
        thumbnail: null,
        codec: "opus",
        bitrateKbps: 160,
        fileSizeBytes: 6_200_000,
        cacheProgress: 100,
        cacheState: "CACHED",
        isFavorite: true
      },
      {
        id: "__offline_downloads___v99",
        playlistId: "__offline_downloads__",
        videoId: "v99",
        title: "Bài Đã Lưu Riêng (Global)",
        artist: "Wren Evans",
        durationSec: 198,
        durationText: "3:18",
        thumbnail: null,
        codec: "opus",
        bitrateKbps: 160,
        fileSizeBytes: 7_400_000,
        cacheProgress: 100,
        cacheState: "CACHED",
        isFavorite: false
      },
      {
        id: "pl_other__v77",
        playlistId: "pl_other",
        videoId: "v77",
        title: "Nắng Ấm Xa Dần",
        artist: "Sơn Tùng M-TP",
        durationSec: 185,
        durationText: "3:05",
        thumbnail: null,
        codec: "opus",
        bitrateKbps: 160,
        fileSizeBytes: 5_900_000,
        cacheProgress: 100,
        cacheState: "CACHED",
        isFavorite: false
      }
    ],
    favorites: [],
    history: [],
    queue: [
      { index: 0, trackId: "pl_chill__v1", title: "Elegie", artist: "MCK", thumbnail: null, isOffline: true, isCurrent: true }
    ],
    currentQueueIndex: 0,
    sync: {
      isRunning: true,
      isPaused: false,
      playlistId: "pl_chill",
      completedCount: 1,
      totalCount: 2,
      currentTitle: "Chìm Sâu"
    },
    player: {
      trackId: "pl_chill__v1",
      playlistId: "pl_chill",
      title: "Elegie",
      artist: "MCK",
      thumbnail: null,
      codecLabel: "OPUS · 160 KBPS",
      isOffline: true,
      isFavorite: true,
      isPlaying: false,
      positionMs: 12_000,
      durationMs: 204_000,
      smartShuffle: false,
      repeatMode: 2,
      speed: 1.0,
      sleepMode: "OFF",
      sleepRemainingSec: 0,
      crossfadeSec: 4
    },
    dsp: {
      enabled: false,
      presetId: "flat",
      bassStrength: 0,
      loudnessGainMb: 0,
      bands: []
    },
    ota: {
      manifestUrl: "https://congdjnhh.github.io/109-hz/manifest.json",
      activeVersion: "3.5.0",
      availableVersion: null,
      availableNotes: "",
      isCustomBundleActive: false,
      isChecking: false,
      lastStatus: "Đang dùng giao diện gốc 3.5.0"
    },
    appUpdate: {
      availableVersion: "3.6.0",
      availableTag: "android-v3.6.0-42",
      downloadUrl: "https://github.com/CongDjnhh/109-hz/releases/download/android-v3.6.0-42/109hz.apk",
      releaseNotes: "Cải thiện chất lượng Crossfade và thêm preset icon mới.",
      isChecking: false,
      isDownloading: false,
      downloadProgress: 0,
      status: "Có bản ứng dụng mới 3.6.0"
    },
    isSearching: false,
    searchResults: [],
    stats: {
      totalPlays: 12,
      totalMinutes: 40,
      cachedCount: 3,
      totalUniqueTracks: 3,
      favoriteCount: 1,
      topArtists: [{ artist: "MCK", plays: 12, thumbnail: null }],
      topTracks: []
    },
    ...overrides
  };
}

async function installV350Bridge(page) {
  await page.addInitScript(() => {
    const calls = [];
    window.__bridgeCalls = calls;
    const methods = [
      "requestState", "clearToast", "selectPlaylist", "importLink", "syncPlaylist",
      "pauseSync", "resumeSync", "deletePlaylist", "recacheTrack", "removeTrackCache",
      "removeTracksFromPlaylist", "deleteDownloadedTracks", "removeTracksCache",
      "playDownloadedTracks", "confirmImportSelectedTracks", "cancelPendingImport", "playPendingPlaylistOnline",
      "checkNativeAppUpdate", "downloadAndInstallNativeUpdate",
      "playTrack", "playAll", "playNextInQueue", "togglePlayPause", "skipNext",
      "skipPrevious", "seekTo", "toggleSmartShuffle", "toggleFavorite", "toggleFavoriteOnline",
      "playCollection", "jumpToQueueIndex", "removeFromQueue", "moveQueueItem",
      "clearUpcomingQueue", "haptic", "setSystemTheme", "cycleRepeatMode",
      "setPlaybackSpeed", "setSleepTimer", "setDspEnabled", "applyEqPreset",
      "setEqBand", "setBassBoost", "setLoudnessGain", "setAudioQuality",
      "setOtaUrl", "checkAndApplyOta", "resetUiToBundled", "setCrossfadeSeconds",
      "searchOnline", "fetchSearchSuggestions", "clearSearchResults",
      "playOnlineSearchResult", "saveOnlineTrack", "createPlaylist", "renamePlaylist",
      "addTrackToPlaylist", "removeTrackFromPlaylist", "moveTrackInPlaylist",
      "exportLibraryBackup", "restoreLibraryBackup", "pickLocalAudio"
    ];
    const mock = {};
    for (const m of methods) {
      mock[m] = (...args) => {
        calls.push({ method: m, args });
        if (m === "exportLibraryBackup") return "{}";
      };
    }
    window.NativeAudio = mock;
  });
}

test("dedicated 'Các nhạc đã tải' renders global downloadedTracks, hides playlist sync banner, and plays downloaded tracks", async ({ page }) => {
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));

  await installV350Bridge(page);
  await page.goto(baseUrl);
  await page.evaluate((s) => window.__onNativeState(s), buildV350State());

  await expect(page.locator("#ui-version-badge")).toHaveText("3.5.0");
  await page.locator('.nav-btn[data-tab="library"]').click();

  // Offline filter chip shows label + live count badge of 3 global downloaded tracks
  await expect(page.locator("#filter-chip-offline")).toContainText("Các nhạc đã tải");
  await expect(page.locator("#offline-filter-count")).toHaveText("3");
  // In playlist view ("all"), sync banner is visible and 2 playlist tracks render
  await expect(page.locator("#sync-banner")).toBeVisible();
  await expect(page.locator("#track-list .track-row")).toHaveCount(2);

  // Switch to "Các nhạc đã tải"
  await page.locator("#filter-chip-offline").click();
  await expect(page.locator("#sync-banner")).toBeHidden();
  await expect(page.locator("#offline-library-header")).toBeVisible();
  await expect(page.locator("#offline-library-header")).toContainText(
    "Xóa bài khỏi playlist sẽ KHÔNG xóa file trong Các nhạc đã tải."
  );
  // Renders all 3 global downloadedTracks even though activePlaylistId only has 2 tracks
  await expect(page.locator("#track-list .track-row")).toHaveCount(3);
  await expect(page.locator("#track-list")).toContainText("Bài Đã Lưu Riêng (Global)");

  // Play all & shuffle buttons + tapping a track dispatch playDownloadedTracks
  await page.locator("#btn-offline-play-all").click();
  await page.locator("#btn-offline-shuffle").click();
  await page.locator("#track-list .track-row").nth(1).click();

  const calls = await page.evaluate(() => window.__bridgeCalls.filter((c) => c.method === "playDownloadedTracks"));
  expect(calls).toEqual([
    { method: "playDownloadedTracks", args: [null, false] },
    { method: "playDownloadedTracks", args: [null, true] },
    { method: "playDownloadedTracks", args: ["__offline_downloads___v99", false] }
  ]);
  expect(errors).toEqual([]);
});

test("multi-select mode bulk-removes from playlist and bulk-deletes from 'Các nhạc đã tải' after confirmation", async ({ page }) => {
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));

  await installV350Bridge(page);
  await page.goto(baseUrl);
  await page.evaluate((s) => window.__onNativeState(s), buildV350State());

  await page.locator('.nav-btn[data-tab="library"]').click();

  // 1) Multi-select in Playlist view -> removeTracksFromPlaylist
  await page.locator("#btn-multi-select").click();
  await expect(page.locator("#bulk-action-bar")).toBeVisible();
  await expect(page.locator("#playlist-drag-hint")).toBeHidden();

  await page.locator("#track-list .track-row").nth(0).click();
  await page.locator("#track-list .track-row").nth(1).click();
  await expect(page.locator("#bulk-selected-count")).toHaveText("Đã chọn 2 bài");
  await expect(page.locator("#btn-bulk-remove-playlist")).toHaveText("Xóa khỏi playlist (2)");
  await expect(page.locator("#btn-bulk-remove-cache")).toHaveText("Xóa file offline (2)");

  await page.locator("#btn-bulk-remove-playlist").click();
  await expect(page.locator("#modal-backdrop")).toBeVisible();
  await expect(page.locator("#modal-body")).toContainText("KHÔNG bị xóa khỏi mục Các nhạc đã tải");
  await page.locator("#btn-confirm-bulk-action").click();

  const plRemoveCall = await page.evaluate(() =>
    window.__bridgeCalls.find((c) => c.method === "removeTracksFromPlaylist")
  );
  expect(plRemoveCall).toEqual({
    method: "removeTracksFromPlaylist",
    args: [JSON.stringify(["pl_chill__v1", "pl_chill__v2"])]
  });
  await expect(page.locator("#bulk-action-bar")).toBeHidden();

  // 2) Multi-select in "Các nhạc đã tải" -> deleteDownloadedTracks with videoIds
  await page.locator("#filter-chip-offline").click();
  await page.locator("#btn-multi-select").click();
  await page.locator("#track-list .track-row").nth(1).click();
  await page.locator("#track-list .track-row").nth(2).click();
  await expect(page.locator("#btn-bulk-delete-downloaded")).toHaveText("Xóa nhạc đã tải (2)");

  await page.locator("#btn-bulk-delete-downloaded").click();
  await expect(page.locator("#modal-backdrop")).toBeVisible();
  await page.locator("#btn-confirm-bulk-action").click();

  const delDlCall = await page.evaluate(() =>
    window.__bridgeCalls.find((c) => c.method === "deleteDownloadedTracks")
  );
  expect(delDlCall).toEqual({
    method: "deleteDownloadedTracks",
    args: [JSON.stringify(["v99", "v77"])]
  });
  expect(errors).toEqual([]);
});

test("Selective YouTube Playlist Import Picker lets user pick individual tracks or select all before downloading", async ({ page }) => {
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));

  await installV350Bridge(page);
  await page.goto(baseUrl);
  await page.evaluate((s) => window.__onNativeState(s), buildV350State({
    pendingImport: {
      playlistId: "PL_TEST",
      sourceUrl: "https://youtube.com/playlist?list=PL_TEST",
      title: "Chill Mix 2026",
      uploader: "109 Hz",
      tracks: [
        { videoId: "vidA", title: "Track A", artist: "Artist 1", durationText: "3:10", isCached: false },
        { videoId: "vidB", title: "Track B", artist: "Artist 2", durationText: "4:05", isCached: true },
        { videoId: "vidC", title: "Track C", artist: "Artist 3", durationText: "2:50", isCached: false }
      ]
    }
  }));

  await expect(page.locator("#pending-import-picker")).toBeVisible();
  await expect(page.locator("#import-picker-count")).toContainText("3/3 bài");

  // Uncheck Track B individually -> 2/3 selected
  await page.locator('.import-picker-row[data-video-id="vidB"]').click();
  await expect(page.locator("#import-picker-count")).toContainText("2/3 bài");

  // Toggle select-all -> back to 3/3, then unselect all -> 0/3, then select Track A and Track C
  await page.locator("#btn-import-select-all").click();
  await expect(page.locator("#import-picker-count")).toContainText("3/3 bài");
  await page.locator("#btn-import-select-all").click();
  await expect(page.locator("#import-picker-count")).toContainText("0/3 bài");
  await page.locator('.import-picker-row[data-video-id="vidA"]').click();
  await page.locator('.import-picker-row[data-video-id="vidC"]').click();
  await page.locator("#btn-import-confirm").click();

  const calls = await page.evaluate(() => window.__bridgeCalls);
  const confirmCall = calls.find((c) => c.method === "confirmImportSelectedTracks");
  expect(confirmCall).toBeTruthy();
  expect(JSON.parse(confirmCall.args[0])).toEqual(["vidA", "vidC"]);

  // Re-open picker and verify "Nghe Online cả danh sách (không tải)" triggers playPendingPlaylistOnline
  await page.evaluate((s) => window.__onNativeState(s), buildV350State({
    pendingImport: {
      playlistId: "PLG5bpInXG8Sc",
      sourceUrl: "https://youtube.com/playlist?list=PLG5bpInXG8Sc&si=B3VXuvC5vumSWE6B",
      title: "\"HVL\" - MCK",
      uploader: "MCK",
      tracks: [
        { videoId: "vidA", title: "Track A", artist: "MCK", durationText: "3:10", isCached: false },
        { videoId: "vidB", title: "Track B", artist: "MCK", durationText: "4:05", isCached: false }
      ]
    }
  }));
  await expect(page.locator("#btn-import-play-online")).toBeVisible();
  await page.locator("#btn-import-play-online").click();
  const callsAfterOnline = await page.evaluate(() => window.__bridgeCalls);
  expect(callsAfterOnline.some((c) => c.method === "playPendingPlaylistOnline")).toBe(true);
  expect(errors).toEqual([]);
});

test("Unified Auto-Update card displays Native APK update banner and triggers download + dual check", async ({ page }) => {
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));

  await installV350Bridge(page);
  await page.goto(baseUrl);
  await page.evaluate((s) => window.__onNativeState(s), buildV350State());

  await page.locator("#btn-open-settings").click();
  await expect(page.locator("#view-settings")).toHaveClass(/is-active/);
  await expect(page.locator("#apk-update-available")).toBeVisible();
  await expect(page.locator("#btn-apk-download")).toContainText("Cập nhật phiên bản App mới (3.6.0)");

  await page.locator("#btn-apk-download").click();
  await page.locator("#btn-ota-check").click();

  // Verify progress bar renders when downloading state arrives
  await page.evaluate((s) => window.__onNativeState(s), buildV350State({
    appUpdate: {
      availableVersion: "3.6.0",
      availableTag: "android-v3.6.0-42",
      downloadUrl: "https://github.com/CongDjnhh/109-hz/releases/download/android-v3.6.0-42/109hz.apk",
      releaseNotes: "Cải thiện Crossfade.",
      isChecking: false,
      isDownloading: true,
      downloadProgress: 64,
      status: "Đang tải APK 3.6.0..."
    }
  }));
  await expect(page.locator("#apk-progress-wrap")).toBeVisible();
  await expect(page.locator("#apk-progress-label")).toHaveText("64%");

  const calls = await page.evaluate(() => window.__bridgeCalls);
  expect(calls.some((c) => c.method === "downloadAndInstallNativeUpdate")).toBe(true);
  expect(calls.some((c) => c.method === "checkAndApplyOta")).toBe(true);
  expect(calls.some((c) => c.method === "checkNativeAppUpdate")).toBe(true);
  expect(errors).toEqual([]);
});
