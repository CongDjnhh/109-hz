(function () {
  "use strict";

  const PRESETS = [
    { id: "flat", label: "Pure Direct" },
    { id: "bass", label: "Warm Bass" },
    { id: "vocal", label: "Vocal Clarity" },
    { id: "acoustic", label: "Acoustic" },
    { id: "electronic", label: "Studio Club" },
    { id: "custom", label: "Tùy chỉnh" }
  ];

  const SPEEDS = [1.0, 1.25, 1.5, 2.0, 0.75];

  const uiState = {
    activeTab: "library",
    nowPlayingOpen: false,
    searchQuery: "",
    isSeeking: false,
    lastExtractedThumb: null,
    activeToastText: null,
    native: null,
    toastTimer: null
  };

  function bridge() {
    return window.NativeAudio || null;
  }

  function formatDuration(sec) {
    if (!sec || sec <= 0) return "0:00";
    const s = Math.floor(sec);
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const rem = s % 60;
    if (h > 0) return h + ":" + String(m).padStart(2, "0") + ":" + String(rem).padStart(2, "0");
    return m + ":" + String(rem).padStart(2, "0");
  }

  function formatBytes(bytes) {
    if (!bytes || bytes <= 0) return "0 MB";
    if (bytes < 1024 * 1024) return Math.round(bytes / 1024) + " KB";
    return (bytes / (1024 * 1024)).toFixed(1) + " MB";
  }

  function formatFreq(hz) {
    return hz >= 1000 ? (hz / 1000).toFixed(hz % 1000 === 0 ? 0 : 1) + "kHz" : hz + "Hz";
  }

  function showToast(msg) {
    const el = document.getElementById("toast");
    if (uiState.activeToastText === msg && !el.hidden) return;
    uiState.activeToastText = msg;
    el.textContent = msg;
    el.hidden = false;
    clearTimeout(uiState.toastTimer);
    uiState.toastTimer = setTimeout(function () {
      el.hidden = true;
      uiState.activeToastText = null;
      if (bridge()) bridge().clearToast();
    }, 3600);
  }

  function applyDynamicBackdrop(thumbUrl) {
    if (!thumbUrl || thumbUrl === uiState.lastExtractedThumb) return;
    uiState.lastExtractedThumb = thumbUrl;

    const img = new Image();
    img.crossOrigin = "anonymous";
    img.onload = function () {
      try {
        const canvas = document.createElement("canvas");
        canvas.width = 16;
        canvas.height = 16;
        const ctx = canvas.getContext("2d");
        ctx.drawImage(img, 0, 0, 16, 16);
        const data = ctx.getImageData(0, 0, 16, 16).data;
        let r = 0, g = 0, b = 0, count = 0;
        for (let i = 0; i < data.length; i += 4) {
          const lum = (data[i] + data[i + 1] + data[i + 2]) / 3;
          if (lum > 35 && lum < 215) {
            r += data[i];
            g += data[i + 1];
            b += data[i + 2];
            count++;
          }
        }
        if (count > 0) {
          r = Math.round(r / count);
          g = Math.round(g / count);
          b = Math.round(b / count);
          document.documentElement.style.setProperty("--np-tint", "rgba(" + r + "," + g + "," + b + ",0.38)");
        }
      } catch (e) {
        // Fallback smoothly to warm champagne gold tint
      }
    };
    img.src = thumbUrl;
  }

  function switchTab(tabName) {
    uiState.activeTab = tabName;
    document.querySelectorAll(".tab-view").forEach(function (sec) {
      sec.classList.toggle("is-active", sec.id === "view-" + tabName);
    });
    document.querySelectorAll(".nav-btn").forEach(function (btn) {
      btn.classList.toggle("is-active", btn.dataset.tab === tabName);
    });
  }

  document.querySelectorAll(".nav-btn").forEach(function (btn) {
    btn.addEventListener("click", function () {
      switchTab(btn.dataset.tab);
    });
  });

  // Modal helpers
  const modalBackdrop = document.getElementById("modal-backdrop");
  const modalTitle = document.getElementById("modal-title");
  const modalBody = document.getElementById("modal-body");

  function openModal(title, builderFn) {
    modalTitle.textContent = title;
    modalBody.innerHTML = "";
    builderFn(modalBody);
    modalBackdrop.hidden = false;
  }

  function closeModal() {
    modalBackdrop.hidden = true;
  }

  document.getElementById("btn-modal-close").addEventListener("click", closeModal);
  modalBackdrop.addEventListener("click", function (e) {
    if (e.target === modalBackdrop) closeModal();
  });

  // Now Playing open/close + Android Back hook
  const npSheet = document.getElementById("now-playing-sheet");
  function setNowPlayingOpen(open) {
    uiState.nowPlayingOpen = open;
    npSheet.classList.toggle("is-open", open);
    npSheet.setAttribute("aria-hidden", open ? "false" : "true");
  }

  document.getElementById("mini-tap-area").addEventListener("click", function () {
    setNowPlayingOpen(true);
  });
  document.getElementById("btn-close-np").addEventListener("click", function () {
    setNowPlayingOpen(false);
  });
  document.getElementById("btn-np-eq").addEventListener("click", function () {
    setNowPlayingOpen(false);
    switchTab("settings");
  });

  window.__onAndroidBack = function () {
    if (!modalBackdrop.hidden) {
      closeModal();
      return true;
    }
    if (uiState.nowPlayingOpen) {
      setNowPlayingOpen(false);
      return true;
    }
    if (uiState.activeTab !== "library") {
      switchTab("library");
      return true;
    }
    return false;
  };

  // Render full state from Native
  window.__onNativeState = function (s) {
    uiState.native = s;

    if (s.toast) {
      showToast(s.toast);
    }

    const ver = s.ota ? s.ota.activeVersion : "2.1.1";
    document.getElementById("ui-version-badge").textContent = ver;
    document.getElementById("settings-version-pill").textContent = ver;
    document.getElementById("library-storage-meta").textContent = "Kho ẩn: " + formatBytes(s.cacheBytes);

    renderPlaylists(s);
    renderSyncBanner(s);
    renderTracks(s);
    renderQuality(s);
    renderDsp(s);
    renderOta(s);
    renderPlayer(s);
  };

  function renderPlaylists(s) {
    const rail = document.getElementById("playlist-rail");
    rail.innerHTML = "";
    const playlists = s.playlists || [];

    if (!playlists.length) {
      const emptyBtn = document.createElement("button");
      emptyBtn.type = "button";
      emptyBtn.className = "pl-card";
      emptyBtn.innerHTML = '<div class="pl-cover">♪</div><p class="pl-name">Chưa có playlist</p><p class="pl-sub">Bấm Thêm nhạc</p>';
      emptyBtn.addEventListener("click", function () { switchTab("add"); });
      rail.appendChild(emptyBtn);
      return;
    }

    playlists.forEach(function (pl) {
      const card = document.createElement("button");
      card.type = "button";
      card.className = "pl-card" + (pl.id === s.activePlaylistId ? " is-selected" : "");

      const cover = document.createElement("div");
      cover.className = "pl-cover";
      if (pl.thumbnail) {
        const img = document.createElement("img");
        img.src = pl.thumbnail;
        img.alt = "";
        cover.appendChild(img);
      } else {
        cover.textContent = "♪";
      }

      const tag = document.createElement("span");
      tag.className = "pl-offline-tag";
      tag.textContent = pl.cachedCount + "/" + pl.trackCount;
      cover.appendChild(tag);

      const title = document.createElement("p");
      title.className = "pl-name";
      title.textContent = pl.title;

      const sub = document.createElement("p");
      sub.className = "pl-sub";
      sub.textContent = pl.cachedCount === pl.trackCount ? "Sẵn sàng offline" : "Đang chờ lưu";

      card.appendChild(cover);
      card.appendChild(title);
      card.appendChild(sub);
      card.addEventListener("click", function () {
        if (bridge()) bridge().selectPlaylist(pl.id);
      });
      rail.appendChild(card);
    });
  }

  function renderSyncBanner(s) {
    const banner = document.getElementById("sync-banner");
    const activePl = (s.playlists || []).find(function (p) { return p.id === s.activePlaylistId; });
    const sync = s.sync || {};
    const hasPending = activePl && activePl.cachedCount < activePl.trackCount;

    if (!sync.isRunning && !sync.isPaused && !hasPending) {
      banner.hidden = true;
      return;
    }

    banner.hidden = false;
    const titleEl = document.getElementById("sync-title");
    const subEl = document.getElementById("sync-sub");
    const fillEl = document.getElementById("sync-progress-fill");
    const toggleBtn = document.getElementById("btn-sync-toggle");
    const retryBtn = document.getElementById("btn-sync-retry");

    if (sync.isRunning) {
      titleEl.textContent = "Đang lưu offline: " + (sync.currentTitle || "Đang xử lý...");
      subEl.textContent = sync.completedCount + "/" + sync.totalCount + " bài đã xong";
      const pct = sync.totalCount > 0 ? Math.round((sync.completedCount / sync.totalCount) * 100) : 8;
      fillEl.style.width = pct + "%";
      toggleBtn.textContent = "Tạm dừng";
      toggleBtn.hidden = false;
      retryBtn.hidden = true;
    } else if (sync.isPaused) {
      titleEl.textContent = "Đã tạm dừng đồng bộ";
      subEl.textContent = (activePl ? activePl.cachedCount + "/" + activePl.trackCount : "") + " bài sẵn sàng offline";
      toggleBtn.textContent = "Tiếp tục";
      toggleBtn.hidden = false;
      retryBtn.hidden = true;
    } else if (activePl) {
      titleEl.textContent = activePl.failedCount > 0
        ? "Có " + activePl.failedCount + " bài chưa lưu xong"
        : "Chưa lưu đủ offline (" + activePl.cachedCount + "/" + activePl.trackCount + ")";
      subEl.textContent = "Bấm đồng bộ để tải nốt các bài còn thiếu";
      fillEl.style.width = Math.round((activePl.cachedCount / Math.max(1, activePl.trackCount)) * 100) + "%";
      toggleBtn.hidden = true;
      retryBtn.hidden = false;
    }
  }

  function renderTracks(s) {
    const toolbar = document.getElementById("library-toolbar");
    const listEl = document.getElementById("track-list");
    listEl.innerHTML = "";

    const tracks = s.tracks || [];
    toolbar.hidden = !s.activePlaylistId;

    if (!s.activePlaylistId) {
      const empty = document.createElement("div");
      empty.className = "empty-box";
      empty.innerHTML = "<strong>Thư viện đang trống</strong><br/>Chuyển sang mục <b>Thêm nhạc</b> và dán link YouTube playlist để nghe offline.";
      listEl.appendChild(empty);
      return;
    }

    const q = uiState.searchQuery.trim().toLowerCase();
    const filtered = q
      ? tracks.filter(function (t) {
          return t.title.toLowerCase().includes(q) || t.artist.toLowerCase().includes(q);
        })
      : tracks;

    if (!filtered.length) {
      const none = document.createElement("div");
      none.className = "empty-box";
      none.textContent = "Không tìm thấy bài hát phù hợp.";
      listEl.appendChild(none);
      return;
    }

    filtered.forEach(function (tr) {
      const isPlaying = s.player && s.player.trackId === tr.id;
      const row = document.createElement("div");
      row.className = "track-row" + (isPlaying ? " is-playing" : "");

      const thumb = document.createElement("div");
      thumb.className = "tr-thumb";
      if (tr.thumbnail) {
        const img = document.createElement("img");
        img.src = tr.thumbnail;
        img.alt = "";
        img.loading = "lazy";
        thumb.appendChild(img);
      } else {
        thumb.textContent = "♪";
      }

      const info = document.createElement("div");
      info.className = "tr-info";
      const t = document.createElement("p");
      t.className = "tr-title";
      t.textContent = tr.title;
      const sub = document.createElement("p");
      sub.className = "tr-sub";
      sub.textContent = tr.artist + " · " + tr.durationText + (tr.bitrateKbps > 0 ? " · " + tr.codec.toUpperCase() + " " + tr.bitrateKbps + "k" : "");
      info.appendChild(t);
      info.appendChild(sub);

      const status = document.createElement("span");
      status.className = "tr-status";
      if (tr.cacheState === "CACHED") {
        status.classList.add("is-cached");
        status.textContent = "✓ Offline";
      } else if (tr.cacheState === "CACHING") {
        status.classList.add("is-caching");
        status.textContent = tr.cacheProgress + "%";
      } else if (tr.cacheState === "FAILED") {
        status.classList.add("is-failed");
        status.textContent = "Lỗi";
      } else {
        status.textContent = "Chờ";
      }

      const more = document.createElement("button");
      more.type = "button";
      more.className = "tr-more-btn";
      more.textContent = "⋮";
      more.setAttribute("aria-label", "Tùy chọn bài hát");
      more.addEventListener("click", function (e) {
        e.stopPropagation();
        openTrackMenu(tr);
      });

      row.appendChild(thumb);
      row.appendChild(info);
      row.appendChild(status);
      row.appendChild(more);

      row.addEventListener("click", function () {
        if (bridge()) bridge().playTrack(tr.id, tr.playlistId);
      });

      listEl.appendChild(row);
    });
  }

  function openTrackMenu(tr) {
    openModal(tr.title, function (body) {
      const addAction = function (label, cls, fn) {
        const b = document.createElement("button");
        b.type = "button";
        b.className = "modal-action" + (cls ? " " + cls : "");
        b.textContent = label;
        b.addEventListener("click", function () {
          closeModal();
          fn();
        });
        body.appendChild(b);
      };

      addAction("Phát ngay", "", function () {
        if (bridge()) bridge().playTrack(tr.id, tr.playlistId);
      });
      if (tr.cacheState === "CACHED") {
        addAction("Phát tiếp theo", "", function () {
          if (bridge()) bridge().playNextInQueue(tr.id);
        });
      }
      addAction("Tải lại cache bài này", "", function () {
        if (bridge()) bridge().recacheTrack(tr.id);
      });
      if (tr.cacheState === "CACHED") {
        addAction("Xóa file offline bài này khỏi máy", "is-danger", function () {
          if (bridge()) bridge().removeTrackCache(tr.id);
        });
      }
    });
  }

  function renderQuality(s) {
    document.querySelectorAll("[data-quality]").forEach(function (btn) {
      btn.classList.toggle("is-active", btn.dataset.quality === s.audioQuality);
    });
  }

  function renderDsp(s) {
    const dsp = s.dsp;
    if (!dsp) return;

    document.getElementById("dsp-enabled").checked = Boolean(dsp.enabled);
    document.getElementById("dsp-controls-wrap").classList.toggle("is-disabled", !dsp.enabled);
    document.getElementById("dsp-mode-note").innerHTML = dsp.enabled
      ? "Đang bật <strong>Studio DSP + Soft Limiter</strong> (tự động bù headroom chống rè khi tăng Bass/EQ)."
      : "Đang ở chế độ <strong>Pure Direct</strong> (32-bit Float nguyên bản — âm thanh trong, trung thực, không rè).";

    document.getElementById("bass-slider").value = dsp.bassStrength;
    document.getElementById("bass-val").textContent = Math.round(dsp.bassStrength / 8) + "%";
    document.getElementById("loudness-slider").value = dsp.loudnessGainMb;
    document.getElementById("loudness-val").textContent = "+" + (dsp.loudnessGainMb / 100).toFixed(1) + " dB";

    const presetRail = document.getElementById("eq-presets");
    presetRail.innerHTML = "";
    PRESETS.forEach(function (p) {
      const chip = document.createElement("button");
      chip.type = "button";
      chip.className = "preset-chip" + (p.id === dsp.presetId ? " is-active" : "");
      chip.textContent = p.label;
      chip.addEventListener("click", function () {
        if (bridge()) bridge().applyEqPreset(p.id);
      });
      presetRail.appendChild(chip);
    });

    const bandsEl = document.getElementById("eq-bands");
    bandsEl.innerHTML = "";
    (dsp.bands || []).forEach(function (b) {
      const row = document.createElement("div");
      row.className = "eq-row";

      const freq = document.createElement("span");
      freq.textContent = formatFreq(b.freqHz);

      const input = document.createElement("input");
      input.type = "range";
      input.min = b.minMb;
      input.max = b.maxMb;
      input.step = 100;
      input.value = b.levelMb;

      const dbLabel = document.createElement("strong");
      const db = (b.levelMb / 100).toFixed(1);
      dbLabel.textContent = (b.levelMb > 0 ? "+" : "") + db + " dB";

      input.addEventListener("input", function () {
        const val = Number(input.value);
        dbLabel.textContent = (val > 0 ? "+" : "") + (val / 100).toFixed(1) + " dB";
      });
      input.addEventListener("change", function () {
        if (bridge()) bridge().setEqBand(b.index, Number(input.value));
      });

      row.appendChild(freq);
      row.appendChild(input);
      row.appendChild(dbLabel);
      bandsEl.appendChild(row);
    });
  }

  function renderOta(s) {
    const ota = s.ota;
    if (!ota) return;
    const urlInput = document.getElementById("ota-url-input");
    if (document.activeElement !== urlInput && ota.manifestUrl) {
      urlInput.value = ota.manifestUrl;
    }
    document.getElementById("ota-status-text").textContent = ota.lastStatus || "";
    const checkBtn = document.getElementById("btn-ota-check");
    checkBtn.disabled = Boolean(ota.isChecking);
    checkBtn.textContent = ota.isChecking ? "Đang kiểm tra..." : "Kiểm tra cập nhật";
    document.getElementById("btn-ota-reset").hidden = !ota.isCustomBundleActive;

    const banner = document.getElementById("ota-banner");
    if (ota.availableVersion && ota.availableVersion !== ota.activeVersion) {
      banner.hidden = false;
      document.getElementById("ota-banner-title").textContent = "Có bản cập nhật " + ota.availableVersion;
      document.getElementById("ota-banner-notes").textContent = ota.availableNotes || "Cập nhật giao diện trực tiếp không cần cài APK";
    } else {
      banner.hidden = true;
    }
  }

  function renderPlayer(s) {
    const p = s.player;
    const mini = document.getElementById("mini-player");
    if (!p || !p.trackId) {
      mini.hidden = true;
      return;
    }
    mini.hidden = false;

    document.getElementById("mini-title").textContent = p.title;
    document.getElementById("mini-sub").textContent = (p.isOffline ? "Offline Ready" : "Streaming") + " · " + p.artist;

    const miniThumb = document.getElementById("mini-thumb");
    const miniFallback = document.getElementById("mini-art-fallback");
    const npThumb = document.getElementById("np-thumb");
    const npFallback = document.getElementById("np-art-fallback");

    if (p.thumbnail) {
      miniThumb.src = p.thumbnail;
      miniThumb.hidden = false;
      miniFallback.hidden = true;
      npThumb.src = p.thumbnail;
      npThumb.hidden = false;
      npFallback.hidden = true;
      applyDynamicBackdrop(p.thumbnail);
    } else {
      miniThumb.hidden = true;
      miniFallback.hidden = false;
      npThumb.hidden = true;
      npFallback.hidden = false;
    }

    document.getElementById("mini-ic-play").hidden = Boolean(p.isPlaying);
    document.getElementById("mini-ic-pause").hidden = !p.isPlaying;
    document.getElementById("np-ic-play").hidden = Boolean(p.isPlaying);
    document.getElementById("np-ic-pause").hidden = !p.isPlaying;

    document.getElementById("np-title").textContent = p.title;
    document.getElementById("np-artist").textContent = p.artist;
    document.getElementById("np-codec-pill").textContent = p.codecLabel || (p.isOffline ? "109 HZ · OFFLINE" : "STREAM");

    const pct = p.durationMs > 0 ? Math.min(100, (p.positionMs / p.durationMs) * 100) : 0;
    document.getElementById("mini-progress-line").style.width = pct.toFixed(1) + "%";

    if (!uiState.isSeeking) {
      document.getElementById("np-seek").value = Math.round(pct * 10);
      document.getElementById("np-time-cur").textContent = formatDuration(p.positionMs / 1000);
    }
    document.getElementById("np-time-dur").textContent = formatDuration(p.durationMs / 1000);

    document.getElementById("np-shuffle-btn").classList.toggle("is-active", Boolean(p.smartShuffle));
    const repBtn = document.getElementById("np-repeat-btn");
    repBtn.classList.toggle("is-active", p.repeatMode !== 0);
    document.getElementById("np-repeat-one").hidden = p.repeatMode !== 1;

    document.getElementById("btn-speed-cycle").textContent = "Tốc độ: " + Number(p.speed || 1).toFixed(2).replace(/\.00$/, ".0") + "x";

    const sleepBtn = document.getElementById("btn-sleep-timer");
    if (p.sleepMode === "END_OF_TRACK") {
      sleepBtn.textContent = "Hẹn giờ: Hết bài";
    } else if (p.sleepMode !== "OFF" && p.sleepRemainingSec > 0) {
      sleepBtn.textContent = "Hẹn giờ: " + formatDuration(p.sleepRemainingSec);
    } else {
      sleepBtn.textContent = "Hẹn giờ: Tắt";
    }
  }

  // Event Listeners
  document.getElementById("track-search").addEventListener("input", function (e) {
    uiState.searchQuery = e.target.value;
    if (uiState.native) renderTracks(uiState.native);
  });

  document.getElementById("btn-play-all").addEventListener("click", function () {
    const s = uiState.native;
    if (bridge() && s && s.activePlaylistId) bridge().playAll(s.activePlaylistId, false);
  });

  document.getElementById("btn-play-smart").addEventListener("click", function () {
    const s = uiState.native;
    if (bridge() && s && s.activePlaylistId) bridge().playAll(s.activePlaylistId, true);
  });

  document.getElementById("btn-delete-playlist").addEventListener("click", function () {
    const s = uiState.native;
    if (!s || !s.activePlaylistId) return;
    openModal("Xóa danh sách phát?", function (body) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "modal-action is-danger";
      btn.textContent = "Xóa vĩnh viễn và giải phóng dung lượng máy";
      btn.addEventListener("click", function () {
        closeModal();
        if (bridge()) bridge().deletePlaylist(s.activePlaylistId);
      });
      body.appendChild(btn);
    });
  });

  document.getElementById("btn-sync-toggle").addEventListener("click", function () {
    const s = uiState.native;
    if (!bridge() || !s) return;
    if (s.sync && s.sync.isRunning) bridge().pauseSync();
    else bridge().resumeSync(s.activePlaylistId || "");
  });

  document.getElementById("btn-sync-retry").addEventListener("click", function () {
    const s = uiState.native;
    if (bridge() && s && s.activePlaylistId) bridge().syncPlaylist(s.activePlaylistId);
  });

  document.getElementById("btn-paste-url").addEventListener("click", async function () {
    try {
      const txt = await navigator.clipboard.readText();
      if (txt) document.getElementById("url-input").value = txt;
    } catch (e) {
      showToast("Nhấn giữ ô nhập để dán link YouTube.");
    }
  });

  document.getElementById("btn-import-link").addEventListener("click", function () {
    const val = document.getElementById("url-input").value.trim();
    if (!val) {
      showToast("Vui lòng dán đường link YouTube trước.");
      return;
    }
    if (bridge()) {
      bridge().importLink(val);
      document.getElementById("url-input").value = "";
      switchTab("library");
    }
  });

  document.querySelectorAll("[data-quality]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      if (bridge()) bridge().setAudioQuality(btn.dataset.quality);
    });
  });

  document.getElementById("dsp-enabled").addEventListener("change", function (e) {
    if (bridge()) bridge().setDspEnabled(e.target.checked);
  });

  document.getElementById("bass-slider").addEventListener("input", function (e) {
    document.getElementById("bass-val").textContent = Math.round(e.target.value / 8) + "%";
  });
  document.getElementById("bass-slider").addEventListener("change", function (e) {
    if (bridge()) bridge().setBassBoost(Number(e.target.value));
  });

  document.getElementById("loudness-slider").addEventListener("input", function (e) {
    document.getElementById("loudness-val").textContent = "+" + (e.target.value / 100).toFixed(1) + " dB";
  });
  document.getElementById("loudness-slider").addEventListener("change", function (e) {
    if (bridge()) bridge().setLoudnessGain(Number(e.target.value));
  });

  document.getElementById("btn-ota-check").addEventListener("click", function () {
    if (bridge()) {
      bridge().checkAndApplyOta();
    }
  });

  document.getElementById("btn-ota-banner-apply").addEventListener("click", function () {
    if (bridge()) {
      bridge().checkAndApplyOta();
    }
  });

  document.getElementById("btn-ota-save-url").addEventListener("click", function () {
    const url = document.getElementById("ota-url-input").value.trim();
    if (!url) {
      showToast("Vui lòng nhập đường dẫn GitHub Pages.");
      return;
    }
    if (bridge()) {
      bridge().setOtaUrl(url);
      bridge().checkAndApplyOta();
    }
  });

  document.getElementById("btn-ota-reset").addEventListener("click", function () {
    if (bridge()) bridge().resetUiToBundled();
  });

  // Mini & Now Playing transport (stopPropagation prevents accidental sheet open)
  document.getElementById("mini-play-btn").addEventListener("click", function (e) {
    e.stopPropagation();
    if (bridge()) bridge().togglePlayPause();
  });
  document.getElementById("mini-next-btn").addEventListener("click", function (e) {
    e.stopPropagation();
    if (bridge()) bridge().skipNext();
  });
  document.getElementById("np-play-btn").addEventListener("click", function () {
    if (bridge()) bridge().togglePlayPause();
  });
  document.getElementById("np-prev-btn").addEventListener("click", function () {
    if (bridge()) bridge().skipPrevious();
  });
  document.getElementById("np-next-btn").addEventListener("click", function () {
    if (bridge()) bridge().skipNext();
  });
  document.getElementById("np-shuffle-btn").addEventListener("click", function () {
    if (bridge()) bridge().toggleSmartShuffle();
  });
  document.getElementById("np-repeat-btn").addEventListener("click", function () {
    if (bridge()) bridge().cycleRepeatMode();
  });

  const seekEl = document.getElementById("np-seek");
  seekEl.addEventListener("input", function () {
    uiState.isSeeking = true;
    const dur = uiState.native && uiState.native.player ? uiState.native.player.durationMs : 0;
    const pos = (Number(seekEl.value) / 1000) * dur;
    document.getElementById("np-time-cur").textContent = formatDuration(pos / 1000);
  });
  seekEl.addEventListener("change", function () {
    uiState.isSeeking = false;
    const dur = uiState.native && uiState.native.player ? uiState.native.player.durationMs : 0;
    if (bridge() && dur > 0) {
      bridge().seekTo(Math.round((Number(seekEl.value) / 1000) * dur));
    }
  });

  document.getElementById("btn-speed-cycle").addEventListener("click", function () {
    const cur = uiState.native && uiState.native.player ? Number(uiState.native.player.speed || 1) : 1;
    const idx = SPEEDS.findIndex(function (v) { return Math.abs(v - cur) < 0.05; });
    const next = SPEEDS[(idx + 1) % SPEEDS.length];
    if (bridge()) bridge().setPlaybackSpeed(next);
  });

  document.getElementById("btn-sleep-timer").addEventListener("click", function () {
    openModal("Hẹn giờ tắt nhạc", function (body) {
      [
        { mode: "OFF", label: "Tắt hẹn giờ" },
        { mode: "15M", label: "Sau 15 phút" },
        { mode: "30M", label: "Sau 30 phút" },
        { mode: "60M", label: "Sau 60 phút" },
        { mode: "END_OF_TRACK", label: "Khi hết bài hiện tại" }
      ].forEach(function (opt) {
        const b = document.createElement("button");
        b.type = "button";
        b.className = "modal-action";
        b.textContent = opt.label;
        b.addEventListener("click", function () {
          closeModal();
          if (bridge()) bridge().setSleepTimer(opt.mode);
        });
        body.appendChild(b);
      });
    });
  });

  // Boot: request native state or render luxury preview state in browser
  if (bridge()) {
    bridge().requestState();
  } else {
    window.__onNativeState({
      activePlaylistId: "PLG5bpInXG8Sc",
      isImporting: false,
      toast: null,
      audioQuality: "BEST_ORIGINAL",
      cacheBytes: 112400000,
      playlists: [
        {
          id: "PLG5bpInXG8Sc",
          title: '"HVL" - MCK',
          uploader: "YouTube",
          trackCount: 30,
          cachedCount: 30,
          failedCount: 0,
          thumbnail: null
        }
      ],
      tracks: [
        {
          id: "t1",
          playlistId: "PLG5bpInXG8Sc",
          videoId: "X_mlfWmepCA",
          title: "Elegie",
          artist: "MCK",
          durationText: "3:24",
          thumbnail: null,
          codec: "opus",
          bitrateKbps: 160,
          cacheProgress: 100,
          cacheState: "CACHED"
        },
        {
          id: "t2",
          playlistId: "PLG5bpInXG8Sc",
          videoId: "demo2",
          title: "Chìm Sâu",
          artist: "MCK ft. Trung Trần",
          durationText: "2:36",
          thumbnail: null,
          codec: "opus",
          bitrateKbps: 158,
          cacheProgress: 100,
          cacheState: "CACHED"
        }
      ],
      sync: { isRunning: false, isPaused: false, completedCount: 30, totalCount: 30, currentTitle: "" },
      player: {
        trackId: "t1",
        playlistId: "PLG5bpInXG8Sc",
        title: "Elegie",
        artist: "MCK",
        thumbnail: null,
        codecLabel: "OPUS · 160 KBPS · PURE",
        isOffline: true,
        isPlaying: true,
        positionMs: 74000,
        durationMs: 204000,
        smartShuffle: true,
        repeatMode: 2,
        speed: 1.0,
        sleepMode: "OFF",
        sleepRemainingSec: 0
      },
      dsp: {
        enabled: false,
        presetId: "flat",
        bassStrength: 0,
        loudnessGainMb: 0,
        bands: [
          { index: 0, freqHz: 60, levelMb: 0, minMb: -1200, maxMb: 1200 },
          { index: 1, freqHz: 230, levelMb: 0, minMb: -1200, maxMb: 1200 },
          { index: 2, freqHz: 910, levelMb: 0, minMb: -1200, maxMb: 1200 },
          { index: 3, freqHz: 3600, levelMb: 0, minMb: -1200, maxMb: 1200 },
          { index: 4, freqHz: 14000, levelMb: 0, minMb: -1200, maxMb: 1200 }
        ]
      },
      ota: {
        manifestUrl: "https://congdjnhh.github.io/109-hz/manifest.json",
        activeVersion: "2.1.1",
        availableVersion: null,
        availableNotes: "",
        isCustomBundleActive: false,
        isChecking: false,
        lastStatus: "Đang dùng giao diện gốc 2.1.1"
      }
    });
  }
})();
