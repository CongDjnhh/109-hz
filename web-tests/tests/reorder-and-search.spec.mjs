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
      "addToQueue", "addOnlineTrackToQueue",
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

  // 3) Drag reorder via drag-handle (≡) in Playlist calls moveTrackInPlaylist + offline green circle tick SVG renders
  await page.locator('.nav-btn[data-tab="library"]').click();
  await expect(page.locator("#playlist-drag-hint")).toBeVisible();
  await expect(page.locator("#track-list .offline-tick-svg")).toHaveCount(3);
  const rows = page.locator("#track-list .track-row");
  const fromBox = await rows.nth(0).locator(".drag-handle").boundingBox();
  const toBox = await rows.nth(2).boundingBox();

  await page.mouse.move(fromBox.x + fromBox.width / 2, fromBox.y + fromBox.height / 2);
  await page.mouse.down();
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
  await page.waitForTimeout(300);
  const qFrom = await qRows.nth(2).boundingBox();
  const qTo = await qRows.nth(0).boundingBox();

  await page.mouse.move(qFrom.x + 80, qFrom.y + qFrom.height / 2);
  await page.mouse.down();
  await page.waitForTimeout(320);
  await page.mouse.move(qTo.x + 80, qTo.y + 4, { steps: 6 });
  await page.mouse.up();

  const qMove = await page.evaluate(() => window.__calls.find((c) => c.method === "moveQueueItem"));
  expect(qMove).toEqual({ method: "moveQueueItem", args: [2, 0] });
});

test("long-press opens track options with 'Thêm bài hát vào hàng đợi' in Library, Home Recent, and Online Search", async ({ page }) => {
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
      "requestState", "clearToast", "selectPlaylist", "playTrack", "playAll",
      "playNextInQueue", "addToQueue", "addOnlineTrackToQueue", "playOnlineSearchResult",
      "saveOnlineTrack", "toggleFavoriteOnline", "playCollection", "haptic", "setSystemTheme"
    ];
    window.NativeAudio = {};
    for (const m of methods) {
      window.NativeAudio[m] = (...args) => window.__calls.push({ method: m, args });
    }
  });

  await page.goto("https://appassets.androidplatform.net/index.html");
  const state = makeState({
    history: [
      { id: "t2", playlistId: "pl1", videoId: "v2", title: "Bài 2", artist: "tlinh", durationText: "3:10", thumbnail: null, codec: "opus", bitrateKbps: 160, cacheProgress: 100, cacheState: "CACHED", isFavorite: false }
    ],
    searchResults: [
      { videoId: "yt99", title: "Online Hit", artist: "MCK", durationSec: 195, durationText: "3:15", thumbnail: null, isCached: false, isFavorite: false }
    ]
  });
  await page.evaluate((s) => window.__onNativeState(s), state);

  // 1) Long-press on Home -> Recently played card opens track options with Add to Queue
  const recentCard = page.locator("#home-recent-rail .media-card").first();
  const rBox = await recentCard.boundingBox();
  await page.mouse.move(rBox.x + rBox.width / 2, rBox.y + rBox.height / 2);
  await page.mouse.down();
  await page.waitForTimeout(520);
  await page.mouse.up();
  await expect(page.locator("#bottom-modal")).toBeVisible();
  await expect(page.locator("#modal-body")).toContainText("Thêm bài hát vào hàng đợi");
  await page.locator("#modal-body .modal-action", { hasText: "Thêm bài hát vào hàng đợi" }).click();
  const homeCall = await page.evaluate(() => window.__calls.find((c) => c.method === "addToQueue"));
  expect(homeCall).toEqual({ method: "addToQueue", args: ["t2"] });

  // 2) Long-press without moving on a Playlist track opens track options with Add to Queue
  await page.locator('.nav-btn[data-tab="library"]').click();
  const plRow = page.locator("#track-list .track-row").nth(0);
  await plRow.scrollIntoViewIfNeeded();
  const pBox = await plRow.boundingBox();
  await page.mouse.move(pBox.x + 80, pBox.y + pBox.height / 2);
  await page.mouse.down();
  await page.waitForTimeout(560);
  await page.mouse.up();
  await expect(page.locator("#bottom-modal")).toBeVisible();
  await expect(page.locator("#modal-body")).toContainText("Thêm bài hát vào hàng đợi");
  await expect(page.locator("#modal-body")).toContainText("Thêm vào Playlist khác...");
  await page.locator("#btn-modal-close").click();

  // 3) Long-press on Online Search result opens online options with Add to Queue
  await page.locator('.nav-btn[data-tab="add"]').click();
  const sRow = page.locator("#online-search-results .search-row").first();
  const sBox = await sRow.boundingBox();
  await page.mouse.move(sBox.x + 80, sBox.y + sBox.height / 2);
  await page.mouse.down();
  await page.waitForTimeout(520);
  await page.mouse.up();
  await expect(page.locator("#bottom-modal")).toBeVisible();
  await expect(page.locator("#modal-body")).toContainText("Thêm bài hát vào hàng đợi");
  await expect(page.locator("#modal-body")).toContainText("Tải lưu Offline");
  await page.locator("#modal-body .modal-action", { hasText: "Thêm bài hát vào hàng đợi" }).click();
  const onlineCall = await page.evaluate(() => window.__calls.find((c) => c.method === "addOnlineTrackToQueue"));
  expect(onlineCall).toEqual({ method: "addOnlineTrackToQueue", args: ["yt99", "Online Hit", "MCK", 195, ""] });

  // 4) Top banner switches to APK native update when appUpdate.availableVersion is present
  await page.evaluate(() => {
    window.NativeAudio.downloadAndInstallNativeUpdate = () => window.__calls.push({ method: "downloadAndInstallNativeUpdate", args: [] });
  });
  await page.evaluate((s) => window.__onNativeState(s), makeState({
    appUpdate: { availableVersion: "3.5.6", availableTag: "android-v3.5.6-25", downloadUrl: "https://github.com/CongDjnhh/109-hz/releases/download/android-v3.5.6-25/app-release.apk", releaseNotes: "New", isChecking: false, isDownloading: false, downloadProgress: 0, status: "Có bản mới" }
  }));
  await expect(page.locator("#ota-banner")).toBeVisible();
  await expect(page.locator("#ota-banner-title")).toContainText("3.5.6");
  await page.locator("#btn-ota-banner-apply").click();
  const apkCall = await page.evaluate(() => window.__calls.find((c) => c.method === "downloadAndInstallNativeUpdate"));
  expect(apkCall).toEqual({ method: "downloadAndInstallNativeUpdate", args: [] });

  // 5) Multi-select bulk actions: Add to Queue & Add to Playlist with animated bar + modal
  await page.evaluate(() => {
    window.NativeAudio.addTracksToQueue = (json) => window.__calls.push({ method: "addTracksToQueue", args: [json] });
    window.NativeAudio.addTracksToPlaylist = (json, plId) => window.__calls.push({ method: "addTracksToPlaylist", args: [json, plId] });
  });
  await page.locator('.nav-btn[data-tab="library"]').click();
  await page.locator("#btn-multi-select").click();
  await expect(page.locator("#bulk-action-bar")).toBeVisible();
  await page.locator("#track-list .track-row").nth(0).click();
  await page.locator("#track-list .track-row").nth(2).click();
  await expect(page.locator("#btn-bulk-add-queue")).toContainText("Thêm vào hàng đợi (2)");
  await page.locator("#btn-bulk-add-queue").click();
  const bulkQCall = await page.evaluate(() => window.__calls.find((c) => c.method === "addTracksToQueue"));
  expect(bulkQCall).toEqual({ method: "addTracksToQueue", args: [JSON.stringify(["t1", "t3"])] });

  await page.locator("#btn-multi-select").click();
  await page.locator("#track-list .track-row").nth(1).click();
  await page.locator("#btn-bulk-add-playlist").click();
  await expect(page.locator("#modal-backdrop")).toHaveClass(/is-open/);
  await page.locator("#modal-body .modal-action", { hasText: "My Mix" }).click();
  const bulkPlCall = await page.evaluate(() => window.__calls.find((c) => c.method === "addTracksToPlaylist"));
  expect(bulkPlCall).toEqual({ method: "addTracksToPlaylist", args: [JSON.stringify(["t2"]), "pl1"] });

  // 6) Long-press delete shows 2-option choice -> entering multi-select pre-selects that track
  await page.evaluate(() => {
    window.NativeAudio.restoreRemovedOfflineTracks = (json) => window.__calls.push({ method: "restoreRemovedOfflineTracks", args: [json] });
    window.NativeAudio.permanentlyDeleteRemovedOffline = (json) => window.__calls.push({ method: "permanentlyDeleteRemovedOffline", args: [json] });
  });
  const firstRow = page.locator("#track-list .track-row").nth(0);
  await firstRow.locator(".tr-more-btn").click();
  await page.locator("#modal-body .modal-action", { hasText: "Xóa file offline bài này khỏi máy" }).click();
  await expect(page.locator("#modal-body")).toContainText("Chỉ xóa bài này");
  await page.locator("#modal-body .modal-action", { hasText: "Chọn nhiều bài để xóa..." }).click();
  await expect(page.locator("#bulk-action-bar")).toBeVisible();
  await expect(page.locator("#bulk-selected-count")).toContainText("Đã chọn 1 bài");
  await page.locator("#btn-bulk-cancel").click();

  // 7) Dedicated "Đã xóa offline" chip plays online on tap and restores ONLY the 1 chosen track
  await page.evaluate((s) => window.__onNativeState(s), makeState({
    removedOfflineTracks: [
      { id: "__removed_offline___v9", playlistId: "__removed_offline__", videoId: "v9", title: "Deleted Track", artist: "MCK", durationSec: 200, durationText: "3:20", thumbnail: null, codec: null, bitrateKbps: 0, cacheProgress: 0, cacheState: "PENDING", isFavorite: false }
    ]
  }));
  await page.locator("#filter-chip-removed").click();
  await expect(page.locator("#sync-banner")).toBeHidden();
  const remRow = page.locator("#track-list .track-row").first();
  await expect(remRow).toContainText("Deleted Track");
  await remRow.click();
  const onlinePlayCall = await page.evaluate(() => window.__calls.find((c) => c.method === "playOnlineSearchResult"));
  expect(onlinePlayCall).toEqual({ method: "playOnlineSearchResult", args: ["v9", "Deleted Track", "MCK", 200, ""] });
  await remRow.locator(".tr-more-btn").click();
  await page.locator("#modal-body .modal-action", { hasText: "Tải lại offline bài này" }).click();
  const restoreCall = await page.evaluate(() => window.__calls.find((c) => c.method === "restoreRemovedOfflineTracks"));
  expect(restoreCall).toEqual({ method: "restoreRemovedOfflineTracks", args: [JSON.stringify(["__removed_offline___v9"])] });
});
