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
  const addr = server.address();
  baseUrl = `http://127.0.0.1:${addr.port}`;
});

test.afterAll(async () => {
  if (server) {
    await new Promise((resolve) => server.close(resolve));
  }
});

function buildMockState(overrides = {}) {
  return {
    activePlaylistId: "pl_1",
    isImporting: false,
    toast: null,
    audioQuality: "BEST_ORIGINAL",
    cacheBytes: 12_500_000,
    playlists: [
      {
        id: "pl_1",
        title: "Offline Mix",
        uploader: "109 Hz",
        sourceUrl: "https://youtube.com/playlist?list=pl_1",
        thumbnail: null,
        trackCount: 2,
        cachedCount: 2,
        failedCount: 0
      }
    ],
    tracks: [
      {
        id: "pl_1__v1",
        playlistId: "pl_1",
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
        isFavorite: false,
        lastPlayedAt: 1700000000000,
        playCount: 3,
        error: null
      },
      {
        id: "pl_1__v2",
        playlistId: "pl_1",
        videoId: "v2",
        title: "Chìm Sâu",
        artist: "MCK ft. Trung Trần",
        durationSec: 156,
        durationText: "2:36",
        thumbnail: null,
        codec: "opus",
        bitrateKbps: 158,
        fileSizeBytes: 6_300_000,
        cacheProgress: 100,
        cacheState: "CACHED",
        isFavorite: true,
        lastPlayedAt: 1700000001000,
        playCount: 5,
        error: null
      }
    ],
    favorites: [
      {
        id: "pl_1__v2",
        playlistId: "pl_1",
        videoId: "v2",
        title: "Chìm Sâu",
        artist: "MCK ft. Trung Trần",
        durationSec: 156,
        durationText: "2:36",
        thumbnail: null,
        codec: "opus",
        bitrateKbps: 158,
        fileSizeBytes: 6_300_000,
        cacheProgress: 100,
        cacheState: "CACHED",
        isFavorite: true,
        lastPlayedAt: 1700000001000,
        playCount: 5,
        error: null
      }
    ],
    history: [],
    queue: [
      { index: 0, trackId: "pl_1__v1", title: "Elegie", artist: "MCK", thumbnail: null, isOffline: true, isCurrent: true }
    ],
    currentQueueIndex: 0,
    sync: { isRunning: false, isPaused: false, playlistId: null, completedCount: 2, totalCount: 2, currentTitle: "" },
    player: {
      trackId: "pl_1__v1",
      playlistId: "pl_1",
      title: "Elegie",
      artist: "MCK",
      thumbnail: null,
      codecLabel: "OPUS · 160 KBPS",
      isOffline: true,
      isFavorite: false,
      isPlaying: true,
      positionMs: 30_000,
      durationMs: 204_000,
      smartShuffle: false,
      repeatMode: 2,
      speed: 1.0,
      sleepMode: "OFF",
      sleepRemainingSec: 0,
      crossfadeSec: 0
    },
    dsp: {
      enabled: false,
      presetId: "flat",
      bassStrength: 0,
      loudnessGainMb: 0,
      bands: [
        { index: 0, freqHz: 60, levelMb: 0, minMb: -1200, maxMb: 1200 },
        { index: 1, freqHz: 230, levelMb: 0, minMb: -1200, maxMb: 1200 }
      ]
    },
    ota: {
      manifestUrl: "https://congdjnhh.github.io/109-hz/manifest.json",
      activeVersion: "3.2.1",
      availableVersion: null,
      availableNotes: "",
      isCustomBundleActive: false,
      isChecking: false,
      lastStatus: "Đang dùng giao diện gốc 3.2.1"
    },
    isSearching: false,
    searchResults: [],
    lyrics: { trackId: "pl_1__v1", isLoading: false, synced: null, plain: null },
    stats: {
      totalPlays: 8,
      totalMinutes: 25,
      cachedCount: 2,
      totalUniqueTracks: 2,
      favoriteCount: 1,
      topArtists: [{ artist: "MCK", plays: 8, thumbnail: null }],
      topTracks: []
    },
    ...overrides
  };
}

async function installMockBridge(page) {
  await page.addInitScript(() => {
    const calls = [];
    window.__bridgeCalls = calls;
    const methods = [
      "requestState", "clearToast", "selectPlaylist", "importLink", "syncPlaylist",
      "pauseSync", "resumeSync", "deletePlaylist", "recacheTrack", "removeTrackCache",
      "playTrack", "playAll", "playNextInQueue", "togglePlayPause", "skipNext",
      "skipPrevious", "seekTo", "toggleSmartShuffle", "toggleFavorite", "toggleFavoriteOnline",
      "playCollection", "jumpToQueueIndex", "removeFromQueue", "moveQueueItem",
      "clearUpcomingQueue", "haptic", "setSystemTheme", "cycleRepeatMode",
      "setPlaybackSpeed", "setSleepTimer", "setDspEnabled", "applyEqPreset",
      "setEqBand", "setBassBoost", "setLoudnessGain", "setAudioQuality",
      "setOtaUrl", "checkAndApplyOta", "resetUiToBundled", "setCrossfadeSeconds",
      "searchOnline", "clearSearchResults", "playOnlineSearchResult", "saveOnlineTrack",
      "createPlaylist", "renamePlaylist", "addTrackToPlaylist", "removeTrackFromPlaylist",
      "fetchLyrics", "exportLibraryBackup", "restoreLibraryBackup", "pickLocalAudio"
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

test("boots with mock bridge, renders native state, and dispatches playback & favorite actions without errors", async ({ page }) => {
  const pageErrors = [];
  page.on("pageerror", (err) => pageErrors.push(err.message));

  await installMockBridge(page);
  await page.goto(baseUrl);

  // App should request initial state on boot
  const bootCalls = await page.evaluate(() => window.__bridgeCalls.map((c) => c.method));
  expect(bootCalls).toContain("requestState");

  // Push native state into WebView callback
  const state = buildMockState();
  await page.evaluate((s) => window.__onNativeState(s), state);

  await expect(page.locator("#ui-version-badge")).toHaveText("3.2.1");
  await expect(page.locator("#mini-player")).toBeVisible();
  await expect(page.locator("#mini-title")).toHaveText("Elegie");
  await expect(page.locator("#mini-play-btn")).toHaveClass(/is-playing/);

  await page.locator("#mini-tap-area").click();
  await expect(page.locator("#now-playing-sheet")).toHaveClass(/is-open/);
  await expect(page.locator("#np-listening-label")).toHaveText("Đang phát · Có thể nghe ngoại tuyến");
  await expect(page.locator("#np-queue-count")).toHaveText("1");
  await page.locator("#btn-np-queue-inline").click();
  await expect(page.locator("#modal-backdrop")).toBeVisible();
  await expect(page.locator("#modal-title")).toHaveText("Hàng đợi phát");
  await page.locator("#btn-modal-close").click();
  await page.locator("#btn-close-np").click();

  // Mini-player should not overlap bottom navigation
  const miniBox = await page.locator("#mini-player").boundingBox();
  const navBox = await page.locator("#bottom-nav").boundingBox();
  expect(miniBox).not.toBeNull();
  expect(navBox).not.toBeNull();
  expect(miniBox.y + miniBox.height).toBeLessThanOrEqual(navBox.y);

  // Trigger transport controls via UI
  await page.locator("#mini-play-btn").click();
  await page.locator("#mini-next-btn").click();

  // Switch to Library tab and toggle favorite on first track
  await page.locator('.nav-btn[data-tab="library"]').click();
  await expect(page.locator("#view-library")).toHaveClass(/is-active/);
  await expect(page.locator(".track-row")).toHaveCount(2);

  await page.locator(".track-row").first().locator(".tr-fav-btn").click();

  // Search filter without diacritics in library
  await page.locator("#track-search").fill("chim sau");
  await expect(page.locator(".track-row")).toHaveCount(1);
  await expect(page.locator(".track-row .tr-title")).toHaveText("Chìm Sâu");

  const calls = await page.evaluate(() => window.__bridgeCalls);
  expect(calls.some((c) => c.method === "togglePlayPause")).toBe(true);
  expect(calls.some((c) => c.method === "skipNext")).toBe(true);
  expect(calls.some((c) => c.method === "toggleFavorite" && c.args[0] === "pl_1__v1")).toBe(true);
  expect(pageErrors).toEqual([]);
});
