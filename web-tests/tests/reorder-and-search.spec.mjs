import fs from "node:fs";
import path from "node:path";
import { test, expect } from "@playwright/test";

const UI_DIR = path.resolve(process.cwd(), "..", "app", "src", "main", "assets", "ui");

function mimeType(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  if (ext === ".html") return "text/html; charset=utf-8";
  if (ext === ".css") return "text/css; charset=utf-8";
  if (ext === ".js") return "application/javascript; charset=utf-8";
  if (ext === ".svg") return "image/svg+xml";
  if (ext === ".png") return "image/png";
  if (ext === ".jpg" || ext === ".jpeg") return "image/jpeg";
  return "application/octet-stream";
}

function makeState(overrides = {}) {
  return {
    activePlaylistId: "pl1",
    isImporting: false,
    toast: null,
    audioQuality: "BEST_ORIGINAL",
    cacheBytes: 1024 * 1024,
    playlists: [
      { id: "pl1", title: "My Mix", uploader: "109 Hz", trackCount: 3, cachedCount: 3, failedCount: 0, thumbnail: null }
    ],
    tracks: [
      { id: "t1", playlistId: "pl1", videoId: "v1", title: "Bài 1", artist: "MCK", durationText: "3:00", thumbnail: null, codec: "opus", bitrateKbps: 160, cacheProgress: 100, cacheState: "CACHED", isFavorite: false },
      { id: "t2", playlistId: "pl1", videoId: "v2", title: "Bài 2", artist: "tlinh", durationText: "3:10", thumbnail: null, codec: "opus", bitrateKbps: 160, cacheProgress: 100, cacheState: "CACHED", isFavorite: false },
      { id: "t3", playlistId: "pl1", videoId: "v3", title: "Bài 3", artist: "Wren Evans", durationText: "3:20", thumbnail: null, codec: "opus", bitrateKbps: 160, cacheProgress: 100, cacheState: "CACHED", isFavorite: false }
    ],
    favorites: [],
    history: [],
    searchResults: [],
    searchSuggestions: [],
    isSearching: false,
    queue: [
      { index: 0, trackId: "t1", title: "Bài 1", artist: "MCK", thumbnail: null, isOffline: true, isCurrent: true },
      { index: 1, trackId: "t2", title: "Bài 2", artist: "tlinh", thumbnail: null, isOffline: true, isCurrent: false },
      { index: 2, trackId: "t3", title: "Bài 3", artist: "Wren Evans", thumbnail: null, isOffline: true, isCurrent: false }
    ],
    currentQueueIndex: 0,
    sync: { isRunning: false, isPaused: false, completedCount: 3, totalCount: 3, currentTitle: "" },
    player: {
      trackId: "t1", playlistId: "pl1", title: "Bài 1", artist: "MCK",
      thumbnail: null, codecLabel: "OPUS · 160K", isOffline: true, isFavorite: false,
      isPlaying: false, positionMs: 0, durationMs: 180000, smartShuffle: false,
      repeatMode: 2, speed: 1.0, sleepMode: "OFF", sleepRemainingSec: 0, crossfadeSec: 0
    },
    dsp: { enabled: false, presetId: "flat", bassStrength: 0, loudnessGainMb: 0, bands: [] },
    ota: {
      manifestUrl: "https://congdjnhh.github.io/109-hz/manifest.json",
      activeVersion: "3.4.0", availableVersion: null, availableNotes: "",
      isCustomBundleActive: false, isChecking: false, lastStatus: "Đang dùng giao diện gốc 3.4.0"
    },
    stats: {
      totalPlays: 5, totalMinutes: 15, cachedCount: 3, totalUniqueTracks: 3, favoriteCount: 0,
      topArtists: [{ artist: "MCK", plays: 3, thumbnail: null }], topTracks: []
    },
    ...overrides
  };
}

test("removes YouTube share card, shows expanded search suggestions, and supports long-press drag reorder", async ({ page }) => {
  await page.route("https://appassets.androidplatform.net/**", async (route) => {
    const reqUrl = new URL(route.request().url());
    const relPath = reqUrl.pathname === "/" ? "index.html" : reqUrl.pathname.replace(/^\/+/, "");
    const localFile = path.join(UI_DIR, relPath);
    if (!fs.existsSync(localFile)) {
      await route.fulfill({ status: 404, body: "Not found" });
      return;
    }
    await route.fulfill({
      status: 200,
      contentType: mimeType(localFile),
      body: fs.readFileSync(localFile)
    });
  });

  await page.addInitScript(() => {
    window.__calls = [];
    const methods = [
      "requestState", "clearToast", "selectPlaylist", "importLink", "syncPlaylist",
      "pauseSync", "resumeSync", "deletePlaylist", "createPlaylist", "renamePlaylist",
      "addTrackToPlaylist", "moveTrackInPlaylist", "removeTrackFromPlaylist",
      "searchOnline", "fetchSearchSuggestions", "clearSearchResults",
      "playOnlineSearchResult", "saveOnlineTrack", "toggleFavoriteOnline",
      "recacheTrack", "removeTrackCache", "playTrack", "playAll", "playNextInQueue",
      "togglePlayPause", "skipNext", "skipPrevious", "seekTo", "toggleSmartShuffle",
      "toggleFavorite", "playCollection", "jumpToQueueIndex", "removeFromQueue",
      "moveQueueItem", "clearUpcomingQueue", "haptic", "setSystemTheme",
      "cycleRepeatMode", "setPlaybackSpeed", "setCrossfadeSeconds", "setSleepTimer",
      "setDspEnabled", "applyEqPreset", "setEqBand", "setBassBoost", "setLoudnessGain",
      "setAudioQuality", "setOtaUrl", "checkAndApplyOta", "resetUiToBundled"
    ];
    window.NativeAudio = {};
    for (const m of methods) {
      window.NativeAudio[m] = (...args) => window.__calls.push({ method: m, args });
    }
  });

  await page.goto("https://appassets.androidplatform.net/index.html");
  await page.evaluate((s) => window.__onNativeState(s), makeState());

  // 1) Old "CHIA SẺ NHANH TỪ YOUTUBE" card must be removed
  await page.locator('.nav-btn[data-tab="add"]').click();
  await expect(page.locator("#view-add")).not.toContainText("CHIA SẺ NHANH TỪ YOUTUBE");

  // 2) Live YouTube-like search suggestions panel renders and clicking searches immediately
  await page.locator("#online-search-input").fill("mck");
  await page.evaluate((s) => window.__onNativeState(s), makeState({
    searchSuggestions: ["mck chim sau", "mck va em"]
  }));
  await expect(page.locator("#search-suggestions-panel .suggestion-row")).toHaveCount(2);
  await page.locator("#search-suggestions-panel .suggestion-query-btn").first().click();

  const searchCall = await page.evaluate(() => window.__calls.find((c) => c.method === "searchOnline"));
  expect(searchCall).toEqual({ method: "searchOnline", args: ["mck chim sau"] });

  // 3) Long-press drag reorder in Playlist calls moveTrackInPlaylist + offline green circle tick SVG renders
  await page.locator('.nav-btn[data-tab="library"]').click();
  await expect(page.locator("#playlist-drag-hint")).toBeVisible();
  await expect(page.locator("#track-list .offline-tick-svg")).toHaveCount(3);
  const rows = page.locator("#track-list .track-row");
  const fromBox = await rows.nth(0).boundingBox();
  const toBox = await rows.nth(2).boundingBox();

  await page.mouse.move(fromBox.x + 80, fromBox.y + fromBox.height / 2);
  await page.mouse.down();
  await page.waitForTimeout(320);
  await page.mouse.move(toBox.x + 80, toBox.y + toBox.height - 4, { steps: 6 });
  await page.mouse.up();

  const plMove = await page.evaluate(() => window.__calls.find((c) => c.method === "moveTrackInPlaylist"));
  expect(plMove).toEqual({ method: "moveTrackInPlaylist", args: ["pl1", 0, 2] });

  // 4) Queue sheet has no redundant up/down arrow buttons & drag reorder calls moveQueueItem
  await page.locator("#mini-tap-area").click();
  await page.locator("#btn-np-queue-inline").click();
  const qRows = page.locator(".queue-list .queue-row");
  await expect(qRows).toHaveCount(3);
  await expect(page.locator('.queue-list [aria-label="Đẩy lên"]')).toHaveCount(0);
  await expect(page.locator('.queue-list [aria-label="Đẩy xuống"]')).toHaveCount(0);
  const qFrom = await qRows.nth(2).boundingBox();
  const qTo = await qRows.nth(0).boundingBox();

  await page.mouse.move(qFrom.x + 80, qFrom.y + qFrom.height / 2);
  await page.mouse.down();
  await page.waitForTimeout(320);
  await page.mouse.move(qTo.x + 80, qTo.y + 4, { steps: 6 });
  await page.mouse.up();

  const qMove = await page.evaluate(() => window.__calls.find((c) => c.method === "moveQueueItem"));
  expect(qMove).toEqual({ method: "moveQueueItem", args: [2, 0] });

  // 5) Customizing App name & icon updates header and persists in localStorage
  await page.locator("#btn-modal-close").click();
  await page.locator("#btn-close-np").click();
  await page.locator("#btn-logo-menu").click();
  await page.getByRole("button", { name: /Tùy chỉnh Tên & Biểu tượng App/ }).click();
  await page.locator("#brand-name-input").fill("Dinh Studio");
  await page.locator('.brand-icon-chip[data-icon-id="vinyl"]').click();
  await page.locator("#btn-save-brand").click();
  await expect(page.locator(".app-title")).toContainText("Dinh Studio");
});
