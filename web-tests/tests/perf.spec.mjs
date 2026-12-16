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
  ".json": "application/json; charset=utf-8"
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
  if (server) await new Promise((resolve) => server.close(resolve));
});

function buildLargeState(trackCount = 2000) {
  const tracks = [];
  for (let i = 0; i < trackCount; i++) {
    tracks.push({
      id: `pl_big__v${i}`,
      playlistId: "pl_big",
      videoId: `v${i}`,
      title: `Track Number ${i} — Midnight Session`,
      artist: `Artist ${i % 25}`,
      durationSec: 210,
      durationText: "3:30",
      thumbnail: null,
      codec: "opus",
      bitrateKbps: 160,
      fileSizeBytes: 5_000_000,
      cacheProgress: 100,
      cacheState: "CACHED",
      isFavorite: i % 10 === 0,
      lastPlayedAt: i < 20 ? 1700000000000 - i * 1000 : 0,
      playCount: i < 20 ? 5 : 0,
      error: null
    });
  }
  return {
    activePlaylistId: "pl_big",
    isImporting: false,
    toast: null,
    audioQuality: "BEST_ORIGINAL",
    cacheBytes: trackCount * 5_000_000,
    playlists: [
      {
        id: "pl_big",
        title: "2000 Tracks Stress Playlist",
        uploader: "109 Hz",
        sourceUrl: "https://youtube.com/playlist?list=pl_big",
        thumbnail: null,
        trackCount,
        cachedCount: trackCount,
        failedCount: 0
      }
    ],
    tracks,
    favorites: tracks.filter((t) => t.isFavorite),
    history: tracks.slice(0, 20),
    queue: tracks.slice(0, 20).map((t, idx) => ({
      index: idx,
      trackId: t.id,
      title: t.title,
      artist: t.artist,
      thumbnail: null,
      isOffline: true,
      isCurrent: idx === 0
    })),
    currentQueueIndex: 0,
    sync: { isRunning: false, isPaused: false, playlistId: null, completedCount: trackCount, totalCount: trackCount, currentTitle: "" },
    player: {
      trackId: "pl_big__v0",
      playlistId: "pl_big",
      title: tracks[0].title,
      artist: tracks[0].artist,
      thumbnail: null,
      codecLabel: "OPUS · 160 KBPS",
      isOffline: true,
      isFavorite: true,
      isPlaying: true,
      positionMs: 10_000,
      durationMs: 210_000,
      smartShuffle: false,
      repeatMode: 2,
      speed: 1.0,
      sleepMode: "OFF",
      sleepRemainingSec: 0,
      crossfadeSec: 0
    },
    dsp: {
      enabled: true,
      presetId: "custom",
      bassStrength: 200,
      loudnessGainMb: 100,
      bands: [
        { index: 0, freqHz: 60, levelMb: 100, minMb: -1200, maxMb: 1200 },
        { index: 1, freqHz: 230, levelMb: 0, minMb: -1200, maxMb: 1200 },
        { index: 2, freqHz: 910, levelMb: 200, minMb: -1200, maxMb: 1200 },
        { index: 3, freqHz: 3600, levelMb: 100, minMb: -1200, maxMb: 1200 },
        { index: 4, freqHz: 14000, levelMb: 300, minMb: -1200, maxMb: 1200 }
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
    lyrics: { trackId: "pl_big__v0", isLoading: false, synced: null, plain: null },
    stats: { totalPlays: 100, totalMinutes: 350, cachedCount: trackCount, totalUniqueTracks: trackCount, favoriteCount: 200, topArtists: [], topTracks: [] }
  };
}

test("2000-track playback tick stays under 5ms, preserves track DOM nodes, and keeps EQ slider alive while dragging", async ({ page }) => {
  await page.addInitScript(() => {
    window.NativeAudio = new Proxy({}, { get: () => () => {} });
  });
  await page.goto(baseUrl);

  const state = buildLargeState(2000);
  await page.evaluate((s) => window.__onNativeState(s), state);

  // Switch to Library tab so track list is visible
  await page.locator('.nav-btn[data-tab="library"]').click();

  const metrics = await page.evaluate((s) => {
    const firstRowBefore = document.querySelector("#track-list .track-row");
    const eqInputBefore = document.querySelector('#eq-bands input[type="range"]');
    const renderedRowsCount = document.querySelectorAll("#track-list .track-row").length;

    // Simulate 15 playback position ticks
    const iterations = 15;
    const t0 = performance.now();
    for (let i = 1; i <= iterations; i++) {
      const nextPlayer = { ...s.player, positionMs: 10_000 + i * 500 };
      if (typeof window.__onPlayback === "function") {
        window.__onPlayback(nextPlayer);
      } else {
        window.__onNativeState({ ...s, player: nextPlayer });
      }
    }
    const elapsedMs = performance.now() - t0;
    const avgMs = elapsedMs / iterations;

    const firstRowAfter = document.querySelector("#track-list .track-row");
    const eqInputAfter = document.querySelector('#eq-bands input[type="range"]');

    return {
      avgMs: Number(avgMs.toFixed(2)),
      renderedRowsCount,
      sameTrackNode: firstRowBefore !== null && firstRowBefore === firstRowAfter,
      sameEqNode: eqInputBefore !== null && eqInputBefore === eqInputAfter && eqInputBefore.isConnected
    };
  }, state);

  console.log("[PERF-2000]", JSON.stringify(metrics));

  expect(metrics.avgMs).toBeLessThan(5);
  expect(metrics.sameTrackNode).toBe(true);
  expect(metrics.sameEqNode).toBe(true);
  expect(metrics.renderedRowsCount).toBeLessThanOrEqual(120);
});
