(function (global) {
  "use strict";

  const STRINGS = {
    vi: {
      greeting_morning: "Chào buổi sáng",
      greeting_afternoon: "Chào buổi chiều",
      greeting_evening: "Chào buổi tối",
      theme_changed: "Đã đổi giao diện: {name}",
      lang_changed: "Đã chuyển ngôn ngữ: Tiếng Việt",
      storage_prefix: "Kho ẩn: {size}",
      nav_home: "Trang chủ",
      nav_library: "Thư viện",
      nav_add: "Thêm nhạc",
      nav_settings: "Cài đặt",
      settings_language: "Ngôn ngữ hiển thị",
      settings_language_desc: "Chọn Tiếng Việt hoặc English cho giao diện 109 Hz."
    },
    en: {
      greeting_morning: "Good morning",
      greeting_afternoon: "Good afternoon",
      greeting_evening: "Good evening",
      theme_changed: "Theme applied: {name}",
      lang_changed: "Language switched: English",
      storage_prefix: "Offline vault: {size}",
      nav_home: "Home",
      nav_library: "Library",
      nav_add: "Add Music",
      nav_settings: "Settings",
      settings_language: "Display Language",
      settings_language_desc: "Choose Vietnamese or English for the 109 Hz interface."
    }
  };

  let currentLang = "vi";
  try {
    const saved = localStorage.getItem("109hz_lang");
    if (saved && STRINGS[saved]) currentLang = saved;
  } catch (e) {}

  function t(key, vars) {
    const dict = STRINGS[currentLang] || STRINGS.vi;
    let out = dict[key] || STRINGS.vi[key] || key;
    if (vars) {
      Object.keys(vars).forEach(function (k) {
        out = out.replace("{" + k + "}", String(vars[k]));
      });
    }
    return out;
  }

  function applyDomTranslations() {
    document.documentElement.lang = currentLang;
    document.querySelectorAll("[data-i18n]").forEach(function (el) {
      const key = el.getAttribute("data-i18n");
      if (key) el.textContent = t(key);
    });
    document.querySelectorAll("[data-lang-btn]").forEach(function (btn) {
      btn.classList.toggle("is-active", btn.getAttribute("data-lang-btn") === currentLang);
    });
  }

  function setLang(lang) {
    if (!STRINGS[lang]) return;
    currentLang = lang;
    try { localStorage.setItem("109hz_lang", lang); } catch (e) {}
    applyDomTranslations();
  }

  function getLang() {
    return currentLang;
  }

  global.AppI18n = {
    t: t,
    setLang: setLang,
    getLang: getLang,
    applyDomTranslations: applyDomTranslations
  };
})(window);
