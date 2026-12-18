// Stands in for Tauri on the phone: window.__TAURI__.core.invoke goes to Kotlin (AndroidBridge.invoke), which answers with JSON.
(() => {
  if (window.__TAURI__) return;
  // The overlay page reports its click areas (set_hit_rects) like the Linux shell, so the window shrinks to what is drawn.
  if (/phone\.html$/.test(location.pathname)) window.ROAMIE_LINUX = true;
  window.ROAMIE_UNIT = window.ROAMIE_UNIT || Math.round(Math.min(340, Math.max(200, innerWidth * 0.62)));
  const invoke = (cmd, args) => new Promise((resolve) => {
    let out = null;
    try { out = window.AndroidBridge ? AndroidBridge.invoke(cmd, JSON.stringify(args || {})) : null; } catch (e) {}
    try { resolve(out ? JSON.parse(out) : null); } catch (e) { resolve(null); }
  });
  window.__TAURI__ = { core: { invoke }, event: { listen: () => Promise.resolve(() => {}) } };
})();
