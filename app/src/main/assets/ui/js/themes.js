(function (global) {
  "use strict";

  // Legacy theme ID aliases preserve user preferences after trademarked names were neutralized.
  const THEME_ID_ALIASES = {
    "spotify-emerald": "emerald-studio",
    "ytm-crimson": "crimson-oled",
    "apple-ruby": "ruby-velvet",
    "tidal-cyan": "cyan-hifi",
    "qobuz-sapphire": "sapphire-stage",
    "soundcloud-ember": "ember-warmth",
    "deezer-violet": "ultraviolet-flow",
    "amazon-teal": "abyssal-teal",
    "bandcamp-coastal": "coastal-slate",
    "apple-light": "alabaster-light"
  };

  // All palettes are tuned for WCAG AA contrast on primary/secondary/muted text and action buttons.
  const THEMES = [
    { id: "obsidian-gold", name: "109 Hz Deep Forest", source: "Signature · Rừng Đêm", bg: "#0b1210", surface: "#111b18", surface2: "#192722", text: "#eff7f2", text2: "#b4c5bb", text3: "#8ea397", accent: "#98e3bd", accentDeep: "#56bd8b", btnFg: "#08120d", light: false },
    { id: "emerald-studio", name: "Emerald Dark", source: "Studio Xanh Ngọc", bg: "#121212", surface: "#181818", surface2: "#242424", text: "#ffffff", text2: "#bcbcbc", text3: "#9e9e9e", accent: "#1db954", accentDeep: "#169c46", btnFg: "#041208", light: false },
    { id: "midnight-indigo", name: "Midnight Indigo", source: "Modern · Xanh Đêm", bg: "#090b16", surface: "#111528", surface2: "#1b213d", text: "#f2f4ff", text2: "#b3bce0", text3: "#8e99c4", accent: "#7c8cff", accentDeep: "#5a6bff", btnFg: "#070a18", light: false },
    { id: "crimson-oled", name: "Crimson OLED", source: "Đen Thuần · Đỏ Thẫm", bg: "#030303", surface: "#141414", surface2: "#212121", text: "#ffffff", text2: "#b5b5b5", text3: "#969696", accent: "#ff335c", accentDeep: "#cc0029", btnFg: "#ffffff", light: false },
    { id: "ruby-velvet", name: "Ruby Velvet", source: "Nhung Đỏ · Hiện Đại", bg: "#0f0c10", surface: "#1b161d", surface2: "#261f29", text: "#f9f7fa", text2: "#c2b8c7", text3: "#9d93a3", accent: "#fa243c", accentDeep: "#d61830", btnFg: "#ffffff", light: false },
    { id: "cyan-hifi", name: "Cyan HiFi", source: "OLED · Xanh Băng", bg: "#000000", surface: "#111417", surface2: "#1a2026", text: "#f5f9fc", text2: "#adc0cf", text3: "#8da1b2", accent: "#00f0ff", accentDeep: "#00b8c4", btnFg: "#001417", light: false },
    { id: "sapphire-stage", name: "Sapphire Stage", source: "Sân Khấu · Xanh Biển", bg: "#090f1a", surface: "#111a2b", surface2: "#19263d", text: "#f0f5ff", text2: "#adc1e0", text3: "#8ba3c9", accent: "#5a9bff", accentDeep: "#2b6ee0", btnFg: "#041126", light: false },
    { id: "nordic-slate", name: "Nordic Aurora", source: "Modern · Bắc Âu", bg: "#0d131a", surface: "#151e28", surface2: "#1f2b38", text: "#eef5fb", text2: "#b0c2d1", text3: "#8da2b5", accent: "#6ee7b7", accentDeep: "#34d399", btnFg: "#061913", light: false },
    { id: "ember-warmth", name: "Ember Studio", source: "Cam Ấm · Đêm", bg: "#111111", surface: "#1b1b1b", surface2: "#272422", text: "#f7f5f3", text2: "#bfb5ae", text3: "#9e948d", accent: "#ff621a", accentDeep: "#d44400", btnFg: "#140700", light: false },
    { id: "ultraviolet-flow", name: "Ultraviolet Flow", source: "Tím Neon · Trầm", bg: "#0f0c14", surface: "#181322", surface2: "#231c31", text: "#f6f2fc", text2: "#c2b7d9", text3: "#9e92b8", accent: "#b05cff", accentDeep: "#7b1fe0", btnFg: "#12061f", light: false },
    { id: "sunset-terracotta", name: "Sunset Terracotta", source: "Modern · Hoàng Hôn", bg: "#140e0c", surface: "#201714", surface2: "#2d211c", text: "#fcf6f2", text2: "#ccb8ae", text3: "#a89388", accent: "#f48c5b", accentDeep: "#d96b38", btnFg: "#1a0b05", light: false },
    { id: "abyssal-teal", name: "Abyssal Teal", source: "Xanh Đại Dương", bg: "#071316", surface: "#0e2025", surface2: "#152d34", text: "#eff9fb", text2: "#a7c6ce", text3: "#88aab3", accent: "#25d1da", accentDeep: "#14a7b0", btnFg: "#031518", light: false },
    { id: "sakura-velvet", name: "Sakura Velvet", source: "Modern · Hồng Khói", bg: "#120c10", surface: "#1d141a", surface2: "#291d25", text: "#fdf5fa", text2: "#cab4c2", text3: "#a68e9d", accent: "#f472b6", accentDeep: "#db2777", btnFg: "#1f0714", light: false },
    { id: "coastal-slate", name: "Coastal Indie", source: "Xanh Khói · Tối Giản", bg: "#0e1416", surface: "#161f22", surface2: "#1f2b2f", text: "#f2f7f8", text2: "#adc2c8", text3: "#8ea5ab", accent: "#74b3c4", accentDeep: "#477c8a", btnFg: "#061316", light: false },
    { id: "rose-gold-hires", name: "Rose Gold Hi-Res", source: "Đồng Ánh Kim", bg: "#100c0d", surface: "#1a1416", surface2: "#251c1f", text: "#fbf5f6", text2: "#c8b2b8", text3: "#a68f95", accent: "#e8aba2", accentDeep: "#c67c72", btnFg: "#170c0d", light: false },
    { id: "matcha-mist", name: "Matcha Mist", source: "Modern · Trà Xanh", bg: "#0e1410", surface: "#16201a", surface2: "#212e26", text: "#f2f8f3", text2: "#b4c7b8", text3: "#90a695", accent: "#a3e635", accentDeep: "#65a30d", btnFg: "#0d1604", light: false },
    { id: "amoled-mono", name: "AMOLED Pure Mono", source: "Đơn Sắc Tối Giản", bg: "#000000", surface: "#111111", surface2: "#1c1c1c", text: "#ffffff", text2: "#bababa", text3: "#999999", accent: "#f3f3f5", accentDeep: "#c8c8ce", btnFg: "#000000", light: false },
    { id: "cyberpunk-neon", name: "Neon Synthwave", source: "Night Drive · Rực Rỡ", bg: "#080612", surface: "#130e24", surface2: "#1e1636", text: "#fbf6ff", text2: "#c2b2de", text3: "#9f8ec0", accent: "#ff4da6", accentDeep: "#cc1972", btnFg: "#1a0410", light: false },
    { id: "alabaster-light", name: "Alabaster Light", source: "Sáng · Thanh Lịch", bg: "#f5f5f7", surface: "#ffffff", surface2: "#ebebf0", text: "#111116", text2: "#4a4a57", text3: "#5c5c6b", accent: "#d61830", accentDeep: "#b01226", btnFg: "#ffffff", light: true },
    { id: "arctic-frost", name: "Arctic Frost", source: "Modern · Sáng Mát", bg: "#f0f5fa", surface: "#ffffff", surface2: "#e2ebf4", text: "#0f172a", text2: "#415269", text3: "#52657d", accent: "#2563eb", accentDeep: "#1d4ed8", btnFg: "#ffffff", light: true },
    { id: "paper-warm", name: "Vinyl Paper Warm", source: "Sáng · Giấy Ấm", bg: "#f7f3eb", surface: "#fffdf8", surface2: "#efe7d8", text: "#1c1710", text2: "#52483b", text3: "#635747", accent: "#8c5f24", accentDeep: "#6e4918", btnFg: "#ffffff", light: true }
  ];

  function resolveThemeId(rawId) {
    if (!rawId) return THEMES[0].id;
    return THEME_ID_ALIASES[rawId] || rawId;
  }

  function findTheme(rawId) {
    const id = resolveThemeId(rawId);
    return THEMES.find(function (t) { return t.id === id; }) || THEMES[0];
  }

  global.AppThemes = {
    THEMES: THEMES,
    resolveThemeId: resolveThemeId,
    findTheme: findTheme
  };
})(window);
