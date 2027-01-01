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

  const THEMES = (window.AppThemes && window.AppThemes.THEMES) || [];
  const i18nT = function (key, vars) {
    return window.AppI18n ? window.AppI18n.t(key, vars) : key;
  };

  function hexToRgba(hex, alpha) {
    const clean = hex.replace("#", "");
    const num = parseInt(clean.length === 3 ? clean.replace(/(.)/g, "$1$1") : clean, 16);
    const r = (num >> 16) & 255;
    const g = (num >> 8) & 255;
    const b = num & 255;
    return "rgba(" + r + "," + g + "," + b + "," + alpha + ")";
  }

  function applyTheme(themeId, persist) {
    const t = window.AppThemes ? window.AppThemes.findTheme(themeId) : (THEMES[0] || {});
    uiState.activeThemeId = t.id;
    const root = document.documentElement.style;
    root.setProperty("--bg", t.bg);
    root.setProperty("--surface", t.surface);
    root.setProperty("--surface-2", t.surface2);
    root.setProperty("--glass-bg", hexToRgba(t.surface, 0.9));
    root.setProperty("--nav-bg", hexToRgba(t.bg, 0.94));
    root.setProperty("--chip-bg", t.light ? "rgba(17,17,22,0.07)" : "rgba(255,255,255,0.07)");
    root.setProperty("--art-bg", "linear-gradient(145deg, " + t.surface + ", " + t.surface2 + ")");
    root.setProperty("--line", t.light ? "rgba(17,17,22,0.10)" : "rgba(255,255,255,0.09)");
    root.setProperty("--line-gold", hexToRgba(t.accent, 0.42));
    root.setProperty("--text", t.text);
    root.setProperty("--text-2", t.text2);
    root.setProperty("--text-3", t.text3);
    root.setProperty("--gold", t.accent);
    root.setProperty("--gold-deep", t.accentDeep);
    root.setProperty("--gold-soft", hexToRgba(t.accent, t.light ? 0.12 : 0.16));
    root.setProperty("--btn-fg", t.btnFg);
    root.setProperty("--np-tint", hexToRgba(t.accent, 0.28));

    const badge = document.getElementById("active-theme-badge");
    if (badge) badge.textContent = t.name;

    if (persist) {
      try { localStorage.setItem("109hz_theme", t.id); } catch (e) {}
    }
    if (bridge() && typeof bridge().setSystemTheme === "function") {
      bridge().setSystemTheme(t.bg, Boolean(t.light));
    }
    renderThemeRail();
  }

  function createThemeSwatch(t) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "theme-swatch" + (uiState.activeThemeId === t.id ? " is-active" : "");
    btn.innerHTML =
      '<div class="theme-dots">' +
      '<i style="background:' + t.bg + '"></i>' +
      '<i style="background:' + t.surface2 + '"></i>' +
      '<i style="background:' + t.accent + '"></i>' +
      "</div><strong></strong><span></span>";
    btn.querySelector("strong").textContent = t.name;
    btn.querySelector("span").textContent = t.source;
    btn.addEventListener("click", function () {
      triggerHaptic("confirm");
      applyTheme(t.id, true);
      if (!modalBackdrop.hidden && uiState.themeModalOpen) {
        renderThemeGrid(modalBody);
      }
      showToast(i18nT("theme_changed", { name: t.name }));
    });
    return btn;
  }

  function renderThemeRail() {
    const rail = document.getElementById("settings-theme-rail");
    if (!rail) return;
    rail.innerHTML = "";
    THEMES.forEach(function (t) {
      rail.appendChild(createThemeSwatch(t));
    });
  }

  function renderThemeGrid(container) {
    container.innerHTML = "";
    const grid = document.createElement("div");
    grid.className = "theme-grid";
    THEMES.forEach(function (t) {
      grid.appendChild(createThemeSwatch(t));
    });
    container.appendChild(grid);
  }

  const uiState = {
    activeTab: "home",
    prevTab: "home",
    libraryFilter: "all",
    activeThemeId: "obsidian-gold",
    nowPlayingOpen: false,
    queueModalOpen: false,
    themeModalOpen: false,
    brandModalOpen: false,
    multiSelectMode: false,
    selectedTrackIds: new Set(),
    optimisticLauncherPreset: null,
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

  function getSafeImageUrl(rawUrl) {
    if (!rawUrl) return null;
    let url;
    try { url = new URL(String(rawUrl), window.location.href); } catch (e) { return null; }
    return ["https:", "appassets:"].includes(url.protocol) ? url.href : null;
  }

  function setSafeImage(container, rawUrl, className) {
    if (!container || !rawUrl) return false;
    let url;
    try {
      url = new URL(String(rawUrl), window.location.href);
    } catch (e) {
      return false;
    }
    if (!(["https:", "appassets:"].includes(url.protocol))) return false;
    const img = document.createElement("img");
    img.src = url.href;
    img.alt = "";
    img.loading = "lazy";
    if (className) img.className = className;
    container.appendChild(img);
    return true;
  }

  function triggerHaptic(kind) {
    if (bridge() && typeof bridge().haptic === "function") {
      bridge().haptic(kind || "tick");
    }
  }

  function musicNoteSvg(size) {
    return '<svg viewBox="0 0 24 24" width="' + size + '" height="' + size + '" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>';
  }

  function heartSvg(filled) {
    return '<svg viewBox="0 0 24 24" width="18" height="18" fill="' + (filled ? "currentColor" : "none") + '" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/></svg>';
  }

  function moreDotsSvg() {
    return '<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor" aria-hidden="true"><circle cx="12" cy="5" r="1.7"/><circle cx="12" cy="12" r="1.7"/><circle cx="12" cy="19" r="1.7"/></svg>';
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

  let toastHideTimer = null;
  function showToast(msg) {
    const el = document.getElementById("toast");
    if (uiState.activeToastText === msg && !el.hidden) return;
    uiState.activeToastText = msg;
    el.textContent = msg;
    clearTimeout(toastHideTimer);
    clearTimeout(uiState.toastTimer);
    el.hidden = false;
    requestAnimationFrame(function () {
      el.classList.add("is-visible");
    });
    uiState.toastTimer = setTimeout(function () {
      el.classList.remove("is-visible");
      uiState.activeToastText = null;
      toastHideTimer = setTimeout(function () {
        el.hidden = true;
      }, 210);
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
    const safeUrl = getSafeImageUrl(thumbUrl);
    if (!safeUrl) return;
    img.src = safeUrl;
  }

  function syncLayoutOffsets() {
    const nav = document.getElementById("bottom-nav");
    if (nav) {
      const h = nav.offsetHeight;
      if (h > 0) {
        document.documentElement.style.setProperty("--nav-h", h + "px");
      }
    }
  }
  window.addEventListener("resize", syncLayoutOffsets);

  function switchTab(tabName) {
    if (uiState.activeTab === "library" && tabName !== "library" && uiState.multiSelectMode) {
      exitMultiSelectMode(false);
    }
    if (tabName !== "settings" && uiState.activeTab !== "settings") {
      uiState.prevTab = uiState.activeTab;
    } else if (tabName === "settings" && uiState.activeTab !== "settings") {
      uiState.prevTab = uiState.activeTab;
    }
    uiState.activeTab = tabName;
    document.querySelectorAll(".tab-view").forEach(function (sec) {
      sec.classList.toggle("is-active", sec.id === "view-" + tabName);
    });
    document.querySelectorAll(".nav-btn").forEach(function (btn) {
      btn.classList.toggle("is-active", btn.dataset.tab === tabName);
    });
    const gearBtn = document.getElementById("btn-open-settings");
    if (gearBtn) gearBtn.classList.toggle("is-active", tabName === "settings");
    updateBulkActionBar(virtualTracksRef);
    syncLayoutOffsets();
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
  let modalCloseTimer = null;

  function openModal(title, builderFn, opts) {
    clearTimeout(modalCloseTimer);
    modalCloseTimer = null;
    uiState.queueModalOpen = Boolean(opts && opts.isQueue);
    uiState.themeModalOpen = Boolean(opts && opts.isThemes);
    uiState.brandModalOpen = Boolean(opts && opts.isBrand);
    modalTitle.textContent = title;
    modalBody.innerHTML = "";
    builderFn(modalBody);
    modalBackdrop.hidden = false;
    // Trigger CSS transition from translated/faded state
    void modalBackdrop.offsetHeight;
    modalBackdrop.classList.add("is-open");
  }

  function closeModal() {
    uiState.queueModalOpen = false;
    uiState.themeModalOpen = false;
    uiState.brandModalOpen = false;
    modalBackdrop.classList.remove("is-open");
    clearTimeout(modalCloseTimer);
    modalCloseTimer = setTimeout(function () {
      modalBackdrop.hidden = true;
    }, 220);
  }

  let suppressNextModalClick = false;
  window.addEventListener("pointerdown", function () {
    suppressNextModalClick = false;
  }, true);

  document.getElementById("btn-modal-close").addEventListener("click", closeModal);
  modalBackdrop.addEventListener("click", function (e) {
    if (suppressNextModalClick) {
      suppressNextModalClick = false;
      e.preventDefault();
      e.stopPropagation();
      return;
    }
    if (e.target === modalBackdrop) closeModal();
  }, true);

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
    if (uiState.multiSelectMode) {
      exitMultiSelectMode(true);
      return true;
    }
    if (uiState.nowPlayingOpen) {
      setNowPlayingOpen(false);
      return true;
    }
    if (uiState.activeTab !== "home") {
      switchTab("home");
      return true;
    }
    return false;
  };

  // Split state channels:
  // - window.__onPlayback(playerPatch): lightweight high-frequency playback ticks
  // - window.__onLibrary(libraryState): library / metadata updates only when data changes
  // - window.__onNativeState(fullState): backwards-compatible combined entry point
  let lastTrackListKey = "";
  let virtualTracksRef = [];
  let virtualRenderRaf = 0;

  function syncPlayingTrackHighlight(activeTrackId) {
    const listEl = document.getElementById("track-list");
    if (!listEl) return;
    listEl.querySelectorAll(".track-row").forEach(function (row) {
      row.classList.toggle("is-playing", Boolean(activeTrackId) && row.dataset.trackId === activeTrackId);
    });
  }

  window.__onPlayback = function (playerPatch) {
    if (!playerPatch) return;
    if (!uiState.native) {
      uiState.native = { player: playerPatch };
    } else {
      const prevTrackId = uiState.native.player ? uiState.native.player.trackId : null;
      uiState.native.player = playerPatch;
      if (prevTrackId !== playerPatch.trackId) {
        syncPlayingTrackHighlight(playerPatch.trackId);
      }
    }
    renderPlayer(uiState.native);
    renderCrossfade(uiState.native);
  };

  function renderLibraryAndMetadata(s) {
    uiState.native = s;
    if (s && s.launcherPreset) {
      uiState.optimisticLauncherPreset = s.launcherPreset;
    }
    document.getElementById("android-local-library-card").hidden =
      !bridge() || typeof bridge().pickLocalAudio !== "function";
    document.getElementById("android-library-backup-card").hidden =
      !bridge() || typeof bridge().exportLibraryBackup !== "function" || typeof bridge().restoreLibraryBackup !== "function";

    if (s.toast) {
      showToast(s.toast);
    }

    const ver = (s.ota && s.ota.activeVersion) ? s.ota.activeVersion : "3.5.5";
    document.getElementById("ui-version-badge").textContent = ver;
    document.getElementById("settings-version-pill").textContent = ver;
    document.getElementById("library-storage-meta").textContent = i18nT("storage_prefix", { size: formatBytes(s.cacheBytes) });

    renderHome(s);
    renderPlaylists(s);
    renderSyncBanner(s);
    renderOfflineLibraryHeader(s);
    renderTracks(s);
    renderOnlineSearch(s);
    renderQuality(s);
    renderDsp(s);
    renderWrapped(s);
    renderCrossfade(s);
    renderOta(s);
    renderPendingImportPicker(s);
    if (uiState.queueModalOpen && !modalBackdrop.hidden) {
      renderQueueBody(modalBody, s);
    }
    syncLayoutOffsets();
  }

  let activePendingImportKey = "";

  function renderPendingImportPicker(s) {
    const pending = s && s.pendingImport;
    if (!pending || !Array.isArray(pending.tracks) || !pending.tracks.length) {
      activePendingImportKey = "";
      return;
    }
    const key = String(pending.playlistId || pending.sourceUrl || pending.title || "") + "|" + pending.tracks.length;
    if (key === activePendingImportKey && !modalBackdrop.hidden) return;
    activePendingImportKey = key;

    const selected = new Set(pending.tracks.map(function (t) { return t.videoId; }));

    openModal("Chọn bài muốn tải · " + (pending.title || "Playlist"), function (body) {
      const wrap = document.createElement("div");
      wrap.className = "import-picker";
      wrap.id = "pending-import-picker";

      const topBar = document.createElement("div");
      topBar.className = "import-picker-bar";

      const selectAllBtn = document.createElement("button");
      selectAllBtn.type = "button";
      selectAllBtn.className = "import-select-all-btn";
      selectAllBtn.id = "btn-import-select-all";

      const countSpan = document.createElement("span");
      countSpan.className = "import-picker-count";
      countSpan.id = "import-picker-count";

      topBar.appendChild(selectAllBtn);
      topBar.appendChild(countSpan);

      const listEl = document.createElement("div");
      listEl.className = "import-picker-list";

      const actionsRow = document.createElement("div");
      actionsRow.className = "import-picker-actions";

      const cancelBtn = document.createElement("button");
      cancelBtn.type = "button";
      cancelBtn.className = "btn-ghost";
      cancelBtn.id = "btn-import-cancel";
      cancelBtn.textContent = "Hủy";
      cancelBtn.addEventListener("click", function () {
        activePendingImportKey = "";
        closeModal();
        if (bridge() && typeof bridge().cancelPendingImport === "function") {
          bridge().cancelPendingImport();
        }
      });

      const confirmBtn = document.createElement("button");
      confirmBtn.type = "button";
      confirmBtn.className = "btn-gold";
      confirmBtn.id = "btn-import-confirm";
      confirmBtn.addEventListener("click", function () {
        if (!selected.size) {
          showToast("Vui lòng chọn ít nhất 1 bài hát.");
          return;
        }
        const ids = pending.tracks
          .filter(function (t) { return selected.has(t.videoId); })
          .map(function (t) { return t.videoId; });
        activePendingImportKey = "";
        closeModal();
        triggerHaptic("confirm");
        if (bridge() && typeof bridge().confirmImportSelectedTracks === "function") {
          bridge().confirmImportSelectedTracks(JSON.stringify(ids));
        }
      });

      actionsRow.appendChild(cancelBtn);
      actionsRow.appendChild(confirmBtn);

      function syncPickerUi() {
        const allChecked = selected.size === pending.tracks.length;
        selectAllBtn.innerHTML =
          '<span class="import-chk' + (allChecked ? " is-checked" : "") + '">' + (allChecked ? "✓" : "") + "</span>" +
          "<span>" + (allChecked ? "Bỏ chọn tất cả" : "Chọn tất cả") + "</span>";
        countSpan.textContent = selected.size + "/" + pending.tracks.length + " bài";
        confirmBtn.textContent = "Tải " + selected.size + " bài đã chọn";
        confirmBtn.disabled = selected.size === 0;
        listEl.querySelectorAll(".import-picker-row").forEach(function (row) {
          const isSel = selected.has(row.dataset.videoId);
          row.classList.toggle("is-selected", isSel);
          const chk = row.querySelector(".import-chk");
          if (chk) {
            chk.classList.toggle("is-checked", isSel);
            chk.textContent = isSel ? "✓" : "";
          }
        });
      }

      selectAllBtn.addEventListener("click", function () {
        triggerHaptic("tick");
        if (selected.size === pending.tracks.length) {
          selected.clear();
        } else {
          pending.tracks.forEach(function (t) { selected.add(t.videoId); });
        }
        syncPickerUi();
      });

      pending.tracks.forEach(function (tr) {
        const row = document.createElement("button");
        row.type = "button";
        row.className = "import-picker-row";
        row.dataset.videoId = tr.videoId;

        const chk = document.createElement("span");
        chk.className = "import-chk";

        const meta = document.createElement("div");
        meta.className = "import-picker-meta";
        const titleEl = document.createElement("div");
        titleEl.className = "import-picker-title";
        titleEl.textContent = tr.title || "Không rõ tên bài";
        const subEl = document.createElement("div");
        subEl.className = "import-picker-sub";
        subEl.textContent = (tr.artist || "YouTube") + (tr.durationText ? " · " + tr.durationText : "") + (tr.isCached ? " · Đã có offline" : "");
        meta.appendChild(titleEl);
        meta.appendChild(subEl);

        row.appendChild(chk);
        row.appendChild(meta);
        row.addEventListener("click", function () {
          if (Date.now() - lastDragEndedAt < 350) return;
          triggerHaptic("tick");
          if (selected.has(tr.videoId)) selected.delete(tr.videoId);
          else selected.add(tr.videoId);
          syncPickerUi();
        });
        attachLongPressMenu(row, function () {
          if (bridge() && typeof bridge().addOnlineTrackToQueue === "function") {
            bridge().addOnlineTrackToQueue(
              tr.videoId,
              tr.title || "Không rõ tên bài",
              tr.artist || "YouTube",
              Number(tr.durationSec || 0),
              tr.thumbnail || ""
            );
          } else {
            showToast("Cập nhật phiên bản App mới nhất để thêm bài vào hàng đợi.");
          }
        });
        listEl.appendChild(row);
      });

      const onlinePlayBtn = document.createElement("button");
      onlinePlayBtn.type = "button";
      onlinePlayBtn.className = "btn-surface btn-full";
      onlinePlayBtn.id = "btn-import-play-online";
      onlinePlayBtn.textContent = "▶ Nghe Online cả danh sách (không tải)";
      onlinePlayBtn.addEventListener("click", function () {
        activePendingImportKey = "";
        closeModal();
        triggerHaptic("confirm");
        if (bridge() && typeof bridge().playPendingPlaylistOnline === "function") {
          bridge().playPendingPlaylistOnline("");
        } else {
          showToast("Cập nhật bản App mới nhất để nghe online cả playlist.");
        }
      });

      wrap.appendChild(onlinePlayBtn);
      wrap.appendChild(topBar);
      wrap.appendChild(listEl);
      wrap.appendChild(actionsRow);
      body.appendChild(wrap);
      syncPickerUi();
    });
  }

  window.__onLibrary = function (libState) {
    const merged = Object.assign({}, libState);
    if (!merged.player && uiState.native && uiState.native.player) {
      merged.player = uiState.native.player;
    }
    renderLibraryAndMetadata(merged);
    if (merged.player) {
      renderPlayer(merged);
    }
  };

  window.__onNativeState = function (s) {
    renderLibraryAndMetadata(s);
    renderPlayer(s);
  };

  function getGreetingByHour() {
    const h = new Date().getHours();
    if (h < 12) return i18nT("greeting_morning");
    if (h < 18) return i18nT("greeting_afternoon");
    return i18nT("greeting_evening");
  }

  function renderHome(s) {
    const greetEl = document.getElementById("home-greeting");
    if (greetEl) greetEl.textContent = getGreetingByHour();

    const playlists = s.playlists || [];
    const cachedCount = Number((s.stats && s.stats.cachedCount) || playlists.reduce(function (sum, pl) {
      return sum + Number(pl.cachedCount || 0);
    }, 0));
    const setMetric = function (id, value) {
      const el = document.getElementById(id);
      if (el) el.textContent = value;
    };
    setMetric("offline-track-count", cachedCount.toLocaleString("vi-VN"));
    setMetric("offline-playlist-count", playlists.length.toLocaleString("vi-VN"));
    setMetric("offline-cache-size", formatBytes(Number(s.cacheBytes || 0)));

    const featureArt = document.getElementById("home-feature-art");
    if (featureArt) {
      featureArt.querySelectorAll("img").forEach(function (img) { img.remove(); });
      const featureTrack = (s.history || [])[0] || (s.favorites || [])[0] || null;
      const featurePlaylist = playlists[0] || null;
      const featureThumb = (featureTrack && featureTrack.thumbnail) || (featurePlaylist && featurePlaylist.thumbnail);
      if (featureThumb) setSafeImage(featureArt, featureThumb, "offline-feature-cover");
    }

    const quickGrid = document.getElementById("home-quick-grid");
    if (quickGrid) {
      quickGrid.innerHTML = "";
      const tiles = [];
      if ((s.favorites || []).length > 0) {
        tiles.push({
          title: "Bài hát Yêu thích (" + s.favorites.length + ")",
          thumb: s.favorites[0].thumbnail,
          glyph: "♥",
          onClick: function () {
            if (bridge()) bridge().playCollection("favorites", null, false);
          }
        });
      }
      playlists.slice(0, 6 - tiles.length).forEach(function (pl) {
        tiles.push({
          title: pl.title,
          thumb: pl.thumbnail,
          glyph: "♪",
          onClick: function () {
            if (bridge()) bridge().selectPlaylist(pl.id);
            switchTab("library");
          }
        });
      });

      if (!tiles.length) {
        quickGrid.innerHTML = '<div class="empty-box" style="grid-column:1/-1">Chưa có nhạc trong thư viện. Vào tab <strong>Tìm kiếm</strong> để tìm bài hát hoặc dán link YouTube!</div>';
      } else {
        tiles.forEach(function (t) {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "quick-tile";
          const art = document.createElement("div");
          art.className = "quick-tile-art";
          if (t.thumb) {
            if (!setSafeImage(art, t.thumb)) art.textContent = t.glyph;
          } else {
            art.textContent = t.glyph;
          }
          const lbl = document.createElement("span");
          lbl.className = "quick-tile-title";
          lbl.textContent = t.title;
          btn.appendChild(art);
          btn.appendChild(lbl);
          btn.addEventListener("click", function () {
            triggerHaptic("tick");
            t.onClick();
          });
          quickGrid.appendChild(btn);
        });
      }
    }

    // Recently played rail
    const recentSec = document.getElementById("home-recent-section");
    const recentRail = document.getElementById("home-recent-rail");
    const history = s.history || [];
    if (recentSec && recentRail) {
      recentSec.hidden = history.length === 0;
      recentRail.innerHTML = "";
      history.slice(0, 10).forEach(function (tr) {
        const card = document.createElement("button");
        card.type = "button";
        card.className = "media-card";
        const cover = document.createElement("div");
        cover.className = "media-card-cover";
        if (!setSafeImage(cover, tr.thumbnail)) cover.textContent = "109";
        card.appendChild(cover);
        const h = document.createElement("strong");
        h.textContent = tr.title;
        const sub = document.createElement("span");
        sub.textContent = tr.artist;
        card.appendChild(h);
        card.appendChild(sub);
        card.addEventListener("click", function () {
          if (Date.now() - lastDragEndedAt < 350) return;
          triggerHaptic("tick");
          if (bridge()) bridge().playCollection("history", tr.id, false);
        });
        attachLongPressMenu(card, function () {
          openTrackMenu(tr);
        });
        recentRail.appendChild(card);
      });
    }

    // Daily Mix rail
    const mixRail = document.getElementById("home-mix-rail");
    if (mixRail) {
      mixRail.innerHTML = "";
      const playlists = s.playlists || [];
      const mixes = [];
      if (playlists.length > 0) {
        mixes.push({
          title: "Daily Mix 109 Hz",
          sub: "Smart Shuffle chống lặp ca sĩ",
          thumb: playlists[0].thumbnail,
          onClick: function () {
            if (bridge()) bridge().playAll(playlists[0].id, true);
          }
        });
      }
      if ((s.favorites || []).length > 0) {
        mixes.push({
          title: "Yêu thích Mix",
          sub: s.favorites.length + " bài bạn thả tim",
          thumb: s.favorites[0].thumbnail,
          onClick: function () {
            if (bridge()) bridge().playCollection("favorites", null, true);
          }
        });
      }
      if (history.length > 0) {
        mixes.push({
          title: "Nghe lại gần đây",
          sub: history.length + " bài vừa phát",
          thumb: history[0].thumbnail,
          onClick: function () {
            if (bridge()) bridge().playCollection("history", null, false);
          }
        });
      }
      mixes.push({
        title: "Khám phá nhạc mới",
        sub: "Tìm bài hát trực tiếp",
        thumb: null,
        onClick: function () {
          switchTab("add");
          const inp = document.getElementById("online-search-input");
          if (inp) inp.focus();
        }
      });

      mixes.forEach(function (m) {
        const card = document.createElement("button");
        card.type = "button";
        card.className = "media-card";
        const cover = document.createElement("div");
        cover.className = "media-card-cover";
        if (!setSafeImage(cover, m.thumb)) cover.textContent = "MIX";
        card.appendChild(cover);
        const h = document.createElement("strong");
        h.textContent = m.title;
        const sub = document.createElement("span");
        sub.textContent = m.sub;
        card.appendChild(h);
        card.appendChild(sub);
        card.addEventListener("click", function () {
          triggerHaptic("tick");
          m.onClick();
        });
        mixRail.appendChild(card);
      });
    }

    // Top artists rail
    const artSec = document.getElementById("home-artists-section");
    const artRail = document.getElementById("home-artists-rail");
    const topArtists = (s.stats && s.stats.topArtists) ? s.stats.topArtists : [];
    if (artSec && artRail) {
      artSec.hidden = topArtists.length === 0;
      artRail.innerHTML = "";
      topArtists.forEach(function (a) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "artist-bubble";
        const avatar = document.createElement("div");
        avatar.className = "artist-avatar";
        if (!setSafeImage(avatar, a.thumbnail)) avatar.textContent = String(a.artist || "♪").slice(0, 1).toUpperCase();
        btn.appendChild(avatar);
        const nm = document.createElement("strong");
        nm.textContent = a.artist;
        const pl = document.createElement("span");
        pl.textContent = a.plays + " lượt";
        btn.appendChild(nm);
        btn.appendChild(pl);
        btn.addEventListener("click", function () {
          uiState.searchQuery = a.artist;
          const inp = document.getElementById("track-search");
          if (inp) inp.value = a.artist;
          switchTab("library");
          renderTracks(s);
        });
        artRail.appendChild(btn);
      });
    }
  }

  const RECENT_SEARCH_KEY = "109hz_recent_searches";
  const DEFAULT_SEARCH_CHIPS = [
    "Lofi chill học bài",
    "Nhạc trẻ mới nhất",
    "Rap Việt",
    "Acoustic Việt Nam",
    "Ballad buồn",
    "City Pop"
  ];
  let suggestDebounceTimer = null;
  let lastDragEndedAt = 0;

  function loadRecentSearches() {
    try {
      const raw = JSON.parse(localStorage.getItem(RECENT_SEARCH_KEY) || "[]");
      return Array.isArray(raw) ? raw.filter(function (x) { return typeof x === "string" && x.trim(); }).slice(0, 8) : [];
    } catch (e) {
      return [];
    }
  }

  function saveRecentSearch(q) {
    const clean = String(q || "").trim();
    if (!clean) return;
    const prev = loadRecentSearches().filter(function (x) { return x.toLowerCase() !== clean.toLowerCase(); });
    prev.unshift(clean);
    try {
      localStorage.setItem(RECENT_SEARCH_KEY, JSON.stringify(prev.slice(0, 8)));
    } catch (e) {}
  }

  function clearRecentSearches() {
    try { localStorage.removeItem(RECENT_SEARCH_KEY); } catch (e) {}
  }

  function triggerSuggestionSearch(query) {
    const inp = document.getElementById("online-search-input");
    if (inp) inp.value = query;
    saveRecentSearch(query);
    renderSearchSuggestions(uiState.native || {});
    triggerHaptic("tick");
    if (bridge()) bridge().searchOnline(query);
  }

  function renderSearchSuggestions(s) {
    const panel = document.getElementById("search-suggestions-panel");
    const inp = document.getElementById("online-search-input");
    if (!panel) return;
    panel.innerHTML = "";

    const rawQuery = inp ? inp.value.trim() : "";
    const results = (s && s.searchResults) ? s.searchResults : [];

    // Hide expanded suggestions when results are already displayed for the current search
    if (rawQuery && results.length > 0 && !s.isSearching && document.activeElement !== inp) {
      return;
    }

    if (rawQuery) {
      const live = (s && Array.isArray(s.searchSuggestions)) ? s.searchSuggestions : [];
      const hasNativeSuggest = Boolean(bridge() && typeof bridge().fetchSearchSuggestions === "function");
      let items = live;
      let heading = "Đề xuất tìm kiếm từ YouTube";
      if (!items.length && !hasNativeSuggest) {
        const qNorm = normalizeText(rawQuery);
        const fallback = [];
        const seenFallback = new Set();
        const addFallback = function (val) {
          const clean = String(val || "").trim();
          const key = normalizeText(clean);
          if (!clean || !key.includes(qNorm) || seenFallback.has(key)) return;
          seenFallback.add(key);
          fallback.push(clean);
        };
        loadRecentSearches().forEach(addFallback);
        if (s && Array.isArray(s.tracks)) {
          s.tracks.forEach(function (t) {
            addFallback(t.title);
            addFallback(t.artist);
          });
        }
        items = fallback.slice(0, 8);
        heading = "Đề xuất nhanh từ thư viện & lịch sử";
      }
      if (!items.length) return;
      const head = document.createElement("div");
      head.className = "suggestion-section-head";
      head.textContent = heading;
      panel.appendChild(head);

      items.forEach(function (term) {
        const row = document.createElement("div");
        row.className = "suggestion-row";

        const qBtn = document.createElement("button");
        qBtn.type = "button";
        qBtn.className = "suggestion-query-btn";
        qBtn.innerHTML = '<span class="suggestion-icon" aria-hidden="true">⌕</span><span></span>';
        qBtn.querySelectorAll("span")[1].textContent = term;
        qBtn.addEventListener("click", function () {
          if (inp) inp.blur();
          triggerSuggestionSearch(term);
        });

        const fillBtn = document.createElement("button");
        fillBtn.type = "button";
        fillBtn.className = "suggestion-fill-btn";
        fillBtn.setAttribute("aria-label", "Điền từ khóa " + term);
        fillBtn.textContent = "↖";
        fillBtn.addEventListener("click", function (e) {
          e.stopPropagation();
          if (inp) {
            inp.value = term;
            inp.focus();
            if (bridge() && typeof bridge().fetchSearchSuggestions === "function") {
              bridge().fetchSearchSuggestions(term);
            }
          }
        });

        row.appendChild(qBtn);
        row.appendChild(fillBtn);
        panel.appendChild(row);
      });
      return;
    }

    const recent = loadRecentSearches();
    if (recent.length) {
      const head = document.createElement("div");
      head.className = "suggestion-section-head";
      const title = document.createElement("span");
      title.textContent = "Tìm kiếm gần đây";
      const clearBtn = document.createElement("button");
      clearBtn.type = "button";
      clearBtn.className = "suggestion-clear-btn";
      clearBtn.textContent = "Xóa lịch sử";
      clearBtn.addEventListener("click", function () {
        clearRecentSearches();
        renderSearchSuggestions(uiState.native || {});
      });
      head.appendChild(title);
      head.appendChild(clearBtn);
      panel.appendChild(head);

      recent.forEach(function (term) {
        const row = document.createElement("div");
        row.className = "suggestion-row";

        const qBtn = document.createElement("button");
        qBtn.type = "button";
        qBtn.className = "suggestion-query-btn";
        qBtn.innerHTML = '<span class="suggestion-icon" aria-hidden="true">↺</span><span></span>';
        qBtn.querySelectorAll("span")[1].textContent = term;
        qBtn.addEventListener("click", function () {
          triggerSuggestionSearch(term);
        });

        const fillBtn = document.createElement("button");
        fillBtn.type = "button";
        fillBtn.className = "suggestion-fill-btn";
        fillBtn.setAttribute("aria-label", "Điền lại " + term);
        fillBtn.textContent = "↖";
        fillBtn.addEventListener("click", function (e) {
          e.stopPropagation();
          if (inp) {
            inp.value = term;
            inp.focus();
            if (bridge() && typeof bridge().fetchSearchSuggestions === "function") {
              bridge().fetchSearchSuggestions(term);
            }
          }
        });

        row.appendChild(qBtn);
        row.appendChild(fillBtn);
        panel.appendChild(row);
      });
    }

    const libArtists = [];
    const seenArtist = new Set();
    if (s && s.stats && Array.isArray(s.stats.topArtists)) {
      s.stats.topArtists.forEach(function (a) {
        const name = String((a && a.artist) || "").trim();
        if (name && name.toLowerCase() !== "youtube" && !seenArtist.has(name.toLowerCase())) {
          seenArtist.add(name.toLowerCase());
          libArtists.push(name);
        }
      });
    }
    const chipTerms = libArtists.slice(0, 4).concat(DEFAULT_SEARCH_CHIPS).slice(0, 8);
    if (chipTerms.length) {
      const head = document.createElement("div");
      head.className = "suggestion-section-head";
      head.textContent = "Gợi ý khám phá nhanh";
      panel.appendChild(head);

      const chipWrap = document.createElement("div");
      chipWrap.className = "suggestion-chips";
      chipTerms.forEach(function (term) {
        const chip = document.createElement("button");
        chip.type = "button";
        chip.className = "suggestion-chip";
        chip.textContent = term;
        chip.addEventListener("click", function () {
          triggerSuggestionSearch(term);
        });
        chipWrap.appendChild(chip);
      });
      panel.appendChild(chipWrap);
    }
  }

  function attachLongPressMenu(el, onLongPress) {
    if (!el || el._longPressMenuAttached) return;
    el._longPressMenuAttached = true;

    const HOLD_MS = 450;
    const CANCEL_MOVE_PX = 14;
    let timer = null;
    let activePointerId = null;
    let startX = 0;
    let startY = 0;

    function cancel() {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
      el.classList.remove("is-pressing");
      activePointerId = null;
    }

    el.addEventListener("pointerdown", function (e) {
      if (e.button !== undefined && e.button !== 0) return;
      if (e.target.closest(".tr-fav-btn, .tr-more-btn, .icon-circle-btn, .queue-icon-btn, input, textarea, select")) return;
      activePointerId = e.pointerId;
      startX = e.clientX;
      startY = e.clientY;
      el.classList.add("is-pressing");
      timer = setTimeout(function () {
        timer = null;
        activePointerId = null;
        el.classList.remove("is-pressing");
        lastDragEndedAt = Date.now();
        suppressNextModalClick = true;
        triggerHaptic("confirm");
        onLongPress();
      }, HOLD_MS);
    });

    el.addEventListener("pointermove", function (e) {
      if (activePointerId === null || e.pointerId !== activePointerId) return;
      if (Math.abs(e.clientX - startX) > CANCEL_MOVE_PX || Math.abs(e.clientY - startY) > CANCEL_MOVE_PX) {
        cancel();
      }
    });

    el.addEventListener("pointerup", cancel);
    el.addEventListener("pointercancel", cancel);
    el.addEventListener("contextmenu", function (e) {
      e.preventDefault();
    });
  }

  function attachLongPressDragSort(container, opts) {
    if (!container || container._dragSortAttached) return;
    container._dragSortAttached = true;

    const itemSelector = opts.itemSelector;
    const getIndex = opts.getIndex;
    const isEnabled = opts.isEnabled || function () { return true; };
    const onReorder = opts.onReorder;
    const handleOnly = Boolean(opts.handleOnly);
    const onLongPress = typeof opts.onLongPress === "function" ? opts.onLongPress : null;
    const isLongPressEnabled = typeof opts.isLongPressEnabled === "function"
      ? opts.isLongPressEnabled
      : function () { return Boolean(onLongPress); };
    const LONG_PRESS_MS = 260;
    const HOLD_MENU_EXTRA_MS = 240;
    const LONG_PRESS_ONLY_MS = 400;
    const CANCEL_MOVE_PX = 16;

    let timer = null;
    let holdMenuTimer = null;
    let activePointerId = null;
    let startX = 0;
    let startY = 0;
    let dragging = false;
    let hasMovedDuringDrag = false;
    let draggedEl = null;
    let fromIdx = -1;
    let targetIdx = -1;
    let dropAfter = false;

    function clearDropClasses() {
      container.querySelectorAll(".is-drop-before, .is-drop-after").forEach(function (el) {
        el.classList.remove("is-drop-before", "is-drop-after");
      });
    }

    function cleanup() {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
      if (holdMenuTimer) {
        clearTimeout(holdMenuTimer);
        holdMenuTimer = null;
      }
      clearDropClasses();
      if (draggedEl) {
        if (activePointerId !== null) {
          try { draggedEl.releasePointerCapture(activePointerId); } catch (err) {}
        }
        draggedEl.classList.remove("is-dragging", "is-pressing");
        draggedEl.style.transform = "";
      }
      container.classList.remove("drag-active-list");
      dragging = false;
      hasMovedDuringDrag = false;
      draggedEl = null;
      activePointerId = null;
      fromIdx = -1;
      targetIdx = -1;
      dropAfter = false;
    }

    function updateDropTarget(clientY) {
      clearDropClasses();
      const rows = Array.from(container.querySelectorAll(itemSelector));
      if (!rows.length || !draggedEl) return;

      let chosen = null;
      let after = false;
      for (let i = 0; i < rows.length; i++) {
        const r = rows[i];
        const rect = r.getBoundingClientRect();
        const mid = rect.top + rect.height / 2;
        if (clientY < mid) {
          chosen = r;
          after = false;
          break;
        }
        chosen = r;
        after = true;
      }
      if (!chosen) return;

      const idx = getIndex(chosen);
      if (idx < 0) return;

      let computed = idx;
      if (fromIdx < idx && !after) computed = idx - 1;
      else if (fromIdx > idx && after) computed = idx + 1;

      targetIdx = computed;
      dropAfter = after;
      if (chosen !== draggedEl) {
        chosen.classList.add(after ? "is-drop-after" : "is-drop-before");
      }
    }

    container.addEventListener("pointerdown", function (e) {
      if (e.button !== undefined && e.button !== 0) return;
      if (e.target.closest(".tr-fav-btn, .tr-more-btn, .queue-icon-btn, input, textarea, select")) return;
      const row = e.target.closest(itemSelector);
      if (!row || !container.contains(row)) return;

      const onHandle = Boolean(e.target.closest(".drag-handle"));
      const dragAllowed = isEnabled() && (!handleOnly || onHandle);
      const menuAllowed = Boolean(onLongPress && isLongPressEnabled() && !onHandle);
      if (!dragAllowed && !menuAllowed) return;

      const idx = dragAllowed ? getIndex(row) : -1;
      if (dragAllowed && idx < 0 && !menuAllowed) return;

      activePointerId = e.pointerId;
      startX = e.clientX;
      startY = e.clientY;
      fromIdx = idx;
      targetIdx = idx;
      draggedEl = row;
      hasMovedDuringDrag = false;

      if (!dragAllowed || idx < 0) {
        row.classList.add("is-pressing");
        timer = setTimeout(function () {
          const targetRow = draggedEl;
          cleanup();
          if (targetRow && onLongPress) {
            lastDragEndedAt = Date.now();
            suppressNextModalClick = true;
            triggerHaptic("confirm");
            onLongPress(targetRow);
          }
        }, LONG_PRESS_ONLY_MS);
        return;
      }

      function startDrag() {
        if (!draggedEl || activePointerId === null) return;
        dragging = true;
        draggedEl.classList.add("is-dragging");
        container.classList.add("drag-active-list");
        triggerHaptic("confirm");
        try { draggedEl.setPointerCapture(activePointerId); } catch (err) {}
        // Holding still past drag threshold opens options menu instead of forcing a no-op drag
        if (menuAllowed && !onHandle) {
          holdMenuTimer = setTimeout(function () {
            if (!dragging || hasMovedDuringDrag || !draggedEl) return;
            const targetRow = draggedEl;
            cleanup();
            lastDragEndedAt = Date.now();
            suppressNextModalClick = true;
            onLongPress(targetRow);
          }, HOLD_MENU_EXTRA_MS);
        }
      }

      if (onHandle) {
        e.preventDefault();
        startDrag();
      } else {
        timer = setTimeout(startDrag, LONG_PRESS_MS);
      }
    });

    container.addEventListener("touchmove", function (e) {
      if (dragging) e.preventDefault();
    }, { passive: false });

    container.addEventListener("pointermove", function (e) {
      if (activePointerId === null || e.pointerId !== activePointerId) return;
      const dx = e.clientX - startX;
      const dy = e.clientY - startY;
      if (!dragging) {
        if (Math.abs(dx) > CANCEL_MOVE_PX || Math.abs(dy) > CANCEL_MOVE_PX) {
          cleanup();
        }
        return;
      }
      if (!hasMovedDuringDrag && (Math.abs(dx) > 10 || Math.abs(dy) > 10)) {
        hasMovedDuringDrag = true;
        if (holdMenuTimer) {
          clearTimeout(holdMenuTimer);
          holdMenuTimer = null;
        }
      }
      e.preventDefault();
      if (draggedEl) {
        draggedEl.style.transform = "translateY(" + dy + "px) scale(1.02)";
      }
      updateDropTarget(e.clientY);
    });

    function finishPointer(e) {
      if (activePointerId === null || (e && e.pointerId !== activePointerId)) return;
      const wasDragging = dragging;
      const moved = hasMovedDuringDrag;
      const targetRow = draggedEl;
      const finalFrom = fromIdx;
      const finalTo = targetIdx;
      cleanup();
      if (wasDragging) {
        lastDragEndedAt = Date.now();
        if (finalFrom >= 0 && finalTo >= 0 && finalFrom !== finalTo) {
          triggerHaptic("confirm");
          onReorder(finalFrom, finalTo);
        } else if (!moved && targetRow && onLongPress && isLongPressEnabled()) {
          onLongPress(targetRow);
        }
      }
    }

    container.addEventListener("pointerup", finishPointer);
    container.addEventListener("pointercancel", function () { cleanup(); });
    container.addEventListener("contextmenu", function (e) {
      if (dragging || timer || Date.now() - lastDragEndedAt < 600) e.preventDefault();
    });
  }

  function renderOnlineSearch(s) {
    renderSearchSuggestions(s);
    const listEl = document.getElementById("online-search-results");
    const btn = document.getElementById("btn-online-search");
    if (!listEl) return;
    if (btn) {
      btn.disabled = Boolean(s.isSearching);
      btn.textContent = s.isSearching ? "Đang tìm..." : "Tìm";
    }
    const items = s.searchResults || [];
    listEl.innerHTML = "";
    if (s.isSearching) {
      listEl.innerHTML = '<div class="empty-box">Đang tìm kiếm bài hát trên YouTube...</div>';
      return;
    }
    if (!items.length) return;

    items.forEach(function (item) {
      const row = document.createElement("div");
      row.className = "search-row";

      const thumb = document.createElement("div");
      thumb.className = "search-thumb";
      setSafeImage(thumb, item.thumbnail);
      const playNow = function () {
        if (Date.now() - lastDragEndedAt < 350) return;
        triggerHaptic("tick");
        if (bridge()) {
          bridge().playOnlineSearchResult(
            item.videoId,
            item.title,
            item.artist,
            Number(item.durationSec || 0),
            item.thumbnail || ""
          );
        }
      };
      thumb.addEventListener("click", playNow);

      const meta = document.createElement("div");
      meta.className = "search-meta";
      const tEl = document.createElement("strong");
      tEl.textContent = item.title;
      const sEl = document.createElement("span");
      sEl.textContent = item.artist + " · " + (item.durationText || "") + (item.isCached ? " · Đã có Offline" : "");
      meta.appendChild(tEl);
      meta.appendChild(sEl);
      meta.addEventListener("click", playNow);

      const acts = document.createElement("div");
      acts.className = "search-actions";

      const dlBtn = document.createElement("button");
      dlBtn.type = "button";
      dlBtn.className = "icon-circle-btn";
      dlBtn.title = "Tải lưu Offline";
      dlBtn.innerHTML = '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>';
      dlBtn.addEventListener("click", function (e) {
        e.stopPropagation();
        if (bridge()) {
          bridge().saveOnlineTrack(
            item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || "", "", true
          );
        }
      });

      const addPlBtn = document.createElement("button");
      addPlBtn.type = "button";
      addPlBtn.className = "icon-circle-btn";
      addPlBtn.title = "Thêm vào Playlist cá nhân";
      addPlBtn.innerHTML = '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>';
      addPlBtn.addEventListener("click", function (e) {
        e.stopPropagation();
        openChoosePlaylistModal(item.title, function (plId) {
          if (bridge()) {
            bridge().saveOnlineTrack(
              item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || "", plId, true
            );
          }
        });
      });

      const favSearchBtn = document.createElement("button");
      favSearchBtn.type = "button";
      favSearchBtn.className = "icon-circle-btn tr-fav-btn" + (item.isFavorite ? " is-fav" : "");
      favSearchBtn.title = item.isFavorite ? "Bỏ yêu thích" : "Thêm vào Yêu thích";
      favSearchBtn.innerHTML = heartSvg(Boolean(item.isFavorite));
      favSearchBtn.addEventListener("click", function (e) {
        e.stopPropagation();
        triggerHaptic("confirm");
        if (bridge()) {
          bridge().toggleFavoriteOnline(
            item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || ""
          );
        }
      });

      acts.appendChild(favSearchBtn);
      acts.appendChild(dlBtn);
      acts.appendChild(addPlBtn);
      row.appendChild(thumb);
      row.appendChild(meta);
      row.appendChild(acts);
      attachLongPressMenu(row, function () {
        openOnlineTrackMenu(item);
      });
      listEl.appendChild(row);
    });
  }

  function openOnlineTrackMenu(item) {
    openModal(item.title, function (body) {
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
        if (bridge()) {
          bridge().playOnlineSearchResult(
            item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || ""
          );
        }
      });
      addAction("Thêm bài hát vào hàng đợi", "", function () {
        if (!bridge()) return;
        if (typeof bridge().addOnlineTrackToQueue === "function") {
          bridge().addOnlineTrackToQueue(
            item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || ""
          );
        } else {
          showToast("Cập nhật phiên bản App mới nhất để thêm bài vào hàng đợi.");
        }
      });
      addAction("Tải lưu Offline", "", function () {
        if (bridge()) {
          bridge().saveOnlineTrack(
            item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || "", "", true
          );
        }
      });
      addAction("Thêm vào Playlist...", "", function () {
        openChoosePlaylistModal(item.title, function (plId) {
          if (bridge()) {
            bridge().saveOnlineTrack(
              item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || "", plId, true
            );
          }
        });
      });
      addAction(item.isFavorite ? "Bỏ yêu thích" : "Thêm vào Yêu thích", "", function () {
        if (bridge()) {
          bridge().toggleFavoriteOnline(
            item.videoId, item.title, item.artist, Number(item.durationSec || 0), item.thumbnail || ""
          );
        }
      });
    });
  }

  function openChoosePlaylistModal(trackTitle, onSelect) {
    const playlists = (uiState.native && uiState.native.playlists) ? uiState.native.playlists : [];
    openModal("Thêm vào Playlist: " + trackTitle, function (body) {
      playlists.forEach(function (pl) {
        const b = document.createElement("button");
        b.type = "button";
        b.className = "modal-action";
        b.textContent = pl.title + " (" + pl.trackCount + " bài)";
        b.addEventListener("click", function () {
          closeModal();
          onSelect(pl.id);
        });
        body.appendChild(b);
      });
      const createBtn = document.createElement("button");
      createBtn.type = "button";
      createBtn.className = "modal-action";
      createBtn.style.color = "var(--gold)";
      createBtn.textContent = "+ Tạo Playlist mới...";
      createBtn.addEventListener("click", function () {
        closeModal();
        promptCreatePlaylist();
      });
      body.appendChild(createBtn);
    });
  }

  function promptCreatePlaylist() {
    openModal("Tạo Playlist cá nhân mới", function (body) {
      const inp = document.createElement("input");
      inp.type = "text";
      inp.className = "text-input";
      inp.placeholder = "Tên playlist (VD: Nhạc Chill Đêm, Gym...)";
      const ok = document.createElement("button");
      ok.type = "button";
      ok.className = "btn-gold btn-full";
      ok.textContent = "Tạo Playlist";
      ok.addEventListener("click", function () {
        const name = inp.value.trim();
        if (!name) { showToast("Vui lòng nhập tên playlist."); return; }
        closeModal();
        if (bridge()) bridge().createPlaylist(name);
      });
      body.appendChild(inp);
      body.appendChild(ok);
      setTimeout(function () { inp.focus(); }, 60);
    });
  }

  function renderWrapped(s) {
    const st = s.stats;
    if (!st) return;
    const playsPill = document.getElementById("wrapped-plays-pill");
    if (playsPill) playsPill.textContent = (st.totalPlays || 0) + " lượt";
    const minEl = document.getElementById("wrapped-minutes");
    if (minEl) minEl.textContent = String(st.totalMinutes || 0);
    const offEl = document.getElementById("wrapped-offline");
    if (offEl) offEl.textContent = String(st.cachedCount || 0);
    const favEl = document.getElementById("wrapped-favs");
    if (favEl) favEl.textContent = String(st.favoriteCount || 0);

    const listEl = document.getElementById("wrapped-top-list");
    if (!listEl) return;
    listEl.innerHTML = "";
    const topTracks = st.topTracks || [];
    if (!topTracks.length) {
      listEl.innerHTML = '<p class="card-desc" style="margin:0">Hãy nghe vài bài để 109 Hz tổng hợp bảng xếp hạng cá nhân của bạn.</p>';
      return;
    }
    topTracks.forEach(function (tr, idx) {
      const row = document.createElement("div");
      row.className = "wrapped-top-row";
      row.innerHTML = '<span class="wrapped-rank">#' + (idx + 1) + '</span>';
      const ttl = document.createElement("span");
      ttl.className = "wrapped-top-title";
      ttl.textContent = tr.title + " — " + tr.artist;
      const cnt = document.createElement("span");
      cnt.className = "wrapped-top-plays";
      cnt.textContent = tr.playCount + " lần";
      row.appendChild(ttl);
      row.appendChild(cnt);
      listEl.appendChild(row);
    });
  }

  function renderCrossfade(s) {
    const sec = (s.player && typeof s.player.crossfadeSec === "number") ? s.player.crossfadeSec : 0;
    const slider = document.getElementById("crossfade-slider");
    const val = document.getElementById("crossfade-val");
    if (slider && document.activeElement !== slider) slider.value = sec;
    if (val) val.textContent = sec > 0 ? sec + " giây" : "Tắt";
  }

  function renderPlaylists(s) {
    const rail = document.getElementById("playlist-rail");
    rail.innerHTML = "";
    const playlists = s.playlists || [];

    if (!playlists.length) {
      rail.hidden = true;
      return;
    }
    rail.hidden = false;

    playlists.forEach(function (pl) {
      const card = document.createElement("button");
      card.type = "button";
      card.className = "pl-card" + (pl.id === s.activePlaylistId ? " is-selected" : "");

      const cover = document.createElement("div");
      cover.className = "pl-cover";
      if (pl.thumbnail) {
        setSafeImage(cover, pl.thumbnail);
      } else {
        cover.innerHTML = musicNoteSvg(24);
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
        if (uiState.multiSelectMode) exitMultiSelectMode(false);
        if (uiState.libraryFilter === "offline") {
          uiState.libraryFilter = "all";
          document.querySelectorAll("#library-filters .filter-chip").forEach(function (c) {
            c.classList.toggle("is-active", c.dataset.filter === "all");
          });
        }
        if (bridge()) bridge().selectPlaylist(pl.id);
        if (uiState.native) {
          renderSyncBanner(uiState.native);
          renderOfflineLibraryHeader(uiState.native);
          renderTracks(uiState.native);
        }
      });
      rail.appendChild(card);
    });
  }

  function getDownloadedTracksList(s) {
    if (!s) return [];
    if (Array.isArray(s.downloadedTracks)) {
      return s.downloadedTracks;
    }
    const seen = new Set();
    const result = [];
    const pools = [s.tracks || [], s.favorites || [], s.history || []];
    pools.forEach(function (pool) {
      pool.forEach(function (tr) {
        if (!tr || tr.cacheState !== "CACHED") return;
        const key = tr.videoId || tr.id;
        if (!key || seen.has(key)) return;
        seen.add(key);
        result.push(tr);
      });
    });
    return result;
  }

  function renderOfflineLibraryHeader(s) {
    const header = document.getElementById("offline-library-header");
    if (!header) return;
    const downloaded = getDownloadedTracksList(s);
    const countBadge = document.getElementById("offline-filter-count");
    if (countBadge) countBadge.textContent = String(downloaded.length);

    if (uiState.libraryFilter !== "offline") {
      header.hidden = true;
      return;
    }
    header.hidden = false;
    const countPill = document.getElementById("offline-lib-count-pill");
    const sizePill = document.getElementById("offline-lib-size-pill");
    if (countPill) countPill.textContent = downloaded.length + " bài";
    if (sizePill) sizePill.textContent = formatBytes(Number((s && s.cacheBytes) || 0));
  }

  function exitMultiSelectMode(rerender) {
    uiState.multiSelectMode = false;
    uiState.selectedTrackIds.clear();
    updateBulkActionBar(virtualTracksRef);
    if (rerender && uiState.native) {
      renderTracks(uiState.native);
    } else {
      const listEl = document.getElementById("track-list");
      if (listEl) {
        listEl.classList.remove("is-multiselect");
        listEl.querySelectorAll(".track-row.is-selected").forEach(function (r) {
          r.classList.remove("is-selected");
          r.setAttribute("aria-selected", "false");
        });
      }
      const toggleBtn = document.getElementById("btn-multi-select");
      if (toggleBtn) {
        toggleBtn.classList.remove("is-active");
        toggleBtn.textContent = "Chọn nhiều";
      }
    }
  }

  let bulkBarHideTimer = null;
  function updateBulkActionBar(visibleTracks) {
    const bar = document.getElementById("bulk-action-bar");
    if (!bar) return;
    const show = Boolean(uiState.multiSelectMode && uiState.activeTab === "library");
    document.body.classList.toggle("is-bulk-selecting", show);
    if (!show) {
      bar.classList.remove("is-visible");
      clearTimeout(bulkBarHideTimer);
      bulkBarHideTimer = setTimeout(function () {
        if (!uiState.multiSelectMode || uiState.activeTab !== "library") bar.hidden = true;
      }, 210);
      return;
    }
    clearTimeout(bulkBarHideTimer);
    bar.hidden = false;
    requestAnimationFrame(function () {
      bar.classList.add("is-visible");
    });

    const list = Array.isArray(visibleTracks) ? visibleTracks : [];
    const n = uiState.selectedTrackIds.size;
    const countEl = document.getElementById("bulk-selected-count");
    if (countEl) countEl.textContent = "Đã chọn " + n + " bài";

    const selectAllBtn = document.getElementById("btn-bulk-select-all");
    if (selectAllBtn) {
      const allSelected = list.length > 0 && list.every(function (t) { return uiState.selectedTrackIds.has(t.id); });
      selectAllBtn.textContent = allSelected ? "Bỏ chọn" : "Chọn tất cả";
    }

    const btnRestoreOff = document.getElementById("btn-bulk-restore-offline");
    const btnAddQueue = document.getElementById("btn-bulk-add-queue");
    const btnAddPl = document.getElementById("btn-bulk-add-playlist");
    const btnRemPl = document.getElementById("btn-bulk-remove-playlist");
    const btnRemCache = document.getElementById("btn-bulk-remove-cache");
    const btnDelDl = document.getElementById("btn-bulk-delete-downloaded");
    const btnDelRemoved = document.getElementById("btn-bulk-delete-removed");
    const isOffline = uiState.libraryFilter === "offline";
    const isRemoved = uiState.libraryFilter === "removed";
    const isPlaylist = uiState.libraryFilter === "all";

    if (btnRestoreOff) {
      btnRestoreOff.hidden = !isRemoved;
      btnRestoreOff.disabled = n === 0;
      btnRestoreOff.textContent = "Tải lại offline (" + n + ")";
    }
    if (btnAddQueue) {
      btnAddQueue.disabled = n === 0;
      btnAddQueue.textContent = "Thêm vào hàng đợi (" + n + ")";
    }
    if (btnAddPl) {
      btnAddPl.disabled = n === 0;
      btnAddPl.textContent = "Thêm vào playlist (" + n + ")";
    }
    if (btnRemPl) {
      btnRemPl.hidden = !isPlaylist;
      btnRemPl.disabled = n === 0;
      btnRemPl.textContent = "Xóa khỏi playlist (" + n + ")";
    }
    if (btnRemCache) {
      btnRemCache.hidden = !isPlaylist;
      btnRemCache.disabled = n === 0;
      btnRemCache.textContent = "Xóa file offline (" + n + ")";
    }
    if (btnDelDl) {
      btnDelDl.hidden = !isOffline;
      btnDelDl.disabled = n === 0;
      btnDelDl.textContent = "Xóa nhạc đã tải (" + n + ")";
    }
    if (btnDelRemoved) {
      btnDelRemoved.hidden = !isRemoved;
      btnDelRemoved.disabled = n === 0;
      btnDelRemoved.textContent = "Xóa hẳn (" + n + ")";
    }
  }

  function renderSyncBanner(s) {
    const banner = document.getElementById("sync-banner");
    if (uiState.libraryFilter === "offline" || uiState.libraryFilter === "removed") {
      banner.hidden = true;
      return;
    }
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

  function normalizeText(str) {
    return String(str || "")
      .toLowerCase()
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .replace(/đ/g, "d");
  }

  const PLAYLIST_ORDER_STORAGE_KEY = "hz109_playlist_order_v1";

  function loadPlaylistOrderMap() {
    try {
      const raw = localStorage.getItem(PLAYLIST_ORDER_STORAGE_KEY);
      const parsed = raw ? JSON.parse(raw) : {};
      return parsed && typeof parsed === "object" ? parsed : {};
    } catch (_) {
      return {};
    }
  }

  function savePlaylistOrder(playlistId, orderedIds) {
    try {
      const map = loadPlaylistOrderMap();
      map[playlistId] = orderedIds;
      localStorage.setItem(PLAYLIST_ORDER_STORAGE_KEY, JSON.stringify(map));
    } catch (_) {}
  }

  function applyLocalPlaylistOrder(playlistId, tracks) {
    if (!playlistId || !Array.isArray(tracks) || tracks.length <= 1) return tracks;
    const saved = loadPlaylistOrderMap()[playlistId];
    if (!Array.isArray(saved) || !saved.length) return tracks;
    const pos = new Map();
    saved.forEach(function (id, idx) { pos.set(id, idx); });
    return tracks.slice().sort(function (a, b) {
      const pa = pos.has(a.id) ? pos.get(a.id) : Number.MAX_SAFE_INTEGER;
      const pb = pos.has(b.id) ? pos.get(b.id) : Number.MAX_SAFE_INTEGER;
      return pa - pb;
    });
  }

  function getFilteredTracks(s) {
    const filter = uiState.libraryFilter;
    let sourceTracks = s.tracks || [];
    if (filter === "all" && s.activePlaylistId && !(bridge() && typeof bridge().moveTrackInPlaylist === "function")) {
      sourceTracks = applyLocalPlaylistOrder(s.activePlaylistId, sourceTracks);
    }
    if (filter === "offline") {
      sourceTracks = getDownloadedTracksList(s);
    } else if (filter === "removed") {
      sourceTracks = s.removedOfflineTracks || [];
    } else if (filter === "favorites") {
      sourceTracks = s.favorites || [];
    } else if (filter === "history") {
      sourceTracks = s.history || [];
    }

    const q = normalizeText(uiState.searchQuery.trim());
    if (!q) return sourceTracks;
    return sourceTracks.filter(function (t) {
      return normalizeText(t.title).includes(q) || normalizeText(t.artist).includes(q);
    });
  }

  function renderTracks(s) {
    const toolbar = document.getElementById("library-toolbar");
    const listEl = document.getElementById("track-list");
    const downloaded = getDownloadedTracksList(s);
    const removedOffline = s.removedOfflineTracks || [];
    const countBadge = document.getElementById("offline-filter-count");
    if (countBadge) countBadge.textContent = String(downloaded.length);
    const removedBadge = document.getElementById("removed-filter-count");
    if (removedBadge) removedBadge.textContent = String(removedOffline.length);

    const hasAnyCollection =
      Boolean(s.activePlaylistId) ||
      downloaded.length > 0 ||
      removedOffline.length > 0 ||
      (s.favorites && s.favorites.length) ||
      (s.history && s.history.length);
    toolbar.hidden = !hasAnyCollection;

    if (!hasAnyCollection) {
      if (uiState.multiSelectMode) exitMultiSelectMode(false);
      virtualTracksRef = [];
      lastTrackListKey = "";
      listEl.innerHTML = "";
      const hero = document.createElement("div");
      hero.className = "empty-hero";
      hero.innerHTML =
        '<div class="empty-hero-icon">' + musicNoteSvg(26) + "</div>" +
        "<h3>Thư viện nhạc của bạn đang trống</h3>" +
        "<p>Dán link YouTube Playlist hoặc bài hát để lưu đệm chất lượng gốc và nghe offline hoàn toàn.</p>" +
        '<button type="button" class="btn-gold" id="btn-empty-go-add">Dán link YouTube ngay</button>';
      hero.querySelector("#btn-empty-go-add").addEventListener("click", function () {
        triggerHaptic("confirm");
        switchTab("add");
      });
      listEl.appendChild(hero);
      return;
    }

    const filtered = getFilteredTracks(s);
    virtualTracksRef = filtered;

    const validIds = new Set(filtered.map(function (t) { return t.id; }));
    uiState.selectedTrackIds.forEach(function (id) {
      if (!validIds.has(id)) uiState.selectedTrackIds.delete(id);
    });

    const isOffline = uiState.libraryFilter === "offline";
    const isRemoved = uiState.libraryFilter === "removed";
    const isPlaylistView = uiState.libraryFilter === "all";
    const canMultiSelect = filtered.length > 0 || uiState.multiSelectMode;
    if (!canMultiSelect && uiState.multiSelectMode) {
      uiState.multiSelectMode = false;
      uiState.selectedTrackIds.clear();
    }

    const btnPlayAll = document.getElementById("btn-play-all");
    const btnRename = document.getElementById("btn-rename-playlist");
    const btnDelete = document.getElementById("btn-delete-playlist");
    const btnMulti = document.getElementById("btn-multi-select");
    if (btnPlayAll) btnPlayAll.hidden = isOffline || isRemoved;
    if (btnRename) btnRename.hidden = !isPlaylistView || !s.activePlaylistId;
    if (btnDelete) btnDelete.hidden = !isPlaylistView || !s.activePlaylistId;
    if (btnMulti) {
      btnMulti.hidden = !canMultiSelect;
      btnMulti.classList.toggle("is-active", uiState.multiSelectMode);
      btnMulti.textContent = uiState.multiSelectMode ? "Hủy chọn" : "Chọn nhiều";
    }
    listEl.classList.toggle("is-multiselect", uiState.multiSelectMode);

    if (!filtered.length) {
      lastTrackListKey = "";
      listEl.innerHTML = "";
      const dragHintEl = document.getElementById("playlist-drag-hint");
      if (dragHintEl) dragHintEl.hidden = true;
      const none = document.createElement("div");
      none.className = "empty-box";
      if (uiState.libraryFilter === "offline") {
        none.textContent = "Chưa có bài hát nào được tải offline. Hãy tải nhạc từ playlist hoặc mục Tìm kiếm.";
      } else if (uiState.libraryFilter === "removed") {
        none.textContent = "Chưa có bài hát nào đã xóa offline.";
      } else if (uiState.libraryFilter === "favorites") {
        none.textContent = "Chưa có bài hát yêu thích nào. Chạm biểu tượng trái tim để lưu bài bạn thích.";
      } else if (uiState.libraryFilter === "history") {
        none.textContent = "Chưa có lịch sử nghe gần đây.";
      } else {
        none.textContent = "Không tìm thấy bài hát phù hợp.";
      }
      listEl.appendChild(none);
      updateBulkActionBar(filtered);
      return;
    }

    renderVirtualTrackWindow(s, filtered);
    updateBulkActionBar(filtered);
  }

  function buildTrackRowSignature(tr) {
    return tr.title + "|" + tr.artist + "|" + tr.durationText + "|" +
      (tr.codec || "") + "|" + (tr.bitrateKbps || 0) + "|" +
      tr.cacheState + "|" + tr.cacheProgress + "|" + (tr.isFavorite ? "1" : "0") + "|" + (tr.thumbnail || "");
  }

  function createOrUpdateTrackRow(existingRow, tr, isPlaying) {
    const sig = buildTrackRowSignature(tr);
    const isSelected = Boolean(uiState.multiSelectMode && uiState.selectedTrackIds.has(tr.id));
    if (existingRow && existingRow.dataset.sig === sig && existingRow._els) {
      existingRow.classList.toggle("is-playing", Boolean(isPlaying));
      existingRow.classList.toggle("is-selected", isSelected);
      existingRow.setAttribute("aria-selected", isSelected ? "true" : "false");
      existingRow._trackData = tr;
      return existingRow;
    }

    const row = existingRow || document.createElement("div");
    row.dataset.trackId = tr.id;
    row.dataset.sig = sig;
    row._trackData = tr;
    row.className = "track-row" + (isPlaying ? " is-playing" : "") + (isSelected ? " is-selected" : "");
    row.setAttribute("aria-selected", isSelected ? "true" : "false");

    if (!existingRow || !row._els) {
      row.innerHTML = "";
      const dragHandle = document.createElement("span");
      dragHandle.className = "drag-handle";
      dragHandle.setAttribute("aria-label", "Kéo để đổi thứ tự");
      dragHandle.textContent = "≡";

      const check = document.createElement("span");
      check.className = "tr-select-check";
      check.setAttribute("aria-hidden", "true");
      check.innerHTML = '<svg viewBox="0 0 20 20" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"><path d="M4.5 10.5l3.5 3.5 7.5-8"/></svg>';

      const thumb = document.createElement("div");
      thumb.className = "tr-thumb";

      const info = document.createElement("div");
      info.className = "tr-info";
      const t = document.createElement("p");
      t.className = "tr-title";
      const sub = document.createElement("p");
      sub.className = "tr-sub";
      info.appendChild(t);
      info.appendChild(sub);

      const status = document.createElement("span");
      status.className = "tr-status";

      const favBtn = document.createElement("button");
      favBtn.type = "button";
      favBtn.className = "tr-fav-btn";
      favBtn.addEventListener("click", function (e) {
        e.stopPropagation();
        if (uiState.multiSelectMode) return;
        triggerHaptic("confirm");
        if (bridge() && row._trackData) bridge().toggleFavorite(row._trackData.id);
      });

      const more = document.createElement("button");
      more.type = "button";
      more.className = "tr-more-btn";
      more.innerHTML = moreDotsSvg();
      more.setAttribute("aria-label", "Tùy chọn bài hát");
      more.addEventListener("click", function (e) {
        e.stopPropagation();
        if (uiState.multiSelectMode) return;
        if (row._trackData) openTrackMenu(row._trackData);
      });

      row.appendChild(dragHandle);
      row.appendChild(check);
      row.appendChild(thumb);
      row.appendChild(info);
      row.appendChild(status);
      row.appendChild(favBtn);
      row.appendChild(more);
      row._els = { dragHandle: dragHandle, check: check, thumb: thumb, title: t, sub: sub, status: status, favBtn: favBtn, more: more };

      row.addEventListener("click", function () {
        if (Date.now() - lastDragEndedAt < 350) return;
        const curTr = row._trackData;
        if (!curTr) return;
        if (uiState.multiSelectMode) {
          triggerHaptic("tick");
          if (uiState.selectedTrackIds.has(curTr.id)) {
            uiState.selectedTrackIds.delete(curTr.id);
            row.classList.remove("is-selected");
            row.setAttribute("aria-selected", "false");
          } else {
            uiState.selectedTrackIds.add(curTr.id);
            row.classList.add("is-selected");
            row.setAttribute("aria-selected", "true");
          }
          updateBulkActionBar(virtualTracksRef);
          return;
        }
        triggerHaptic("tick");
        if (!bridge()) return;
        if (uiState.libraryFilter === "offline") {
          if (typeof bridge().playDownloadedTracks === "function") {
            bridge().playDownloadedTracks(curTr.id, false);
          } else {
            bridge().playTrack(curTr.id, curTr.playlistId);
          }
        } else if (uiState.libraryFilter === "removed") {
          if (typeof bridge().playOnlineSearchResult === "function") {
            bridge().playOnlineSearchResult(
              curTr.videoId, curTr.title, curTr.artist, Number(curTr.durationSec || 0), curTr.thumbnail || ""
            );
          } else {
            bridge().playTrack(curTr.id, curTr.playlistId);
          }
        } else if (uiState.libraryFilter === "favorites" || uiState.libraryFilter === "history") {
          bridge().playCollection(uiState.libraryFilter, curTr.id, false);
        } else {
          bridge().playTrack(curTr.id, curTr.playlistId);
        }
      });
    }

    const els = row._els;
    els.thumb.innerHTML = "";
    if (tr.thumbnail) {
      if (!setSafeImage(els.thumb, tr.thumbnail)) els.thumb.innerHTML = musicNoteSvg(18);
    } else {
      els.thumb.innerHTML = musicNoteSvg(18);
    }

    els.title.textContent = tr.title;
    const codecShort = tr.codec ? " · " + tr.codec.split(" ")[0].toUpperCase() + (tr.bitrateKbps > 0 ? " " + tr.bitrateKbps + "k" : "") : "";
    els.sub.textContent = tr.artist + " · " + tr.durationText + codecShort;

    const status = els.status;
    status.className = "tr-status";
    if (tr.cacheState === "CACHED") {
      status.classList.add("is-cached");
      status.innerHTML =
        '<svg class="offline-tick-svg" viewBox="0 0 24 24" width="20" height="20" aria-label="Đã tải offline">' +
        '<circle cx="12" cy="12" r="10.5" fill="#1ED760"/>' +
        '<path d="M8 12.4l2.7 2.7 5.5-5.8" fill="none" stroke="#0B0E11" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"/>' +
        "</svg>";
      status.title = "Sẵn sàng Offline";
    } else if (tr.cacheState === "CACHING") {
      status.classList.add("is-caching");
      status.textContent = tr.cacheProgress + "%";
    } else if (tr.cacheState === "FAILED") {
      status.classList.add("is-failed");
      status.textContent = "Lỗi";
    } else {
      status.textContent = "Chờ";
    }

    const favBtn = els.favBtn;
    favBtn.className = "tr-fav-btn" + (tr.isFavorite ? " is-fav" : "");
    favBtn.innerHTML = heartSvg(Boolean(tr.isFavorite));
    favBtn.setAttribute("aria-label", tr.isFavorite ? "Bỏ yêu thích" : "Yêu thích");
    favBtn.setAttribute("aria-pressed", tr.isFavorite ? "true" : "false");

    return row;
  }

  function renderVirtualTrackWindow(s, filtered) {
    const listEl = document.getElementById("track-list");
    const scroller = document.querySelector(".views-container");
    const ROW_H = 71;
    const OVERSCAN = 10;
    const total = filtered.length;

    let startIdx = 0;
    let endIdx = total;
    if (total > 80) {
      const scrollTop = scroller ? scroller.scrollTop : 0;
      const viewH = (scroller && scroller.clientHeight > 0) ? scroller.clientHeight : 760;
      const listOffset = listEl.offsetTop || 0;
      const relTop = Math.max(0, scrollTop - listOffset);
      startIdx = Math.max(0, Math.floor(relTop / ROW_H) - OVERSCAN);
      const visibleCount = Math.ceil(viewH / ROW_H) + OVERSCAN * 2;
      endIdx = Math.min(total, startIdx + Math.min(visibleCount, 80));
    }

    const existingMap = new Map();
    listEl.querySelectorAll(".track-row").forEach(function (el) {
      if (el.dataset.trackId) existingMap.set(el.dataset.trackId, el);
    });

    let topSpacer = listEl.querySelector(".track-spacer-top");
    let bottomSpacer = listEl.querySelector(".track-spacer-bottom");
    if (!topSpacer) {
      topSpacer = document.createElement("div");
      topSpacer.className = "track-spacer-top";
      topSpacer.setAttribute("aria-hidden", "true");
    }
    if (!bottomSpacer) {
      bottomSpacer = document.createElement("div");
      bottomSpacer.className = "track-spacer-bottom";
      bottomSpacer.setAttribute("aria-hidden", "true");
    }
    topSpacer.style.height = (startIdx * ROW_H) + "px";
    bottomSpacer.style.height = ((total - endIdx) * ROW_H) + "px";

    const dragHintEl = document.getElementById("playlist-drag-hint");
    const canReorderPlaylist =
      Boolean(s.activePlaylistId) &&
      uiState.libraryFilter === "all" &&
      !uiState.multiSelectMode &&
      !uiState.searchQuery &&
      total > 1;
    if (dragHintEl) {
      dragHintEl.hidden = !canReorderPlaylist;
    }
    listEl.classList.toggle("can-reorder", canReorderPlaylist);

    attachLongPressDragSort(listEl, {
      itemSelector: ".track-row",
      handleOnly: true,
      getIndex: function (row) {
        const val = Number(row.dataset.trackIndex);
        return Number.isInteger(val) ? val : -1;
      },
      isEnabled: function () {
        const cur = uiState.native;
        return Boolean(
          cur &&
          cur.activePlaylistId &&
          uiState.libraryFilter === "all" &&
          !uiState.multiSelectMode &&
          !uiState.searchQuery &&
          virtualTracksRef.length > 1
        );
      },
      isLongPressEnabled: function () {
        return !uiState.multiSelectMode;
      },
      onLongPress: function (row) {
        if (row && row._trackData) openTrackMenu(row._trackData);
      },
      onReorder: function (fromIdx, toIdx) {
        const cur = uiState.native;
        if (!cur || !cur.activePlaylistId) return;
        if (bridge() && typeof bridge().moveTrackInPlaylist === "function") {
          bridge().moveTrackInPlaylist(cur.activePlaylistId, fromIdx, toIdx);
          return;
        }
        const ids = virtualTracksRef.map(function (t) { return t.id; });
        if (fromIdx < 0 || toIdx < 0 || fromIdx >= ids.length || toIdx >= ids.length || fromIdx === toIdx) return;
        const moved = ids.splice(fromIdx, 1)[0];
        ids.splice(toIdx, 0, moved);
        savePlaylistOrder(cur.activePlaylistId, ids);
        renderTracks(cur);
      }
    });

    const desiredNodes = [topSpacer];
    const activeTrackId = s.player ? s.player.trackId : null;
    for (let i = startIdx; i < endIdx; i++) {
      const tr = filtered[i];
      const reused = existingMap.get(tr.id);
      const rowNode = createOrUpdateTrackRow(reused, tr, activeTrackId === tr.id);
      rowNode.dataset.trackIndex = String(i);
      desiredNodes.push(rowNode);
    }
    desiredNodes.push(bottomSpacer);

    // Keyed reconcile in place so untouched DOM nodes keep identity
    const desiredSet = new Set(desiredNodes);
    Array.from(listEl.children).forEach(function (child) {
      if (!desiredSet.has(child)) listEl.removeChild(child);
    });
    for (let i = 0; i < desiredNodes.length; i++) {
      const node = desiredNodes[i];
      const curAtIdx = listEl.children[i];
      if (curAtIdx !== node) {
        listEl.insertBefore(node, curAtIdx || null);
      }
    }
  }

  (function setupVirtualScroll() {
    const scroller = document.querySelector(".views-container");
    if (!scroller) return;
    scroller.addEventListener("scroll", function () {
      if (uiState.activeTab !== "library" || virtualTracksRef.length <= 80) return;
      if (virtualRenderRaf) return;
      virtualRenderRaf = requestAnimationFrame(function () {
        virtualRenderRaf = 0;
        if (uiState.native && virtualTracksRef.length > 80) {
          renderVirtualTrackWindow(uiState.native, virtualTracksRef);
        }
      });
    }, { passive: true });
  })();

  function enterMultiSelectWithTrack(trackId) {
    if (!trackId) return;
    uiState.multiSelectMode = true;
    uiState.selectedTrackIds.clear();
    uiState.selectedTrackIds.add(trackId);
    triggerHaptic("confirm");
    if (uiState.native) renderTracks(uiState.native);
  }

  function openDeleteChoiceModal(tr, title, singleLabel, onSingleDelete) {
    openModal(title, function (body) {
      const singleBtn = document.createElement("button");
      singleBtn.type = "button";
      singleBtn.className = "modal-action is-danger";
      singleBtn.textContent = singleLabel;
      singleBtn.addEventListener("click", function () {
        closeModal();
        onSingleDelete();
      });

      const multiBtn = document.createElement("button");
      multiBtn.type = "button";
      multiBtn.className = "modal-action";
      multiBtn.textContent = "Chọn nhiều bài để xóa...";
      multiBtn.addEventListener("click", function () {
        closeModal();
        enterMultiSelectWithTrack(tr.id);
      });

      body.appendChild(singleBtn);
      body.appendChild(multiBtn);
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

      if (uiState.libraryFilter === "removed") {
        addAction("Nghe online ngay", "", function () {
          if (!bridge()) return;
          if (typeof bridge().playOnlineSearchResult === "function") {
            bridge().playOnlineSearchResult(
              tr.videoId, tr.title, tr.artist, Number(tr.durationSec || 0), tr.thumbnail || ""
            );
          }
        });
        addAction("Thêm bài hát vào hàng đợi", "", function () {
          if (!bridge()) return;
          if (typeof bridge().addToQueue === "function") {
            bridge().addToQueue(tr.id);
          } else if (typeof bridge().addOnlineTrackToQueue === "function") {
            bridge().addOnlineTrackToQueue(
              tr.videoId, tr.title, tr.artist, Number(tr.durationSec || 0), tr.thumbnail || ""
            );
          }
        });
        addAction("Tải lại offline bài này", "", function () {
          if (!bridge()) return;
          if (typeof bridge().restoreRemovedOfflineTracks === "function") {
            bridge().restoreRemovedOfflineTracks(JSON.stringify([tr.id]));
          } else {
            bridge().recacheTrack(tr.id);
          }
        });
        addAction("Thêm vào Playlist khác...", "", function () {
          openChoosePlaylistModal(tr.title, function (targetPlId) {
            if (bridge()) bridge().addTrackToPlaylist(tr.id, targetPlId);
          });
        });
        addAction("Xóa hẳn khỏi danh sách", "is-danger", function () {
          openDeleteChoiceModal(tr, "Xóa hẳn: " + tr.title, "Chỉ xóa bài này", function () {
            if (!bridge()) return;
            if (typeof bridge().permanentlyDeleteRemovedOffline === "function") {
              bridge().permanentlyDeleteRemovedOffline(JSON.stringify([tr.id]));
            }
          });
        });
        return;
      }

      addAction("Phát ngay", "", function () {
        if (!bridge()) return;
        if (uiState.libraryFilter === "offline" && typeof bridge().playDownloadedTracks === "function") {
          bridge().playDownloadedTracks(tr.id, false);
        } else {
          bridge().playTrack(tr.id, tr.playlistId);
        }
      });
      addAction("Thêm bài hát vào hàng đợi", "", function () {
        if (!bridge()) return;
        if (typeof bridge().addToQueue === "function") {
          bridge().addToQueue(tr.id);
        } else if (tr.cacheState === "CACHED" && typeof bridge().playNextInQueue === "function") {
          bridge().playNextInQueue(tr.id);
        } else {
          showToast("Cập nhật phiên bản App mới nhất để thêm bài vào hàng đợi.");
        }
      });
      if (tr.cacheState === "CACHED") {
        addAction("Phát tiếp theo", "", function () {
          if (bridge()) bridge().playNextInQueue(tr.id);
        });
      }
      addAction("Thêm vào Playlist khác...", "", function () {
        openChoosePlaylistModal(tr.title, function (targetPlId) {
          if (bridge()) bridge().addTrackToPlaylist(tr.id, targetPlId);
        });
      });
      addAction("Tải lại cache bài này", "", function () {
        if (bridge()) bridge().recacheTrack(tr.id);
      });
      if (uiState.libraryFilter === "offline") {
        addAction("Xóa nhạc đã tải khỏi máy", "is-danger", function () {
          openDeleteChoiceModal(tr, "Xóa nhạc đã tải: " + tr.title, "Chỉ xóa bài này", function () {
            if (!bridge()) return;
            if (typeof bridge().deleteDownloadedTracks === "function") {
              bridge().deleteDownloadedTracks(JSON.stringify([tr.videoId || tr.id]));
            } else {
              bridge().removeTrackCache(tr.id);
            }
          });
        });
      } else {
        if (tr.cacheState === "CACHED") {
          addAction("Xóa file offline bài này khỏi máy", "is-danger", function () {
            openDeleteChoiceModal(tr, "Xóa file offline: " + tr.title, "Chỉ xóa bài này", function () {
              if (bridge()) bridge().removeTrackCache(tr.id);
            });
          });
        }
        addAction("Xóa bài khỏi playlist này (giữ file đã tải)", "is-danger", function () {
          openDeleteChoiceModal(tr, "Xóa khỏi playlist: " + tr.title, "Chỉ xóa bài này", function () {
            if (bridge()) bridge().removeTrackFromPlaylist(tr.id);
          });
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

    const bassSlider = document.getElementById("bass-slider");
    if (document.activeElement !== bassSlider && bassSlider.dataset.dragging !== "1") {
      bassSlider.value = dsp.bassStrength;
      document.getElementById("bass-val").textContent = Math.round(dsp.bassStrength / 8) + "%";
    }
    const loudSlider = document.getElementById("loudness-slider");
    if (document.activeElement !== loudSlider && loudSlider.dataset.dragging !== "1") {
      loudSlider.value = dsp.loudnessGainMb;
      document.getElementById("loudness-val").textContent = "+" + (dsp.loudnessGainMb / 100).toFixed(1) + " dB";
    }

    const presetRail = document.getElementById("eq-presets");
    if (presetRail.children.length !== PRESETS.length) {
      presetRail.innerHTML = "";
      PRESETS.forEach(function (p) {
        const chip = document.createElement("button");
        chip.type = "button";
        chip.dataset.presetId = p.id;
        chip.className = "preset-chip";
        chip.textContent = p.label;
        chip.addEventListener("click", function () {
          if (bridge()) bridge().applyEqPreset(p.id);
        });
        presetRail.appendChild(chip);
      });
    }
    Array.from(presetRail.children).forEach(function (chip) {
      chip.classList.toggle("is-active", chip.dataset.presetId === dsp.presetId);
    });

    const bandsEl = document.getElementById("eq-bands");
    const bands = dsp.bands || [];
    const existingBandRows = new Map();
    bandsEl.querySelectorAll(".eq-row").forEach(function (r) {
      if (r.dataset.bandIndex != null) existingBandRows.set(Number(r.dataset.bandIndex), r);
    });
    if (existingBandRows.size !== bands.length) {
      bandsEl.innerHTML = "";
      existingBandRows.clear();
    }

    bands.forEach(function (b) {
      let row = existingBandRows.get(b.index);
      if (!row) {
        row = document.createElement("div");
        row.className = "eq-row";
        row.dataset.bandIndex = String(b.index);

        const freq = document.createElement("span");
        const input = document.createElement("input");
        input.type = "range";
        input.step = 100;
        const dbLabel = document.createElement("strong");

        const setDrag = function (flag) { input.dataset.dragging = flag ? "1" : "0"; };
        input.addEventListener("pointerdown", function () { setDrag(true); });
        input.addEventListener("touchstart", function () { setDrag(true); }, { passive: true });
        input.addEventListener("pointerup", function () { setDrag(false); });
        input.addEventListener("touchend", function () { setDrag(false); });
        input.addEventListener("input", function () {
          const val = Number(input.value);
          dbLabel.textContent = (val > 0 ? "+" : "") + (val / 100).toFixed(1) + " dB";
        });
        input.addEventListener("change", function () {
          setDrag(false);
          if (bridge()) bridge().setEqBand(b.index, Number(input.value));
        });

        row.appendChild(freq);
        row.appendChild(input);
        row.appendChild(dbLabel);
        bandsEl.appendChild(row);
      }

      const freq = row.children[0];
      const input = row.children[1];
      const dbLabel = row.children[2];
      freq.textContent = formatFreq(b.freqHz);
      input.min = b.minMb;
      input.max = b.maxMb;
      if (document.activeElement !== input && input.dataset.dragging !== "1") {
        input.value = b.levelMb;
        const db = (b.levelMb / 100).toFixed(1);
        dbLabel.textContent = (b.levelMb > 0 ? "+" : "") + db + " dB";
      }
    });
  }

  function renderOta(s) {
    const ota = s.ota;
    const appUp = s.appUpdate || null;
    if (ota) {
      const urlInput = document.getElementById("ota-url-input");
      if (urlInput && document.activeElement !== urlInput && ota.manifestUrl) {
        urlInput.value = ota.manifestUrl;
      }
      const otaText = document.getElementById("ota-status-text");
      if (otaText) otaText.textContent = ota.lastStatus || "";
      const resetBtn = document.getElementById("btn-ota-reset");
      if (resetBtn) resetBtn.hidden = !ota.isCustomBundleActive;

    const banner = document.getElementById("ota-banner");
    if (banner) {
      const hasApkUpdate = Boolean(appUp && appUp.availableVersion);
      const hasOtaUpdate = Boolean(ota && ota.availableVersion && ota.availableVersion !== ota.activeVersion);
      const applyBtn = document.getElementById("btn-ota-banner-apply");
      if (!uiState.otaBannerDismissed && hasApkUpdate) {
        banner.hidden = false;
        banner.dataset.updateMode = "apk";
        const pct = Math.min(100, Math.max(0, Math.round(Number(appUp.downloadProgress || 0))));
        const downloading = Boolean(appUp.isDownloading);
        document.getElementById("ota-banner-title").textContent = "Có bản App mới v" + appUp.availableVersion;
        document.getElementById("ota-banner-notes").textContent = downloading
          ? "Đang tải bản cập nhật App (" + pct + "%)..."
          : "Chạm để cập nhật trực tiếp trong App (gồm tính năng mới)";
        if (applyBtn) {
          applyBtn.disabled = downloading;
          applyBtn.textContent = downloading ? pct + "%" : "Cập nhật ngay";
        }
      } else if (!uiState.otaBannerDismissed && hasOtaUpdate) {
        banner.hidden = false;
        banner.dataset.updateMode = "ota";
        document.getElementById("ota-banner-title").textContent = "Có bản cập nhật " + ota.availableVersion;
        document.getElementById("ota-banner-notes").textContent = ota.availableNotes || "Cập nhật giao diện trực tiếp không cần cài APK";
        if (applyBtn) {
          applyBtn.disabled = false;
          applyBtn.textContent = "Cập nhật ngay";
        }
      } else {
        banner.hidden = true;
        banner.dataset.updateMode = "";
      }
    }
    }

    const apkStatusEl = document.getElementById("apk-status-text");
    const apkAvailBox = document.getElementById("apk-update-available");
    const apkNotesEl = document.getElementById("apk-release-notes");
    const apkDlBtn = document.getElementById("btn-apk-download");
    const apkProgWrap = document.getElementById("apk-progress-wrap");
    const apkProgFill = document.getElementById("apk-progress-fill");
    const apkProgLabel = document.getElementById("apk-progress-label");

    if (apkStatusEl && apkAvailBox) {
      if (appUp) {
        apkStatusEl.textContent = appUp.status || (appUp.availableVersion
          ? "Phát hiện bản App mới " + appUp.availableVersion
          : "Đang dùng phiên bản APK mới nhất");
        if (appUp.availableVersion) {
          apkAvailBox.hidden = false;
          const notes = String(appUp.releaseNotes || "").trim();
          if (apkNotesEl) {
            apkNotesEl.textContent = notes;
            apkNotesEl.hidden = !notes;
          }
          const pct = Math.min(100, Math.max(0, Math.round(Number(appUp.downloadProgress || 0))));
          const downloading = Boolean(appUp.isDownloading);
          if (apkDlBtn) {
            apkDlBtn.disabled = downloading;
            apkDlBtn.textContent = downloading
              ? "Đang tải bản App mới (" + pct + "%)..."
              : "Cập nhật phiên bản App mới (" + appUp.availableVersion + ")";
          }
          if (apkProgWrap) apkProgWrap.hidden = !downloading && pct <= 0;
          if (apkProgFill) apkProgFill.style.width = pct + "%";
          if (apkProgLabel) apkProgLabel.textContent = pct + "%";
        } else {
          apkAvailBox.hidden = true;
        }
      } else {
        apkStatusEl.textContent = "Đang dùng phiên bản APK hiện tại";
        apkAvailBox.hidden = true;
      }
    }

    const checkBtn = document.getElementById("btn-ota-check");
    if (checkBtn) {
      const checking = Boolean((ota && ota.isChecking) || (appUp && appUp.isChecking));
      checkBtn.disabled = checking;
      checkBtn.textContent = checking ? "Đang kiểm tra..." : "Kiểm tra cập nhật";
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

    const safeThumb = getSafeImageUrl(p.thumbnail);
    if (safeThumb) {
      miniThumb.src = safeThumb;
      npThumb.src = safeThumb;
      miniThumb.hidden = false;
      miniFallback.hidden = true;
      npThumb.hidden = false;
      npFallback.hidden = true;
      applyDynamicBackdrop(p.thumbnail);
    } else {
      miniThumb.hidden = true;
      miniFallback.hidden = false;
      npThumb.hidden = true;
      npFallback.hidden = false;
    }

    const playing = Boolean(p.isPlaying);
    mini.classList.toggle("is-playing", playing);
    npSheet.classList.toggle("is-playing", playing);
    const miniPlayBtn = document.getElementById("mini-play-btn");
    const npPlayBtn = document.getElementById("np-play-btn");
    miniPlayBtn.classList.toggle("is-playing", playing);
    npPlayBtn.classList.toggle("is-playing", playing);
    miniPlayBtn.setAttribute("aria-pressed", playing ? "true" : "false");
    npPlayBtn.setAttribute("aria-pressed", playing ? "true" : "false");

    document.getElementById("np-title").textContent = p.title;
    document.getElementById("np-artist").textContent = p.artist;
    document.getElementById("np-codec-pill").textContent = p.codecLabel || (p.isOffline ? "109 HZ · OFFLINE" : "STREAM");
    const listeningLabel = document.getElementById("np-listening-label");
    listeningLabel.textContent = p.isPlaying
      ? (p.isOffline ? "Đang phát · Có thể nghe ngoại tuyến" : "Đang phát · Phát trực tuyến")
      : (p.isOffline ? "Đã lưu trên thiết bị · Sẵn sàng nghe offline" : "Đang tạm dừng");
    document.getElementById("np-listening-status").classList.toggle("is-playing", Boolean(p.isPlaying));

    const npFavBtn = document.getElementById("np-fav-btn");
    npFavBtn.classList.toggle("is-fav", Boolean(p.isFavorite));
    npFavBtn.setAttribute("aria-pressed", p.isFavorite ? "true" : "false");

    const qCount = (s.queue || []).length;
    document.getElementById("btn-np-queue").textContent = qCount > 0 ? "Hàng đợi (" + qCount + ")" : "Hàng đợi";
    document.getElementById("np-queue-count").textContent = String(qCount);

    const pct = p.durationMs > 0 ? Math.min(100, (p.positionMs / p.durationMs) * 100) : 0;
    document.getElementById("mini-progress-line").style.width = pct.toFixed(1) + "%";

    if (!uiState.isSeeking) {
      document.getElementById("np-seek").value = Math.round(pct * 10);
      document.documentElement.style.setProperty("--seek-pct", pct.toFixed(1) + "%");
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
  function openThemeModal() {
    triggerHaptic("tick");
    openModal("Chọn bảng màu giao diện (15 Theme)", function (body) {
      renderThemeGrid(body);
    }, { isThemes: true });
  }
  document.getElementById("btn-open-themes").addEventListener("click", openThemeModal);
  document.getElementById("btn-all-themes").addEventListener("click", openThemeModal);

  const btnSettings = document.getElementById("btn-open-settings");
  if (btnSettings) {
    btnSettings.addEventListener("click", function () {
      triggerHaptic("tick");
      switchTab(uiState.activeTab === "settings" ? (uiState.prevTab || "home") : "settings");
    });
  }
  const btnSettingsBack = document.getElementById("btn-settings-back");
  if (btnSettingsBack) {
    btnSettingsBack.addEventListener("click", function () {
      switchTab(uiState.prevTab || "home");
    });
  }
  const btnLogoMenu = document.getElementById("btn-logo-menu");
  if (btnLogoMenu) {
    btnLogoMenu.addEventListener("click", function () {
      triggerHaptic("tick");
      openModal("109 Hz Studio · Chức năng nhanh", function (body) {
        [
          {
            label: "⚙️ Cài đặt Âm thanh, Equalizer & Crossfade",
            fn: function () { switchTab("settings"); }
          },
          {
            label: "📊 109 Hz Wrapped (Thống kê nghe nhạc)",
            fn: function () {
              switchTab("settings");
              setTimeout(function () {
                const el = document.getElementById("wrapped-card");
                if (el) el.scrollIntoView({ behavior: "smooth", block: "start" });
              }, 60);
            }
          },
          {
            label: "🎨 Chọn Giao diện Màu (15 Theme)",
            fn: function () { openThemeModal(); }
          },
          {
            label: "➕ Tạo Playlist cá nhân mới",
            fn: function () { promptCreatePlaylist(); }
          },
          {
            label: "🔄 Kiểm tra cập nhật ứng dụng & giao diện OTA",
            fn: function () {
              if (bridge()) {
                bridge().checkAndApplyOta();
                if (typeof bridge().checkNativeAppUpdate === "function") {
                  bridge().checkNativeAppUpdate();
                }
              }
            }
          }
        ].forEach(function (item) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "modal-action";
          b.textContent = item.label;
          b.addEventListener("click", function () {
            closeModal();
            item.fn();
          });
          body.appendChild(b);
        });
      });
    });
  }

  const BRAND_STORAGE_KEY = "hz109_custom_brand_v1";

  const ANDROID_LAUNCHER_PRESETS = [
    {
      id: "default",
      name: "109 Hz",
      edition: "Obsidian Gold",
      bgStart: "#07070B",
      bgEnd: "#221A12",
      ring: "rgba(223,183,133,0.28)",
      primary: "#FAE8C8",
      secondary: "#DFB785",
      deep: "#A8793A",
      jewel: "#E86A58"
    },
    {
      id: "emerald",
      name: "Aura Hi-Fi",
      edition: "Midnight Emerald",
      bgStart: "#04130D",
      bgEnd: "#0D3826",
      ring: "rgba(152,227,189,0.3)",
      primary: "#D8F7E6",
      secondary: "#7AD8A8",
      deep: "#3E9C6E",
      jewel: "#E5C07B"
    },
    {
      id: "crimson",
      name: "Velvet Audio",
      edition: "Royal Crimson",
      bgStart: "#160509",
      bgEnd: "#3E0E1A",
      ring: "rgba(242,193,178,0.28)",
      primary: "#FBE3DB",
      secondary: "#E2A496",
      deep: "#A85D55",
      jewel: "#F5D28C"
    },
    {
      id: "platinum",
      name: "Monolith",
      edition: "Pure Platinum",
      bgStart: "#0D0F14",
      bgEnd: "#232834",
      ring: "rgba(205,216,232,0.3)",
      primary: "#F3F7FC",
      secondary: "#B8C4D6",
      deep: "#79879C",
      jewel: "#7CC4FA"
    },
    {
      id: "cobalt",
      name: "Nocturne",
      edition: "Deep Cobalt",
      bgStart: "#050B18",
      bgEnd: "#11254A",
      ring: "rgba(147,197,253,0.3)",
      primary: "#E0F0FF",
      secondary: "#6FA8F5",
      deep: "#3569B8",
      jewel: "#F4C97A"
    }
  ];

  function renderLuxuryPrismSvg(palette, size, uid, includeBg) {
    const p = palette || ANDROID_LAUNCHER_PRESETS[0];
    const gid = "lp_" + uid;
    const bgId = "lbg_" + uid;
    const bgRect = includeBg
      ? '<rect x="1" y="1" width="46" height="46" rx="12" fill="url(#' + bgId + ')" stroke="' + p.ring + '" stroke-width="1"/>' +
        '<circle cx="24" cy="24" r="19" stroke="' + p.ring + '" stroke-width="0.9"/>' +
        '<circle cx="24" cy="24" r="15" stroke="' + p.ring + '" stroke-opacity="0.55" stroke-width="0.7" stroke-dasharray="3 3"/>'
      : '<circle cx="24" cy="24" r="20" stroke="currentColor" stroke-opacity="0.22" stroke-width="1.2"/>';
    return (
      '<svg viewBox="0 0 48 48" width="' + size + '" height="' + size + '" fill="none" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">' +
      "<defs>" +
      '<linearGradient id="' + gid + '" x1="12" y1="8" x2="36" y2="40" gradientUnits="userSpaceOnUse">' +
      '<stop offset="0%" stop-color="' + p.primary + '"/>' +
      '<stop offset="52%" stop-color="' + p.secondary + '"/>' +
      '<stop offset="100%" stop-color="' + p.deep + '"/>' +
      "</linearGradient>" +
      (includeBg
        ? '<radialGradient id="' + bgId + '" cx="30%" cy="22%" r="85%"><stop offset="0%" stop-color="' + p.bgEnd + '"/><stop offset="100%" stop-color="' + p.bgStart + '"/></radialGradient>'
        : "") +
      "</defs>" +
      bgRect +
      '<path d="M9.5 29.5A16 16 0 0 1 35 12.2" stroke="url(#' + gid + ')" stroke-width="1.7" stroke-linecap="round"/>' +
      '<path d="M24 8.5L36.5 34.5L24 29.2L11.5 34.5L24 8.5Z" fill="url(#' + gid + ')" fill-opacity="0.22" stroke="url(#' + gid + ')" stroke-width="2" stroke-linejoin="round"/>' +
      '<path d="M24 8.5V29.2" stroke="' + p.primary + '" stroke-width="1.4" stroke-linecap="round"/>' +
      '<circle cx="24" cy="22.5" r="2.7" fill="' + p.jewel + '" stroke="' + p.primary + '" stroke-width="1"/>' +
      "</svg>"
    );
  }

  const BRAND_PRESET_ICONS = [
    {
      id: "prism",
      label: "Prism Hi-Fi",
      svg: renderLuxuryPrismSvg(ANDROID_LAUNCHER_PRESETS[0], 22, "studio_prism", false)
    },
    {
      id: "wave",
      label: "Sóng âm",
      svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor"><rect x="3" y="9" width="2.5" height="6" rx="1.25"/><rect x="7.5" y="5" width="2.5" height="14" rx="1.25"/><rect x="12" y="2.5" width="2.5" height="19" rx="1.25"/><rect x="16.5" y="6.5" width="2.5" height="11" rx="1.25"/><rect x="21" y="9.5" width="2.5" height="5" rx="1.25"/></svg>'
    },
    {
      id: "vinyl",
      label: "Đĩa Vinyl",
      svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.5" fill="currentColor"/><path d="M12 6a6 6 0 0 1 6 6"/></svg>'
    },
    {
      id: "headphone",
      label: "Tai nghe",
      svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 18v-6a9 9 0 0 1 18 0v6"/><path d="M21 19a2 2 0 0 1-2 2h-1a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2h3zM3 19a2 2 0 0 0 2 2h1a2 2 0 0 0 2-2v-3a2 2 0 0 0-2-2H3z"/></svg>'
    },
    {
      id: "note",
      label: "Nốt nhạc",
      svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>'
    },
    {
      id: "bolt",
      label: "Tia sét",
      svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="currentColor"><path d="M13 2L4 14h7l-1 8 9-12h-7l1-8z"/></svg>'
    },
    {
      id: "diamond",
      label: "Kim cương",
      svg: '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linejoin="round"><path d="M6 3h12l4 6-10 12L2 9l4-6z"/><path d="M2 9h20"/></svg>'
    }
  ];

  function loadCustomBrand() {
    try {
      const raw = localStorage.getItem(BRAND_STORAGE_KEY);
      const parsed = raw ? JSON.parse(raw) : null;
      if (parsed && typeof parsed === "object") return parsed;
    } catch (_) {}
    return { name: "109 Hz", subtitle: "Studio · Chạm để mở Menu", iconId: "prism", customImage: "" };
  }

  function applyCustomBrand(brand) {
    const b = brand || loadCustomBrand();
    const name = String(b.name || "109 Hz").trim() || "109 Hz";
    const subtitle = String(b.subtitle || "Studio · Chạm để mở Menu").trim() || "Studio · Chạm để mở Menu";
    const titleEl = document.querySelector(".app-title");
    if (titleEl) {
      titleEl.innerHTML = "";
      titleEl.appendChild(document.createTextNode(name + " "));
      const caret = document.createElement("span");
      caret.className = "logo-caret";
      caret.setAttribute("aria-hidden", "true");
      caret.textContent = "▾";
      titleEl.appendChild(caret);
    }
    const subEl = document.querySelector(".app-subtitle");
    if (subEl) subEl.textContent = subtitle;
    document.title = name;
    const badgeEl = document.querySelector(".logo-badge");
    if (badgeEl) {
      if (b.customImage && String(b.customImage).startsWith("data:image/")) {
        badgeEl.innerHTML = "";
        const img = document.createElement("img");
        img.src = b.customImage;
        img.alt = name;
        img.className = "logo-custom-img";
        badgeEl.appendChild(img);
      } else {
        const preset = BRAND_PRESET_ICONS.find(function (p) { return p.id === b.iconId; }) || BRAND_PRESET_ICONS[0];
        badgeEl.innerHTML = preset.svg;
      }
    }
  }

  function getActiveLauncherPresetId() {
    if (uiState.optimisticLauncherPreset) return uiState.optimisticLauncherPreset;
    if (uiState.native && uiState.native.launcherPreset) return uiState.native.launcherPreset;
    return "default";
  }

  function syncBrandLauncherPresetCards() {
    const activeId = getActiveLauncherPresetId();
    modalBody.querySelectorAll(".launcher-preset-card").forEach(function (card) {
      const active = card.dataset.launcherPreset === activeId;
      card.classList.toggle("is-active", active);
      card.setAttribute("aria-pressed", active ? "true" : "false");
      const badge = card.querySelector(".launcher-active-badge");
      if (badge) badge.hidden = !active;
    });
  }

  function openBrandCustomizeModal() {
    const cur = loadCustomBrand();
    let selectedIconId = cur.iconId || "prism";
    let customImage = cur.customImage || "";

    openModal("Studio Biểu tượng & Thương hiệu App", function (body) {
      const wrap = document.createElement("div");
      wrap.className = "brand-editor brand-studio-scroll";

      // Section 1: Real Android Launcher Icon & Name Presets
      const sec1 = document.createElement("div");
      sec1.className = "brand-section";
      const sec1Kicker = document.createElement("p");
      sec1Kicker.className = "kicker";
      sec1Kicker.textContent = "MÀN HÌNH CHÍNH ANDROID · 5 PHIÊN BẢN CAO CẤP";
      const sec1Title = document.createElement("h4");
      sec1Title.className = "brand-section-title";
      sec1Title.textContent = "Đổi Icon & Tên ngoài màn hình chính Android";
      const sec1Desc = document.createElement("p");
      sec1Desc.className = "brand-section-desc";
      sec1Desc.textContent = "Chạm phiên bản để áp dụng ngay biểu tượng và tên app thật ngoài Launcher Android.";

      const presetGrid = document.createElement("div");
      presetGrid.className = "launcher-preset-grid";
      presetGrid.id = "launcher-preset-grid";

      ANDROID_LAUNCHER_PRESETS.forEach(function (preset) {
        const card = document.createElement("button");
        card.type = "button";
        card.className = "launcher-preset-card";
        card.dataset.launcherPreset = preset.id;
        card.innerHTML =
          '<div class="launcher-preset-icon">' + renderLuxuryPrismSvg(preset, 44, "card_" + preset.id, true) + "</div>" +
          '<div class="launcher-preset-meta">' +
          "<strong></strong>" +
          "<span></span>" +
          "</div>" +
          '<span class="launcher-active-badge" hidden>Đang dùng</span>';
        card.querySelector("strong").textContent = preset.name;
        card.querySelector("span").textContent = preset.edition;
        card.addEventListener("click", function () {
          triggerHaptic("confirm");
          if (bridge() && typeof bridge().setLauncherIconPreset === "function") {
            uiState.optimisticLauncherPreset = preset.id;
            bridge().setLauncherIconPreset(preset.id);
            syncBrandLauncherPresetCards();
            showToast("Đã chọn biểu tượng " + preset.name + " (" + preset.edition + ").");
          } else {
            showToast("Tính năng đổi icon màn hình chính cần APK 3.5.0 trở lên.");
          }
        });
        presetGrid.appendChild(card);
      });

      sec1.appendChild(sec1Kicker);
      sec1.appendChild(sec1Title);
      sec1.appendChild(sec1Desc);
      sec1.appendChild(presetGrid);

      // Section 2: Custom Name & Photo (In-App + Pin Custom Android Home Shortcut)
      const sec2 = document.createElement("div");
      sec2.className = "brand-section";
      const sec2Kicker = document.createElement("p");
      sec2Kicker.className = "kicker";
      sec2Kicker.textContent = "CÁ NHÂN HÓA TỰ DO · TRONG APP & GHIM LỐI TẮT";
      const sec2Title = document.createElement("h4");
      sec2Title.className = "brand-section-title";
      sec2Title.textContent = "Tên & Ảnh tự chọn (Trong App + Ghim màn hình chính)";

      const nameLabel = document.createElement("label");
      nameLabel.className = "brand-field-label";
      nameLabel.textContent = "Tên ứng dụng";
      const nameInput = document.createElement("input");
      nameInput.type = "text";
      nameInput.className = "text-input";
      nameInput.id = "brand-name-input";
      nameInput.maxLength = 28;
      nameInput.value = cur.name || "109 Hz";
      nameInput.placeholder = "VD: 109 Hz, Studio của tôi...";

      const subLabel = document.createElement("label");
      subLabel.className = "brand-field-label";
      subLabel.textContent = "Phụ đề dưới tên";
      const subInput = document.createElement("input");
      subInput.type = "text";
      subInput.className = "text-input";
      subInput.id = "brand-subtitle-input";
      subInput.maxLength = 42;
      subInput.value = cur.subtitle || "Studio · Chạm để mở Menu";

      const iconLabel = document.createElement("div");
      iconLabel.className = "brand-field-label";
      iconLabel.textContent = "Chọn biểu tượng Studio trong App";
      const grid = document.createElement("div");
      grid.className = "brand-icon-grid";

      function refreshGrid() {
        grid.querySelectorAll(".brand-icon-chip").forEach(function (btn) {
          btn.classList.toggle("is-active", !customImage && btn.dataset.iconId === selectedIconId);
        });
      }

      BRAND_PRESET_ICONS.forEach(function (preset) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "brand-icon-chip";
        btn.dataset.iconId = preset.id;
        btn.innerHTML = '<span class="brand-icon-preview">' + preset.svg + "</span><span>" + preset.label + "</span>";
        btn.addEventListener("click", function () {
          selectedIconId = preset.id;
          customImage = "";
          refreshGrid();
          triggerHaptic("tick");
        });
        grid.appendChild(btn);
      });
      refreshGrid();

      const uploadRow = document.createElement("div");
      uploadRow.className = "brand-upload-row";
      const fileInp = document.createElement("input");
      fileInp.type = "file";
      fileInp.accept = "image/*";
      fileInp.hidden = true;
      const uploadBtn = document.createElement("button");
      uploadBtn.type = "button";
      uploadBtn.className = "btn-surface";
      uploadBtn.textContent = "🖼️ Chọn ảnh từ máy";
      uploadBtn.addEventListener("click", function () { fileInp.click(); });
      fileInp.addEventListener("change", function () {
        const file = fileInp.files && fileInp.files[0];
        if (!file) return;
        const reader = new FileReader();
        reader.onload = function () {
          const img = new Image();
          img.onload = function () {
            const canvas = document.createElement("canvas");
            canvas.width = 128;
            canvas.height = 128;
            const ctx = canvas.getContext("2d");
            const size = Math.min(img.width, img.height);
            const sx = (img.width - size) / 2;
            const sy = (img.height - size) / 2;
            ctx.drawImage(img, sx, sy, size, size, 0, 0, 128, 128);
            customImage = canvas.toDataURL("image/png");
            refreshGrid();
            showToast("Đã chọn ảnh biểu tượng mới.");
          };
          img.src = String(reader.result || "");
        };
        reader.readAsDataURL(file);
      });
      uploadRow.appendChild(fileInp);
      uploadRow.appendChild(uploadBtn);

      const pinBtn = document.createElement("button");
      pinBtn.type = "button";
      pinBtn.className = "btn-surface btn-full brand-pin-btn";
      pinBtn.id = "btn-pin-home-shortcut";
      pinBtn.textContent = "📌 Ghim ra màn hình chính Android";
      pinBtn.addEventListener("click", function () {
        const shortcutName = nameInput.value.trim() || "109 Hz";
        triggerHaptic("confirm");
        if (bridge() && typeof bridge().pinCustomHomeShortcut === "function") {
          bridge().pinCustomHomeShortcut(shortcutName, customImage || "");
        } else {
          showToast("Tính năng ghim icon tự chọn cần APK phiên bản 3.5.0 trở lên.");
        }
      });

      const actionsRow = document.createElement("div");
      actionsRow.className = "brand-actions-row";
      const resetBtn = document.createElement("button");
      resetBtn.type = "button";
      resetBtn.className = "btn-surface";
      resetBtn.textContent = "Mặc định";
      resetBtn.addEventListener("click", function () {
        try { localStorage.removeItem(BRAND_STORAGE_KEY); } catch (_) {}
        applyCustomBrand();
        closeModal();
        showToast("Đã khôi phục tên & biểu tượng mặc định.");
      });

      const saveBtn = document.createElement("button");
      saveBtn.type = "button";
      saveBtn.className = "btn-gold";
      saveBtn.id = "btn-save-brand";
      saveBtn.textContent = "Lưu thay đổi";
      saveBtn.addEventListener("click", function () {
        const next = {
          name: nameInput.value.trim() || "109 Hz",
          subtitle: subInput.value.trim() || "Studio · Chạm để mở Menu",
          iconId: selectedIconId,
          customImage: customImage
        };
        try { localStorage.setItem(BRAND_STORAGE_KEY, JSON.stringify(next)); } catch (_) {}
        applyCustomBrand(next);
        closeModal();
        triggerHaptic("confirm");
        showToast("Đã cập nhật tên & biểu tượng App.");
      });

      actionsRow.appendChild(resetBtn);
      actionsRow.appendChild(saveBtn);

      sec2.appendChild(sec2Kicker);
      sec2.appendChild(sec2Title);
      sec2.appendChild(nameLabel);
      sec2.appendChild(nameInput);
      sec2.appendChild(subLabel);
      sec2.appendChild(subInput);
      sec2.appendChild(iconLabel);
      sec2.appendChild(grid);
      sec2.appendChild(uploadRow);
      sec2.appendChild(pinBtn);
      sec2.appendChild(actionsRow);

      wrap.appendChild(sec1);
      wrap.appendChild(sec2);
      body.appendChild(wrap);
      syncBrandLauncherPresetCards();
    }, { isBrand: true });
  }

  try {
    applyTheme(localStorage.getItem("109hz_theme") || "obsidian-gold", false);
  } catch (e) {
    applyTheme("obsidian-gold", false);
  }

  document.querySelectorAll(".filter-chip").forEach(function (chip) {
    chip.addEventListener("click", function () {
      const nextFilter = chip.dataset.filter || "all";
      if (uiState.multiSelectMode && nextFilter !== uiState.libraryFilter) {
        exitMultiSelectMode(false);
      }
      uiState.libraryFilter = nextFilter;
      document.querySelectorAll(".filter-chip").forEach(function (c) {
        c.classList.toggle("is-active", c === chip);
      });
      triggerHaptic("tick");
      if (uiState.native) {
        renderSyncBanner(uiState.native);
        renderOfflineLibraryHeader(uiState.native);
        renderTracks(uiState.native);
      }
    });
  });

  function playOfflineDownloads(shuffle) {
    const s = uiState.native;
    if (!bridge() || !s) return;
    triggerHaptic("confirm");
    if (typeof bridge().playDownloadedTracks === "function") {
      bridge().playDownloadedTracks(null, Boolean(shuffle));
      return;
    }
    const list = getDownloadedTracksList(s);
    if (s.activePlaylistId) {
      bridge().playAll(s.activePlaylistId, Boolean(shuffle));
    } else if (list.length > 0) {
      bridge().playTrack(list[0].id, list[0].playlistId);
    }
  }

  const btnOfflinePlayAll = document.getElementById("btn-offline-play-all");
  if (btnOfflinePlayAll) {
    btnOfflinePlayAll.addEventListener("click", function () { playOfflineDownloads(false); });
  }
  const btnOfflineShuffle = document.getElementById("btn-offline-shuffle");
  if (btnOfflineShuffle) {
    btnOfflineShuffle.addEventListener("click", function () { playOfflineDownloads(true); });
  }

  const btnMultiSelect = document.getElementById("btn-multi-select");
  if (btnMultiSelect) {
    btnMultiSelect.addEventListener("click", function () {
      triggerHaptic("tick");
      if (uiState.multiSelectMode) {
        exitMultiSelectMode(true);
      } else {
        uiState.multiSelectMode = true;
        uiState.selectedTrackIds.clear();
        if (uiState.native) renderTracks(uiState.native);
      }
    });
  }

  const btnBulkCancel = document.getElementById("btn-bulk-cancel");
  if (btnBulkCancel) {
    btnBulkCancel.addEventListener("click", function () {
      triggerHaptic("tick");
      exitMultiSelectMode(true);
    });
  }

  const btnBulkSelectAll = document.getElementById("btn-bulk-select-all");
  if (btnBulkSelectAll) {
    btnBulkSelectAll.addEventListener("click", function () {
      triggerHaptic("tick");
      const list = virtualTracksRef || [];
      const allSelected = list.length > 0 && list.every(function (t) { return uiState.selectedTrackIds.has(t.id); });
      uiState.selectedTrackIds.clear();
      if (!allSelected) {
        list.forEach(function (t) { uiState.selectedTrackIds.add(t.id); });
      }
      if (uiState.native) renderTracks(uiState.native);
    });
  }

  function getOrderedSelectedTrackIds() {
    const ordered = [];
    const seen = new Set();
    (virtualTracksRef || []).forEach(function (t) {
      if (uiState.selectedTrackIds.has(t.id) && !seen.has(t.id)) {
        seen.add(t.id);
        ordered.push(t.id);
      }
    });
    uiState.selectedTrackIds.forEach(function (id) {
      if (!seen.has(id)) {
        seen.add(id);
        ordered.push(id);
      }
    });
    return ordered;
  }

  const btnBulkRestoreOff = document.getElementById("btn-bulk-restore-offline");
  if (btnBulkRestoreOff) {
    btnBulkRestoreOff.addEventListener("click", function () {
      const ids = getOrderedSelectedTrackIds();
      if (!ids.length) return;
      triggerHaptic("confirm");
      if (bridge()) {
        if (typeof bridge().restoreRemovedOfflineTracks === "function") {
          bridge().restoreRemovedOfflineTracks(JSON.stringify(ids));
        } else {
          ids.forEach(function (id) { bridge().recacheTrack(id); });
        }
      }
      exitMultiSelectMode(true);
    });
  }

  const btnBulkDelRemoved = document.getElementById("btn-bulk-delete-removed");
  if (btnBulkDelRemoved) {
    btnBulkDelRemoved.addEventListener("click", function () {
      const ids = getOrderedSelectedTrackIds();
      if (!ids.length) return;
      openModal("Xóa hẳn " + ids.length + " bài khỏi Đã xóa offline?", function (body) {
        const confirmBtn = document.createElement("button");
        confirmBtn.type = "button";
        confirmBtn.className = "modal-action is-danger";
        confirmBtn.textContent = "Xác nhận xóa hẳn (" + ids.length + ")";
        confirmBtn.addEventListener("click", function () {
          closeModal();
          if (bridge() && typeof bridge().permanentlyDeleteRemovedOffline === "function") {
            bridge().permanentlyDeleteRemovedOffline(JSON.stringify(ids));
          }
          exitMultiSelectMode(true);
        });
        body.appendChild(confirmBtn);
      });
    });
  }

  const btnBulkAddQueue = document.getElementById("btn-bulk-add-queue");
  if (btnBulkAddQueue) {
    btnBulkAddQueue.addEventListener("click", function () {
      const ids = getOrderedSelectedTrackIds();
      if (!ids.length) return;
      triggerHaptic("confirm");
      if (bridge()) {
        if (typeof bridge().addTracksToQueue === "function") {
          bridge().addTracksToQueue(JSON.stringify(ids));
        } else if (typeof bridge().addToQueue === "function") {
          ids.forEach(function (id) { bridge().addToQueue(id); });
        } else {
          showToast("Cập nhật bản App mới nhất để thêm nhiều bài vào hàng đợi.");
        }
      }
      exitMultiSelectMode(true);
    });
  }

  const btnBulkAddPl = document.getElementById("btn-bulk-add-playlist");
  if (btnBulkAddPl) {
    btnBulkAddPl.addEventListener("click", function () {
      const ids = getOrderedSelectedTrackIds();
      if (!ids.length) return;
      openChoosePlaylistModal(ids.length + " bài đã chọn", function (targetPlId) {
        if (bridge()) {
          if (typeof bridge().addTracksToPlaylist === "function") {
            bridge().addTracksToPlaylist(JSON.stringify(ids), targetPlId);
          } else if (typeof bridge().addTrackToPlaylist === "function") {
            ids.forEach(function (id) { bridge().addTrackToPlaylist(id, targetPlId); });
          }
        }
        exitMultiSelectMode(true);
      });
    });
  }

  const btnBulkRemPl = document.getElementById("btn-bulk-remove-playlist");
  if (btnBulkRemPl) {
    btnBulkRemPl.addEventListener("click", function () {
      const ids = Array.from(uiState.selectedTrackIds);
      if (!ids.length) return;
      openModal("Xóa " + ids.length + " bài khỏi playlist?", function (body) {
        const note = document.createElement("p");
        note.className = "card-desc";
        note.textContent = "Các bài hát đã chọn sẽ bị gỡ khỏi playlist hiện tại. File nhạc đã tải sẽ KHÔNG bị xóa khỏi mục Các nhạc đã tải.";
        const confirmBtn = document.createElement("button");
        confirmBtn.type = "button";
        confirmBtn.className = "modal-action is-danger";
        confirmBtn.id = "btn-confirm-bulk-action";
        confirmBtn.textContent = "Xác nhận xóa khỏi playlist (" + ids.length + ")";
        confirmBtn.addEventListener("click", function () {
          closeModal();
          if (bridge()) {
            if (typeof bridge().removeTracksFromPlaylist === "function") {
              bridge().removeTracksFromPlaylist(JSON.stringify(ids));
            } else if (typeof bridge().removeTrackFromPlaylist === "function") {
              ids.forEach(function (id) { bridge().removeTrackFromPlaylist(id); });
            }
          }
          exitMultiSelectMode(true);
        });
        body.appendChild(note);
        body.appendChild(confirmBtn);
      });
    });
  }

  const btnBulkRemCache = document.getElementById("btn-bulk-remove-cache");
  if (btnBulkRemCache) {
    btnBulkRemCache.addEventListener("click", function () {
      const ids = Array.from(uiState.selectedTrackIds);
      if (!ids.length) return;
      openModal("Xóa file offline của " + ids.length + " bài?", function (body) {
        const note = document.createElement("p");
        note.className = "card-desc";
        note.textContent = "File âm thanh offline của các bài đã chọn sẽ bị xóa khỏi bộ nhớ thiết bị. Danh sách bài trong playlist vẫn được giữ lại.";
        const confirmBtn = document.createElement("button");
        confirmBtn.type = "button";
        confirmBtn.className = "modal-action is-danger";
        confirmBtn.id = "btn-confirm-bulk-action";
        confirmBtn.textContent = "Xác nhận xóa file offline (" + ids.length + ")";
        confirmBtn.addEventListener("click", function () {
          closeModal();
          if (bridge()) {
            if (typeof bridge().removeTracksCache === "function") {
              bridge().removeTracksCache(JSON.stringify(ids));
            } else if (typeof bridge().removeTrackCache === "function") {
              ids.forEach(function (id) { bridge().removeTrackCache(id); });
            }
          }
          exitMultiSelectMode(true);
        });
        body.appendChild(note);
        body.appendChild(confirmBtn);
      });
    });
  }

  const btnBulkDelDl = document.getElementById("btn-bulk-delete-downloaded");
  if (btnBulkDelDl) {
    btnBulkDelDl.addEventListener("click", function () {
      const selectedIds = Array.from(uiState.selectedTrackIds);
      if (!selectedIds.length) return;
      const trackById = new Map();
      (virtualTracksRef || []).forEach(function (t) { trackById.set(t.id, t); });
      const videoIds = [];
      const seenVid = new Set();
      selectedIds.forEach(function (id) {
        const tr = trackById.get(id);
        const vid = (tr && tr.videoId) || id;
        if (vid && !seenVid.has(vid)) {
          seenVid.add(vid);
          videoIds.push(vid);
        }
      });
      openModal("Xóa " + videoIds.length + " bài khỏi Các nhạc đã tải?", function (body) {
        const note = document.createElement("p");
        note.className = "card-desc";
        note.textContent = "Xóa vĩnh viễn file nhạc offline khỏi bộ nhớ máy để giải phóng dung lượng. Các bài hát liên quan trong playlist sẽ chuyển sang trạng thái chờ tải.";
        const confirmBtn = document.createElement("button");
        confirmBtn.type = "button";
        confirmBtn.className = "modal-action is-danger";
        confirmBtn.id = "btn-confirm-bulk-action";
        confirmBtn.textContent = "Xác nhận xóa nhạc đã tải (" + videoIds.length + ")";
        confirmBtn.addEventListener("click", function () {
          closeModal();
          if (bridge()) {
            if (typeof bridge().deleteDownloadedTracks === "function") {
              bridge().deleteDownloadedTracks(JSON.stringify(videoIds));
            } else if (typeof bridge().removeTrackCache === "function") {
              selectedIds.forEach(function (id) { bridge().removeTrackCache(id); });
            }
          }
          exitMultiSelectMode(true);
        });
        body.appendChild(note);
        body.appendChild(confirmBtn);
      });
    });
  }

  document.getElementById("track-search").addEventListener("input", function (e) {
    uiState.searchQuery = e.target.value;
    if (uiState.native) renderTracks(uiState.native);
  });

  document.getElementById("btn-play-all").addEventListener("click", function () {
    const s = uiState.native;
    if (!bridge() || !s) return;
    triggerHaptic("confirm");
    if (uiState.libraryFilter === "offline") {
      playOfflineDownloads(false);
    } else if (uiState.libraryFilter === "favorites" || uiState.libraryFilter === "history") {
      bridge().playCollection(uiState.libraryFilter, null, false);
    } else if (s.activePlaylistId) {
      bridge().playAll(s.activePlaylistId, false);
    }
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

  const urlInputEl = document.getElementById("url-input");
  function submitImportLink() {
    const val = urlInputEl ? urlInputEl.value.trim() : "";
    if (!val) {
      showToast("Vui lòng dán đường link YouTube trước.");
      return;
    }
    if (urlInputEl) urlInputEl.blur();
    if (bridge()) {
      bridge().importLink(val);
      if (urlInputEl) urlInputEl.value = "";
    }
  }
  if (urlInputEl) {
    urlInputEl.addEventListener("keydown", function (e) {
      if (e.key === "Enter") {
        e.preventDefault();
        submitImportLink();
      }
    });
    urlInputEl.addEventListener("focus", function () {
      setTimeout(function () {
        urlInputEl.scrollIntoView({ behavior: "smooth", block: "center" });
      }, 240);
    });
  }
  document.getElementById("btn-import-link").addEventListener("click", submitImportLink);

  const otaDismissBtn = document.getElementById("btn-ota-banner-dismiss");
  if (otaDismissBtn) {
    otaDismissBtn.addEventListener("click", function () {
      uiState.otaBannerDismissed = true;
      const b = document.getElementById("ota-banner");
      if (b) b.hidden = true;
      syncLayoutOffsets();
    });
  }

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
      if (typeof bridge().checkNativeAppUpdate === "function") {
        bridge().checkNativeAppUpdate();
      }
    }
  });

  const btnApkDownload = document.getElementById("btn-apk-download");
  if (btnApkDownload) {
    btnApkDownload.addEventListener("click", function () {
      triggerHaptic("confirm");
      if (bridge() && typeof bridge().downloadAndInstallNativeUpdate === "function") {
        bridge().downloadAndInstallNativeUpdate();
      } else {
        showToast("Tính năng tự cập nhật APK yêu cầu phiên bản 3.5.0 trở lên.");
      }
    });
  }

  document.getElementById("btn-backup-export").addEventListener("click", function () {
    const b = bridge();
    const area = document.getElementById("library-backup-json");
    const payload = b && b.exportLibraryBackup ? b.exportLibraryBackup() : "";
    if (!payload) { showToast("Chưa thể tạo bản sao lưu lúc này."); return; }
    area.value = payload;
    area.focus();
    area.select();
    showToast("Đã tạo bản sao lưu. Hãy sao chép và lưu JSON an toàn.");
  });

  document.getElementById("btn-import-local-audio").addEventListener("click", function () {
    if (bridge() && bridge().pickLocalAudio) bridge().pickLocalAudio();
    else showToast("Nhập nhạc cục bộ hiện có trên Android.");
  });

  document.getElementById("btn-backup-restore").addEventListener("click", function () {
    const payload = document.getElementById("library-backup-json").value.trim();
    if (!payload) { showToast("Dán nội dung JSON sao lưu trước."); return; }
    if (bridge() && bridge().restoreLibraryBackup) bridge().restoreLibraryBackup(payload);
  });

  document.getElementById("btn-ota-banner-apply").addEventListener("click", function () {
    if (!bridge()) return;
    const banner = document.getElementById("ota-banner");
    if (banner && banner.dataset.updateMode === "apk" && typeof bridge().downloadAndInstallNativeUpdate === "function") {
      bridge().downloadAndInstallNativeUpdate();
    } else {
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
    const pct = Number(seekEl.value) / 10;
    document.documentElement.style.setProperty("--seek-pct", pct.toFixed(1) + "%");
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

  document.getElementById("np-fav-btn").addEventListener("click", function () {
    const s = uiState.native;
    if (bridge() && s && s.player && s.player.trackId) {
      triggerHaptic("confirm");
      bridge().toggleFavorite(s.player.trackId);
    }
  });

  function renderQueueBody(body, s, opts) {
    body.innerHTML = "";
    const queue = (s && s.queue) ? s.queue : [];
    if (!queue.length) {
      const empty = document.createElement("div");
      empty.className = "empty-box";
      empty.textContent = "Hàng đợi phát đang trống.";
      body.appendChild(empty);
      return;
    }

    const hint = document.createElement("p");
    hint.className = "drag-hint";
    hint.textContent = "Ấn giữ bài hát để kéo thả đổi thứ tự trong hàng đợi";
    body.appendChild(hint);

    const listWrap = document.createElement("div");
    listWrap.className = "queue-list";
    queue.forEach(function (item) {
      const row = document.createElement("div");
      row.className = "queue-row" + (item.isCurrent ? " is-current" : "");
      row.dataset.queueIndex = String(item.index);

      const handle = document.createElement("span");
      handle.className = "drag-handle";
      handle.setAttribute("aria-hidden", "true");
      handle.textContent = "⠿";

      const meta = document.createElement("button");
      meta.type = "button";
      meta.className = "queue-meta";
      meta.innerHTML = "<strong></strong><span></span>";
      meta.querySelector("strong").textContent = (item.isCurrent ? "▶ " : "") + item.title;
      meta.querySelector("span").textContent = item.artist + (item.isOffline ? " · Offline" : "");
      meta.addEventListener("click", function () {
        if (Date.now() - lastDragEndedAt < 350) return;
        if (bridge()) bridge().jumpToQueueIndex(item.index);
      });

      const actions = document.createElement("div");
      actions.className = "queue-actions";

      const rmBtn = document.createElement("button");
      rmBtn.type = "button";
      rmBtn.className = "queue-icon-btn";
      rmBtn.textContent = "×";
      rmBtn.disabled = queue.length <= 1;
      rmBtn.setAttribute("aria-label", "Xóa khỏi hàng đợi");
      rmBtn.addEventListener("click", function () {
        triggerHaptic("tick");
        if (bridge()) bridge().removeFromQueue(item.index);
      });

      actions.appendChild(rmBtn);
      row.appendChild(handle);
      row.appendChild(meta);
      row.appendChild(actions);
      listWrap.appendChild(row);
    });

    attachLongPressDragSort(listWrap, {
      itemSelector: ".queue-row",
      getIndex: function (row) {
        const val = Number(row.dataset.queueIndex);
        return Number.isInteger(val) ? val : -1;
      },
      isEnabled: function () {
        return queue.length > 1;
      },
      onReorder: function (fromIdx, toIdx) {
        if (bridge() && typeof bridge().moveQueueItem === "function") {
          bridge().moveQueueItem(fromIdx, toIdx);
        }
      }
    });

    body.appendChild(listWrap);

    if (opts && opts.scrollToCurrent) {
      requestAnimationFrame(function () {
        const activeRow = listWrap.querySelector(".queue-row.is-current");
        if (activeRow && typeof activeRow.scrollIntoView === "function") {
          activeRow.scrollIntoView({ behavior: "auto", block: "center" });
        }
      });
    }

    if (queue.length > 1) {
      const clearBtn = document.createElement("button");
      clearBtn.type = "button";
      clearBtn.className = "modal-action is-danger";
      clearBtn.textContent = "Dọn các bài chờ phía sau";
      clearBtn.addEventListener("click", function () {
        if (bridge()) bridge().clearUpcomingQueue();
      });
      body.appendChild(clearBtn);
    }
  }

  document.getElementById("btn-np-queue").addEventListener("click", function () {
    openModal("Hàng đợi phát", function (body) {
      renderQueueBody(body, uiState.native, { scrollToCurrent: true });
    }, { isQueue: true });
  });
  document.getElementById("btn-np-queue-inline").addEventListener("click", function () {
    openModal("Hàng đợi phát", function (body) {
      renderQueueBody(body, uiState.native, { scrollToCurrent: true });
    }, { isQueue: true });
  });

  // Swipe-horizontal on Mini-Player to skip Next / Prev; Swipe-down on Now Playing to close
  (function setupTouchGestures() {
    const miniTap = document.getElementById("mini-tap-area");
    let miniStartX = 0;
    let miniStartY = 0;
    miniTap.addEventListener("touchstart", function (e) {
      if (e.touches.length !== 1) return;
      miniStartX = e.touches[0].clientX;
      miniStartY = e.touches[0].clientY;
    }, { passive: true });
    miniTap.addEventListener("touchend", function (e) {
      if (!e.changedTouches.length) return;
      const dx = e.changedTouches[0].clientX - miniStartX;
      const dy = e.changedTouches[0].clientY - miniStartY;
      if (Math.abs(dx) > 56 && Math.abs(dx) > Math.abs(dy) * 1.4) {
        triggerHaptic("confirm");
        if (bridge()) {
          if (dx < 0) bridge().skipNext();
          else bridge().skipPrevious();
        }
      }
    }, { passive: true });

    let npStartY = 0;
    let npDragging = false;
    npSheet.addEventListener("touchstart", function (e) {
      if (!uiState.nowPlayingOpen || e.touches.length !== 1) return;
      if (e.target && e.target.tagName === "INPUT") return;
      npStartY = e.touches[0].clientY;
      npDragging = true;
      npSheet.style.transition = "none";
    }, { passive: true });
    npSheet.addEventListener("touchmove", function (e) {
      if (!npDragging || !e.touches.length) return;
      const dy = e.touches[0].clientY - npStartY;
      if (dy > 0) {
        npSheet.style.transform = "translateY(" + dy + "px)";
      }
    }, { passive: true });
    npSheet.addEventListener("touchend", function (e) {
      if (!npDragging) return;
      npDragging = false;
      npSheet.style.transition = "";
      npSheet.style.transform = "";
      const dy = e.changedTouches.length ? e.changedTouches[0].clientY - npStartY : 0;
      if (dy > 110) {
        setNowPlayingOpen(false);
      }
    }, { passive: true });
  })();

  const driveModeBtn = document.getElementById("btn-drive-mode");
  const savedDriveMode = localStorage.getItem("109hz-drive-mode") === "on";
  document.body.classList.toggle("drive-mode", savedDriveMode);
  driveModeBtn.setAttribute("aria-pressed", String(savedDriveMode));
  driveModeBtn.classList.toggle("is-active", savedDriveMode);
  driveModeBtn.addEventListener("click", function () {
    const enabled = !document.body.classList.contains("drive-mode");
    document.body.classList.toggle("drive-mode", enabled);
    driveModeBtn.setAttribute("aria-pressed", String(enabled));
    driveModeBtn.classList.toggle("is-active", enabled);
    localStorage.setItem("109hz-drive-mode", enabled ? "on" : "off");
    if (enabled) setNowPlayingOpen(true);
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

  // v3.0 Event Listeners: Home, Online Search, Custom Playlists, Crossfade & Synced Lyrics
  const btnCreatePl = document.getElementById("btn-create-playlist");
  if (btnCreatePl) btnCreatePl.addEventListener("click", promptCreatePlaylist);

  const btnRenamePl = document.getElementById("btn-rename-playlist");
  if (btnRenamePl) {
    btnRenamePl.addEventListener("click", function () {
      const activePl = uiState.native && (uiState.native.playlists || []).find(function (p) {
        return p.id === uiState.native.activePlaylistId;
      });
      if (!activePl) return;
      openModal("Đổi tên Playlist", function (body) {
        const inp = document.createElement("input");
        inp.type = "text";
        inp.className = "text-input";
        inp.value = activePl.title;
        const ok = document.createElement("button");
        ok.type = "button";
        ok.className = "btn-gold btn-full";
        ok.textContent = "Lưu tên mới";
        ok.addEventListener("click", function () {
          const v = inp.value.trim();
          if (!v) return;
          closeModal();
          if (bridge()) bridge().renamePlaylist(activePl.id, v);
        });
        body.appendChild(inp);
        body.appendChild(ok);
        setTimeout(function () { inp.focus(); inp.select(); }, 60);
      });
    });
  }

  const onlineInp = document.getElementById("online-search-input");
  const onlineBtn = document.getElementById("btn-online-search");
  function runOnlineSearch() {
    if (!onlineInp) return;
    const q = onlineInp.value.trim();
    if (!q) { showToast("Nhập tên bài hát hoặc ca sĩ để tìm."); return; }
    saveRecentSearch(q);
    onlineInp.blur();
    triggerHaptic("tick");
    if (bridge()) bridge().searchOnline(q);
    renderSearchSuggestions(uiState.native || {});
  }
  if (onlineBtn) onlineBtn.addEventListener("click", runOnlineSearch);
  if (onlineInp) {
    onlineInp.addEventListener("keydown", function (e) {
      if (e.key === "Enter") { e.preventDefault(); runOnlineSearch(); }
    });
    onlineInp.addEventListener("focus", function () {
      renderSearchSuggestions(uiState.native || {});
    });
    onlineInp.addEventListener("input", function () {
      const val = onlineInp.value.trim();
      if (suggestDebounceTimer) clearTimeout(suggestDebounceTimer);
      renderSearchSuggestions(uiState.native || {});
      if (!val) {
        if (bridge() && typeof bridge().clearSearchResults === "function") {
          bridge().clearSearchResults();
        }
        return;
      }
      suggestDebounceTimer = setTimeout(function () {
        if (bridge() && typeof bridge().fetchSearchSuggestions === "function") {
          bridge().fetchSearchSuggestions(val);
        }
      }, 200);
    });
  }

  const btnQuickMix = document.getElementById("btn-home-quick-mix");
  if (btnQuickMix) {
    btnQuickMix.addEventListener("click", function () {
      triggerHaptic("confirm");
      const pls = (uiState.native && uiState.native.playlists) ? uiState.native.playlists : [];
      if (pls.length > 0 && bridge()) {
        bridge().playAll(pls[0].id, true);
      } else {
        switchTab("add");
      }
    });
  }

  const btnHomeLibrary = document.getElementById("btn-home-library");
  if (btnHomeLibrary) {
    btnHomeLibrary.addEventListener("click", function () {
      triggerHaptic("tick");
      switchTab("library");
    });
  }

  const btnAllRecent = document.getElementById("btn-home-all-recent");
  if (btnAllRecent) {
    btnAllRecent.addEventListener("click", function () {
      uiState.libraryFilter = "history";
      document.querySelectorAll("#library-filters .filter-chip").forEach(function (c) {
        c.classList.toggle("is-active", c.dataset.filter === "history");
      });
      switchTab("library");
      if (uiState.native) renderTracks(uiState.native);
    });
  }

  const cfSlider = document.getElementById("crossfade-slider");
  if (cfSlider) {
    cfSlider.addEventListener("input", function (e) {
      const sec = Number(e.target.value);
      const val = document.getElementById("crossfade-val");
      if (val) val.textContent = sec > 0 ? sec + " giây" : "Tắt";
    });
    cfSlider.addEventListener("change", function (e) {
      if (bridge()) bridge().setCrossfadeSeconds(Number(e.target.value));
    });
  }

  if (window.AppI18n) {
    window.AppI18n.applyDomTranslations();
    document.querySelectorAll("[data-lang-btn]").forEach(function (btn) {
      btn.addEventListener("click", function () {
        const lang = btn.getAttribute("data-lang-btn");
        if (!lang) return;
        window.AppI18n.setLang(lang);
        if (uiState.native) renderHome(uiState.native);
        showToast(i18nT("lang_changed"));
      });
    });
  }

  // Boot: request native state or render dev-only preview state when opened locally in a browser
  const isDevPreview =
    window.__109HZ_DEV__ === true ||
    location.protocol === "file:" ||
    location.hostname === "localhost" ||
    location.hostname === "127.0.0.1";

  if (bridge()) {
    if (bridge().platform === "ios") {
      document.getElementById("android-local-library-card").hidden = true;
      document.getElementById("android-library-backup-card").hidden = true;
      const dspCard = document.getElementById("dsp-card");
      const npEqButton = document.getElementById("btn-np-eq");
      if (dspCard) dspCard.hidden = true;
      if (npEqButton) npEqButton.hidden = true;
    }
    bridge().requestState();
  } else if (isDevPreview) {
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
          cacheState: "CACHED",
          isFavorite: true,
          lastPlayedAt: 1734250000000,
          playCount: 4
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
          cacheState: "CACHED",
          isFavorite: false,
          lastPlayedAt: 1734240000000,
          playCount: 2
        }
      ],
      favorites: [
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
          cacheState: "CACHED",
          isFavorite: true
        }
      ],
      history: [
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
          cacheState: "CACHED",
          isFavorite: true
        }
      ],
      queue: [
        { index: 0, trackId: "t1", title: "Elegie", artist: "MCK", thumbnail: null, isOffline: true, isCurrent: true },
        { index: 1, trackId: "t2", title: "Chìm Sâu", artist: "MCK ft. Trung Trần", thumbnail: null, isOffline: true, isCurrent: false }
      ],
      currentQueueIndex: 0,
      sync: { isRunning: false, isPaused: false, completedCount: 30, totalCount: 30, currentTitle: "" },
      player: {
        trackId: "t1",
        playlistId: "PLG5bpInXG8Sc",
        title: "Elegie",
        artist: "MCK",
        thumbnail: null,
        codecLabel: "OPUS · 160 KBPS · PURE",
        isOffline: true,
        isFavorite: true,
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
        activeVersion: "3.5.0",
        availableVersion: null,
        availableNotes: "",
        isCustomBundleActive: false,
        isChecking: false,
        lastStatus: "Đang dùng giao diện gốc 3.5.0"
      },
      launcherPreset: "default",
      appUpdate: null,
      downloadedTracks: [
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
          cacheState: "CACHED",
          isFavorite: true,
          lastPlayedAt: 1734250000000,
          playCount: 4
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
          cacheState: "CACHED",
          isFavorite: false,
          lastPlayedAt: 1734240000000,
          playCount: 2
        }
      ]
    });
  }
})();
