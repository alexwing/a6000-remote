(function () {
  var metaScheme = document.querySelector('meta[name="color-scheme"]');
  var themeBtn = document.getElementById("themeBtn");

  function systemPrefersDark() {
    return window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches;
  }

  function currentScheme() {
    var c = metaScheme.content;
    if (c === "dark" || c === "light") return c;
    return systemPrefersDark() ? "dark" : "light";
  }

  themeBtn.addEventListener("click", function () {
    var target = currentScheme() === "dark" ? "light" : "dark";
    var sys = systemPrefersDark() ? "dark" : "light";
    try {
      if (target === sys) {
        localStorage.removeItem("color-scheme");
        metaScheme.content = "light dark";
      } else {
        localStorage.setItem("color-scheme", target);
        metaScheme.content = target;
      }
    } catch (e) {
      metaScheme.content = target;
    }
  });

  window.addEventListener("storage", function (ev) {
    if (ev.key === "color-scheme") {
      metaScheme.content = ev.newValue === "light" || ev.newValue === "dark" ? ev.newValue : "light dark";
    }
  });

  var previewImg = document.getElementById("previewImg");
  var previewEmpty = document.getElementById("previewEmpty");
  var previewMsg = document.getElementById("previewMsg");
  var fpsBadge = document.getElementById("fpsBadge");
  var liveToggleBtn = document.getElementById("liveToggleBtn");
  var feedbackEl = document.getElementById("actionFeedback");

  var liveEnabled = true;
  var mjpegActive = false;
  var lastPreviewFrames = -1;
  var stalledPolls = 0;
  var wasOffline = false;
  var wasShooting = false;
  var reconnectTimer = null;

  function setFeedback(text, isErr) {
    feedbackEl.textContent = text;
    feedbackEl.style.color = isErr ? "var(--bad)" : "var(--muted)";
  }

  async function apiPost(url) {
    try {
      var res = await fetch(url, { method: "POST" });
      var data = await res.json();
      if (data.ok === false) {
        setFeedback("Error: " + (data.error || "operación rechazada"), true);
      } else {
        setFeedback(data.message || "OK (" + new Date().toLocaleTimeString() + ")", false);
      }
      refreshStatus();
      return data;
    } catch (err) {
      setFeedback("Sin respuesta de la cámara", true);
      return null;
    }
  }

  function populateSelect(el, items, current, formatter) {
    if (!el) return;
    var key = JSON.stringify(items || []);
    if (el.dataset.opts !== key) {
      el.innerHTML = "";
      if (!items || !items.length) {
        var optEmpty = document.createElement("option");
        optEmpty.value = "";
        optEmpty.textContent = "--";
        el.appendChild(optEmpty);
      } else {
        items.forEach(function (v) {
          var opt = document.createElement("option");
          opt.value = String(v);
          opt.textContent = formatter ? formatter(v) : String(v);
          el.appendChild(opt);
        });
      }
      el.dataset.opts = key;
    }
    if (current !== undefined && current !== null && String(current) !== "") {
      el.value = String(current);
    }
  }

  async function refreshStatus() {
    var connPill = document.getElementById("connPill");
    var connText = document.getElementById("connText");
    try {
      var res = await fetch("/api/status", { cache: "no-store" });
      var st = await res.json();

      connPill.className = "estado-pill is-online";
      connText.textContent = st.ip + ":" + st.port + (st.adbActive ? " · ADB" : "");
      document.getElementById("batPill").textContent =
        "Bat " + (st.batteryPct >= 0 ? st.batteryPct + "%" : "--");

      var lens = st.lens || {};
      var zm = st.zoom || {};
      var lensVer = lens.version !== undefined ? (" (v" + lens.version + ")") : "";
      var zoomInfo = "";
      if (zm.opticalMagnification && zm.opticalMagnification > 100) {
        zoomInfo = " · Zoom " + (zm.opticalMagnification / 100).toFixed(1) + "x";
      } else if (zm.opticalPosition !== undefined && zm.opticalPosition >= 0) {
        zoomInfo = " · Pos " + zm.opticalPosition + "%";
      }
      document.getElementById("lensText").textContent =
        (lens.name ? ("Objetivo: " + lens.name + lensVer) : "Objetivo: montura E") + zoomInfo;

      var exp = st.exposure || {};
      var sup = st.supported || {};
      var ap = exp.aperture || "f/--";
      var ss = exp.shutter || "--";
      var iso = exp.iso ? ("ISO " + exp.iso) : "ISO Auto";
      var evStep = exp.evStep || 0.3333;
      var evVal = exp.ev !== undefined ? Math.round(exp.ev * evStep * 10) / 10 : 0;
      var evText = (evVal > 0 ? "+" : "") + evVal;

      document.getElementById("hudAp").textContent = ap;
      document.getElementById("hudSs").textContent = ss;
      document.getElementById("hudIso").textContent = iso;
      document.getElementById("hudEv").textContent = "EV " + evText;
      document.getElementById("valAp").textContent = ap;
      document.getElementById("valSs").textContent = ss;
      document.getElementById("modeBadge").textContent = "Modo: " + (exp.sceneMode || "--");

      var evRange = document.getElementById("evRange");
      if (exp.evMin !== undefined && exp.evMax !== undefined && exp.evMax > exp.evMin) {
        evRange.min = exp.evMin;
        evRange.max = exp.evMax;
        evRange.value = exp.ev || 0;
      }
      document.getElementById("evVal").textContent = evText;

      populateSelect(document.getElementById("isoSelect"), sup.iso, exp.iso, function (v) {
        return v === 0 ? "Auto" : "ISO " + v;
      });
      populateSelect(document.getElementById("wbSelect"), sup.wb, exp.wb);
      populateSelect(document.getElementById("focusSelect"), sup.focusMode, exp.focusMode);
      populateSelect(document.getElementById("driveSelect"), sup.driveMode, exp.driveMode);
      populateSelect(document.getElementById("colorSelect"), sup.colorMode, exp.colorMode);

      var tl = st.timelapse || {};
      var tlBadge = document.getElementById("tlStateBadge");
      tlBadge.textContent = tl.active ? "Activo" : "Inactivo";
      tlBadge.className = tl.active ? "badge is-good" : "badge";
      document.getElementById("tlStartBtn").disabled = !!tl.active;
      document.getElementById("tlStopBtn").disabled = !tl.active;
      var target = tl.target || 0;
      var done = tl.done || 0;
      document.getElementById("tlProgressText").textContent =
        done + " / " + (target > 0 ? target : "∞");
      var prog = document.getElementById("tlProgress");
      prog.max = target > 0 ? target : 100;
      prog.value = target > 0 ? Math.min(target, done) : (tl.active ? (done * 10) % 100 : 0);

      document.getElementById("sysModel").textContent = st.model || "--";
      document.getElementById("sysFw").textContent = st.firmware || "--";
      document.getElementById("sysSerial").textContent = st.serial || "--";
      document.getElementById("sysWifi").textContent = st.wifiSsid || "--";
      document.getElementById("sysShots").textContent = String((st.shot && st.shot.total) || 0);

      var isShooting = !!(st.shot && st.shot.shooting);
      if (st.preview && st.preview.available) {
        if (wasOffline || (wasShooting && !isShooting)) {
          restartMjpegStream();
        } else {
          startMjpegIfNeeded();
        }
        wasOffline = false;
        wasShooting = isShooting;

        if (!liveEnabled) {
          fpsBadge.textContent = "Pausado";
          stalledPolls = 0;
        } else if (isShooting) {
          fpsBadge.textContent = "Capturando...";
          stalledPolls = 0;
        } else {
          var curFrames = st.preview.frames || 0;
          if (lastPreviewFrames >= 0 && curFrames === lastPreviewFrames && mjpegActive && !document.hidden) {
            stalledPolls++;
            if (stalledPolls >= 2) {
              stalledPolls = 0;
              restartMjpegStream();
            }
          } else {
            stalledPolls = 0;
          }
          lastPreviewFrames = curFrames;
          fpsBadge.textContent = mjpegActive ? "LIVE MJPEG" : "Reconectando...";
        }
      } else {
        wasOffline = false;
        wasShooting = isShooting;
        fpsBadge.textContent = "Monitor cámara";
        if (st.preview && st.preview.error) {
          previewMsg.textContent = "Preview: " + st.preview.error;
        } else {
          previewMsg.textContent = "Activando Live View hardware...";
        }
      }
    } catch (e) {
      wasOffline = true;
      connPill.className = "estado-pill is-offline";
      connText.textContent = "Reconectando...";
    }
  }

  function restartMjpegStream() {
    if (!liveEnabled || document.hidden) return;
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    mjpegActive = false;
    startMjpegIfNeeded();
  }

  function startMjpegIfNeeded() {
    if (!liveEnabled || mjpegActive || document.hidden) return;
    mjpegActive = true;
    stalledPolls = 0;
    previewImg.onload = function () {
      previewImg.hidden = false;
      previewEmpty.hidden = true;
    };
    previewImg.onerror = function () {
      mjpegActive = false;
      if (liveEnabled && !document.hidden) {
        if (reconnectTimer) clearTimeout(reconnectTimer);
        reconnectTimer = setTimeout(function () {
          reconnectTimer = null;
          startMjpegIfNeeded();
        }, 700);
      }
    };
    previewImg.src = "/stream.mjpg?t=" + Date.now();
  }

  function stopMjpeg() {
    if (!mjpegActive) return;
    mjpegActive = false;
    previewImg.removeAttribute("src");
  }

  liveToggleBtn.addEventListener("click", function () {
    liveEnabled = !liveEnabled;
    liveToggleBtn.textContent = liveEnabled ? "Pausar visor" : "Reanudar visor";
    if (liveEnabled) {
      startMjpegIfNeeded();
    } else {
      stopMjpeg();
    }
  });

  document.addEventListener("visibilitychange", function () {
    if (document.hidden) {
      stopMjpeg();
    } else if (liveEnabled) {
      startMjpegIfNeeded();
    }
  });

  document.getElementById("afBtn").addEventListener("click", function () {
    apiPost("/api/af");
  });
  document.getElementById("shootAfBtn").addEventListener("click", function () {
    apiPost("/api/shoot?af=1").then(function () { setTimeout(loadPhotos, 1400); });
  });
  document.getElementById("shootBtn").addEventListener("click", function () {
    apiPost("/api/shoot?af=0").then(function () { setTimeout(loadPhotos, 1400); });
  });

  function getZoomPct() {
    var sel = document.getElementById("zoomSpeedSelect");
    return sel ? (parseInt(sel.value, 10) || 50) : 50;
  }

  var zoomActiveDir = null;
  var zoomStartedAt = 0;
  var zoomStopTimer = null;

  function beginZoomHold(dir, btn) {
    if (zoomStopTimer) {
      clearTimeout(zoomStopTimer);
      zoomStopTimer = null;
    }
    zoomActiveDir = dir;
    zoomStartedAt = Date.now();
    apiPost("/api/zoom?dir=" + encodeURIComponent(dir) + "&ms=0&pct=" + encodeURIComponent(getZoomPct()));
    if (btn && btn.classList) btn.classList.add("is-active");
  }

  function endZoomHold(btn) {
    if (btn && btn.classList) btn.classList.remove("is-active");
    if (!zoomActiveDir) return;
    zoomActiveDir = null;
    var elapsed = Date.now() - zoomStartedAt;
    var waitMs = elapsed < 300 ? (300 - elapsed) : 0;
    if (waitMs > 0) {
      zoomStopTimer = setTimeout(function () {
        zoomStopTimer = null;
        apiPost("/api/zoom?dir=stop");
      }, waitMs);
    } else {
      apiPost("/api/zoom?dir=stop");
    }
  }

  function bindZoomButton(btnId, dir) {
    var btn = document.getElementById(btnId);
    if (!btn) return;
    btn.addEventListener("pointerdown", function (e) {
      if (e.button !== undefined && e.button !== 0) return;
      e.preventDefault();
      try { btn.setPointerCapture(e.pointerId); } catch (ignored) {}
      beginZoomHold(dir, btn);
    });
    btn.addEventListener("pointerup", function () { endZoomHold(btn); });
    btn.addEventListener("pointercancel", function () { endZoomHold(btn); });
    btn.addEventListener("lostpointercapture", function () { endZoomHold(btn); });
    btn.addEventListener("click", function (e) {
      if (e.detail === 0) {
        apiPost("/api/zoom?dir=" + encodeURIComponent(dir) + "&ms=360&pct=" + encodeURIComponent(getZoomPct()));
      }
    });
  }

  bindZoomButton("zoomWideBtn", "wide");
  bindZoomButton("zoomTeleBtn", "tele");
  bindZoomButton("fsZoomWideBtn", "wide");
  bindZoomButton("fsZoomTeleBtn", "tele");

  // Pantalla completa del visor con controles basicos
  (function () {
    var wrap = document.querySelector(".visor-wrap");
    var openBtn = document.getElementById("fullscreenBtn");
    if (!wrap || !openBtn) return;
    var canFs = !!(wrap.requestFullscreen || wrap.webkitRequestFullscreen);
    if (!canFs) { openBtn.hidden = false; }

    // Modo "pseudo pantalla completa" (CSS fixed) que funciona siempre; ademas intenta la Fullscreen API nativa.
    function isFs() { return wrap.classList.contains("is-fs"); }
    function nativeFs() { return document.fullscreenElement === wrap || document.webkitFullscreenElement === wrap; }
    function enter() {
      wrap.classList.add("is-fs");
      document.documentElement.classList.add("fs-lock");
      try {
        var p = wrap.requestFullscreen ? wrap.requestFullscreen() : (wrap.webkitRequestFullscreen ? wrap.webkitRequestFullscreen() : null);
        if (p && p.catch) p.catch(function () {});
      } catch (ignored) {}
      try { if (screen.orientation && screen.orientation.lock) screen.orientation.lock("landscape").catch(function () {}); } catch (ignored) {}
    }
    function leave() {
      wrap.classList.remove("is-fs");
      document.documentElement.classList.remove("fs-lock");
      try {
        if (nativeFs()) {
          if (document.exitFullscreen) document.exitFullscreen().catch(function () {});
          else if (document.webkitExitFullscreen) document.webkitExitFullscreen();
        }
      } catch (ignored) {}
    }
    function onNativeChange() { if (!nativeFs() && isFs()) leave(); }
    document.addEventListener("fullscreenchange", onNativeChange);
    document.addEventListener("webkitfullscreenchange", onNativeChange);
    document.addEventListener("keydown", function (e) { if (e.key === "Escape" && isFs()) leave(); });
    openBtn.addEventListener("click", function () { if (isFs()) leave(); else enter(); });
    document.getElementById("fsExitBtn").addEventListener("click", leave);
    document.getElementById("fsAfBtn").addEventListener("click", function () { apiPost("/api/af"); });
    document.getElementById("fsShootBtn").addEventListener("click", function () {
      var f = document.getElementById("fsFlash");
      f.classList.remove("is-on");
      void f.offsetWidth;
      f.classList.add("is-on");
      apiPost("/api/shoot?af=1").then(function () { setTimeout(loadPhotos, 1400); });
    });
    document.addEventListener("keydown", function (e) {
      if (!isFs()) return;
      if (e.key === " " || e.key === "Enter") {
        e.preventDefault();
        document.getElementById("fsShootBtn").click();
      }
    });
  })();
  window.addEventListener("blur", function () {
    if (zoomActiveDir) endZoomHold(null);
  });

  document.querySelectorAll(".btn-step").forEach(function (btn) {
    btn.addEventListener("click", function () {
      apiPost(btn.dataset.api);
    });
  });

  document.querySelectorAll("select[data-setting]").forEach(function (sel) {
    sel.addEventListener("change", function () {
      var key = sel.dataset.setting;
      apiPost("/api/setting?key=" + encodeURIComponent(key) + "&value=" + encodeURIComponent(sel.value));
    });
  });

  var evRange = document.getElementById("evRange");
  evRange.addEventListener("change", function () {
    apiPost("/api/setting?key=ev&value=" + encodeURIComponent(evRange.value));
  });

  document.getElementById("tlStartBtn").addEventListener("click", function () {
    var iv = document.getElementById("tlInterval").value || "5";
    var cnt = document.getElementById("tlCount").value || "0";
    apiPost("/api/timelapse/start?interval=" + encodeURIComponent(iv) + "&count=" + encodeURIComponent(cnt));
  });
  document.getElementById("tlStopBtn").addEventListener("click", function () {
    apiPost("/api/timelapse/stop");
  });

  var photoDialog = document.getElementById("photoDialog");
  var confirmDialog = document.getElementById("confirmDeleteDialog");
  var dlgTitle = document.getElementById("dlgTitle");
  var dlgMeta = document.getElementById("dlgMeta");
  var dlgIndexBadge = document.getElementById("dlgIndexBadge");
  var dlgStage = document.getElementById("dlgStage");
  var dlgImg = document.getElementById("dlgImg");
  var dlgLoading = document.getElementById("dlgLoading");
  var dlgPrevBtn = document.getElementById("dlgPrevBtn");
  var dlgNextBtn = document.getElementById("dlgNextBtn");
  var dlgFullResBtn = document.getElementById("dlgFullResBtn");
  var dlgRotateBtn = document.getElementById("dlgRotateBtn");
  var dlgDownload = document.getElementById("dlgDownload");
  var dlgDeleteBtn = document.getElementById("dlgDeleteBtn");
  var dlgZoomResetBtn = document.getElementById("dlgZoomResetBtn");

  if (!("closedBy" in HTMLDialogElement.prototype)) {
    document.querySelectorAll('dialog[closedby="any"]').forEach(function (dlg) {
      var pressedOutside = false;
      var isOutside = function (e) {
        var r = dlg.getBoundingClientRect();
        return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
      };
      dlg.addEventListener("pointerdown", function (e) { pressedOutside = isOutside(e); });
      dlg.addEventListener("pointerup", function (e) { if (pressedOutside && isOutside(e)) dlg.close(); });
    });
  }

  document.getElementById("dlgCloseBtn").addEventListener("click", function () {
    photoDialog.close();
  });

  var galleryPhotos = [];
  var galleryTotal = 0;
  var galleryOrder = "newest";
  var galleryFreeBytes = -1;
  var galleryPageSize = 18;
  var selectMode = false;
  var selectedIds = {};
  var photoBust = {};

  var dlgIndex = -1;
  var dlgFullRes = false;
  var zoomScale = 1;
  var panX = 0;
  var panY = 0;
  var pendingDeleteIds = [];

  function formatBytes(bytes) {
    if (bytes === undefined || bytes === null || bytes < 0) return "";
    if (bytes >= 1073741824) return (bytes / 1073741824).toFixed(1) + " GB libres";
    if (bytes >= 1048576) return Math.round(bytes / 1048576) + " MB libres";
    return Math.round(bytes / 1024) + " KB libres";
  }

  function formatShutter(expSec) {
    if (!expSec || expSec <= 0) return "--";
    if (expSec >= 1) return expSec.toFixed(1).replace(/\.0$/, "") + "s";
    return "1/" + Math.round(1 / expSec) + "s";
  }

  function selectedIdList() {
    var out = [];
    for (var i = 0; i < galleryPhotos.length; i++) {
      var id = galleryPhotos[i].id;
      if (selectedIds[id]) out.push(id);
    }
    return out;
  }

  function updateBulkUi() {
    var bulkBar = document.getElementById("galleryBulkBar");
    var selBtn = document.getElementById("selectModeBtn");
    var ids = selectedIdList();
    bulkBar.hidden = !selectMode;
    selBtn.textContent = selectMode ? "Listo" : "Seleccionar";
    document.getElementById("bulkCountText").textContent = ids.length + " seleccionada" + (ids.length === 1 ? "" : "s");
    document.getElementById("bulkDownloadBtn").disabled = ids.length === 0;
    document.getElementById("bulkDeleteBtn").disabled = ids.length === 0;
  }

  function updateGallerySummary() {
    var freeStr = formatBytes(galleryFreeBytes);
    var countStr = galleryTotal + " foto" + (galleryTotal === 1 ? "" : "s") + " en SD";
    document.getElementById("gallerySummary").textContent = freeStr ? (countStr + " · " + freeStr) : countStr;

    var pager = document.getElementById("galleryPager");
    var hasMore = galleryPhotos.length < galleryTotal;
    pager.hidden = galleryTotal === 0;
    document.getElementById("galleryPageInfo").textContent =
      "Mostrando " + galleryPhotos.length + " de " + galleryTotal;
    document.getElementById("loadMoreBtn").hidden = !hasMore;
  }

  function clampPan() {
    if (zoomScale <= 1) {
      panX = 0;
      panY = 0;
      return;
    }
    var sw = dlgStage.clientWidth || 600;
    var sh = dlgStage.clientHeight || 400;
    var iw = (dlgImg.clientWidth || sw) * zoomScale;
    var ih = (dlgImg.clientHeight || sh) * zoomScale;
    var maxX = Math.max(0, (iw - sw) / 2 + 40);
    var maxY = Math.max(0, (ih - sh) / 2 + 40);
    panX = Math.max(-maxX, Math.min(maxX, panX));
    panY = Math.max(-maxY, Math.min(maxY, panY));
  }

  function applyZoomTransform() {
    clampPan();
    dlgImg.style.transform = "translate(" + panX.toFixed(1) + "px, " + panY.toFixed(1) + "px) scale(" + zoomScale.toFixed(3) + ")";
    dlgZoomResetBtn.textContent = Math.round(zoomScale * 100) + "%";
    dlgStage.style.cursor = zoomScale > 1 ? "grab" : "default";
  }

  function resetZoom() {
    zoomScale = 1;
    panX = 0;
    panY = 0;
    applyZoomTransform();
  }

  function loadCurrentLightboxImage(forceFull) {
    if (dlgIndex < 0 || dlgIndex >= galleryPhotos.length) return;
    var p = galleryPhotos[dlgIndex];
    dlgFullRes = !!forceFull;
    dlgFullResBtn.textContent = dlgFullRes ? "HD rápido" : "24 MP";
    dlgFullResBtn.className = dlgFullRes ? "btn-primary btn-sm" : "btn-sec btn-sm";
    var bust = photoBust[p.id] ? ("&v=" + photoBust[p.id]) : "";
    var endpoint = dlgFullRes ? "/api/photo/full" : "/api/photo/preview";
    dlgLoading.hidden = false;
    dlgImg.src = endpoint + "?id=" + p.id + bust;
  }

  function setZoom(newScale, anchorX, anchorY) {
    var clamped = Math.max(1, Math.min(6, newScale));
    if (clamped === zoomScale) return;
    if (clamped > 1 && anchorX !== undefined && anchorY !== undefined) {
      var rect = dlgStage.getBoundingClientRect();
      var cx = anchorX - (rect.left + rect.width / 2);
      var cy = anchorY - (rect.top + rect.height / 2);
      var ratio = clamped / zoomScale;
      panX = cx - (cx - panX) * ratio;
      panY = cy - (cy - panY) * ratio;
    }
    zoomScale = clamped;
    applyZoomTransform();
    if (zoomScale >= 1.75 && !dlgFullRes) {
      loadCurrentLightboxImage(true);
    }
  }

  function openLightboxAt(idx) {
    if (idx < 0 || idx >= galleryPhotos.length) return;
    dlgIndex = idx;
    var p = galleryPhotos[idx];
    dlgTitle.textContent = (p.folder ? p.folder + "/" : "") + (p.filename || ("#" + p.id));
    dlgMeta.textContent =
      (p.date || "--") + " · " + p.width + "×" + p.height + " · " +
      Math.round(p.focalLength || 0) + "mm · f/" + p.aperture + " · " + formatShutter(p.exposureTime) + " · ISO " + p.iso;
    dlgIndexBadge.textContent = (idx + 1) + " / " + Math.max(galleryTotal, galleryPhotos.length);
    dlgPrevBtn.disabled = idx <= 0;
    dlgNextBtn.disabled = idx >= galleryPhotos.length - 1 && galleryPhotos.length >= galleryTotal;
    var fname = p.filename || ("DSC_" + p.id + ".jpg");
    dlgDownload.href = "/api/photo/full?id=" + p.id + "&dl=1&name=" + encodeURIComponent(fname);
    dlgDownload.download = fname;
    resetZoom();
    loadCurrentLightboxImage(false);
    if (!photoDialog.open) {
      photoDialog.showModal();
    }
  }

  async function stepLightbox(delta) {
    var target = dlgIndex + delta;
    if (target < 0) return;
    if (target >= galleryPhotos.length && galleryPhotos.length < galleryTotal) {
      await loadPhotos(true);
    }
    if (target < galleryPhotos.length) {
      openLightboxAt(target);
    }
  }

  dlgImg.addEventListener("load", function () {
    dlgLoading.hidden = true;
    applyZoomTransform();
  });
  dlgImg.addEventListener("error", function () {
    dlgLoading.hidden = true;
  });

  dlgPrevBtn.addEventListener("click", function () { stepLightbox(-1); });
  dlgNextBtn.addEventListener("click", function () { stepLightbox(1); });
  document.getElementById("dlgZoomInBtn").addEventListener("click", function () { setZoom(zoomScale * 1.45); });
  document.getElementById("dlgZoomOutBtn").addEventListener("click", function () { setZoom(zoomScale / 1.45); });
  dlgZoomResetBtn.addEventListener("click", function () { resetZoom(); });
  dlgFullResBtn.addEventListener("click", function () { loadCurrentLightboxImage(!dlgFullRes); });

  dlgRotateBtn.addEventListener("click", async function () {
    if (dlgIndex < 0 || dlgIndex >= galleryPhotos.length) return;
    var p = galleryPhotos[dlgIndex];
    dlgLoading.hidden = false;
    var data = await apiPost("/api/photo/rotate?id=" + p.id + "&deg=90");
    if (data && data.ok) {
      photoBust[p.id] = Date.now();
      loadCurrentLightboxImage(dlgFullRes);
      renderGallery();
    } else {
      dlgLoading.hidden = true;
    }
  });

  function askDelete(ids) {
    if (!ids || !ids.length) return;
    pendingDeleteIds = ids.slice();
    var msg = ids.length === 1
      ? "¿Eliminar permanentemente esta captura de la tarjeta SD?"
      : "¿Eliminar permanentemente " + ids.length + " capturas seleccionadas de la tarjeta SD?";
    document.getElementById("confirmBody").textContent = msg;
    confirmDialog.showModal();
  }

  dlgDeleteBtn.addEventListener("click", function () {
    if (dlgIndex < 0 || dlgIndex >= galleryPhotos.length) return;
    askDelete([galleryPhotos[dlgIndex].id]);
  });

  confirmDialog.addEventListener("close", async function () {
    var choice = confirmDialog.returnValue;
    confirmDialog.returnValue = "";
    if (choice !== "delete" || !pendingDeleteIds.length) {
      pendingDeleteIds = [];
      return;
    }
    var idsToDelete = pendingDeleteIds.slice();
    pendingDeleteIds = [];
    var data = await apiPost("/api/photo/delete?ids=" + encodeURIComponent(idsToDelete.join(",")));
    if (data && data.deleted && data.deleted.length) {
      var delMap = {};
      data.deleted.forEach(function (id) {
        delMap[id] = true;
        delete selectedIds[id];
      });
      galleryPhotos = galleryPhotos.filter(function (p) { return !delMap[p.id]; });
      galleryTotal = Math.max(galleryPhotos.length, galleryTotal - data.deleted.length);
      if (data.freeBytes !== undefined) galleryFreeBytes = data.freeBytes;
      updateBulkUi();
      updateGallerySummary();
      renderGallery();
      if (photoDialog.open) {
        if (!galleryPhotos.length) {
          photoDialog.close();
        } else {
          var nextIdx = Math.min(dlgIndex, galleryPhotos.length - 1);
          openLightboxAt(nextIdx);
        }
      }
    }
  });

  // Zoom con rueda del raton, doble clic, arrastrar (pan) y pellizco tactil
  dlgStage.addEventListener("wheel", function (e) {
    e.preventDefault();
    var factor = e.deltaY < 0 ? 1.22 : (1 / 1.22);
    setZoom(zoomScale * factor, e.clientX, e.clientY);
  }, { passive: false });

  dlgStage.addEventListener("dblclick", function (e) {
    if (e.target && e.target.closest && e.target.closest("button, a")) return;
    if (zoomScale > 1.1) {
      resetZoom();
    } else {
      setZoom(2.5, e.clientX, e.clientY);
    }
  });

  var stagePointers = {};
  var dragLastX = 0;
  var dragLastY = 0;
  var swipeStartX = 0;
  var swipeStartY = 0;
  var pinchStartDist = 0;
  var pinchStartScale = 1;

  function pointerDist() {
    var keys = Object.keys(stagePointers);
    if (keys.length < 2) return 0;
    var a = stagePointers[keys[0]];
    var b = stagePointers[keys[1]];
    return Math.hypot(a.x - b.x, a.y - b.y);
  }

  dlgStage.addEventListener("pointerdown", function (e) {
    if (e.target && e.target.closest && e.target.closest("button, a")) return;
    stagePointers[e.pointerId] = { x: e.clientX, y: e.clientY };
    try { dlgStage.setPointerCapture(e.pointerId); } catch (ignored) {}
    var keys = Object.keys(stagePointers);
    if (keys.length === 1) {
      dragLastX = e.clientX;
      dragLastY = e.clientY;
      swipeStartX = e.clientX;
      swipeStartY = e.clientY;
      if (zoomScale > 1) dlgStage.classList.add("is-dragging");
    } else if (keys.length === 2) {
      pinchStartDist = pointerDist();
      pinchStartScale = zoomScale;
      dlgStage.classList.remove("is-dragging");
    }
  });

  dlgStage.addEventListener("pointermove", function (e) {
    if (!stagePointers[e.pointerId]) return;
    stagePointers[e.pointerId] = { x: e.clientX, y: e.clientY };
    var keys = Object.keys(stagePointers);
    if (keys.length === 2 && pinchStartDist > 0) {
      var dist = pointerDist();
      var a = stagePointers[keys[0]];
      var b = stagePointers[keys[1]];
      setZoom(pinchStartScale * (dist / pinchStartDist), (a.x + b.x) / 2, (a.y + b.y) / 2);
    } else if (keys.length === 1 && zoomScale > 1) {
      panX += (e.clientX - dragLastX);
      panY += (e.clientY - dragLastY);
      dragLastX = e.clientX;
      dragLastY = e.clientY;
      applyZoomTransform();
    }
  });

  function releaseStagePointer(e, checkSwipe) {
    if (!stagePointers[e.pointerId]) return;
    var wasSingle = Object.keys(stagePointers).length === 1;
    delete stagePointers[e.pointerId];
    dlgStage.classList.remove("is-dragging");
    if (Object.keys(stagePointers).length < 2) pinchStartDist = 0;
    if (checkSwipe && wasSingle && zoomScale <= 1.05) {
      var dx = e.clientX - swipeStartX;
      var dy = e.clientY - swipeStartY;
      if (Math.abs(dx) > 55 && Math.abs(dx) > Math.abs(dy) * 1.4) {
        stepLightbox(dx < 0 ? 1 : -1);
      }
    }
  }

  dlgStage.addEventListener("pointerup", function (e) { releaseStagePointer(e, true); });
  dlgStage.addEventListener("pointercancel", function (e) { releaseStagePointer(e, false); });

  document.addEventListener("keydown", function (e) {
    if (!photoDialog.open || confirmDialog.open) return;
    if (e.key === "ArrowLeft") {
      e.preventDefault();
      stepLightbox(-1);
    } else if (e.key === "ArrowRight") {
      e.preventDefault();
      stepLightbox(1);
    } else if (e.key === "+" || e.key === "=") {
      e.preventDefault();
      setZoom(zoomScale * 1.35);
    } else if (e.key === "-") {
      e.preventDefault();
      setZoom(zoomScale / 1.35);
    } else if (e.key === "0") {
      e.preventDefault();
      resetZoom();
    } else if (e.key === "Delete") {
      e.preventDefault();
      if (dlgIndex >= 0 && dlgIndex < galleryPhotos.length) {
        askDelete([galleryPhotos[dlgIndex].id]);
      }
    }
  });

  function renderGallery() {
    var grid = document.getElementById("photosGrid");
    grid.innerHTML = "";
    if (!galleryPhotos.length) {
      grid.innerHTML = '<p class="soft mono">Sin capturas en la SD.</p>';
      return;
    }
    galleryPhotos.forEach(function (p, idx) {
      var btn = document.createElement("button");
      btn.type = "button";
      btn.className = "photo-tile" + (selectedIds[p.id] ? " is-selected" : "");

      if (selectMode || selectedIds[p.id]) {
        var chk = document.createElement("span");
        chk.className = "photo-check";
        chk.setAttribute("aria-hidden", "true");
        chk.textContent = selectedIds[p.id] ? "✓" : "";
        btn.appendChild(chk);
      }

      var img = document.createElement("img");
      img.loading = "lazy";
      img.alt = p.filename || "Captura";
      var bust = photoBust[p.id] ? ("&v=" + photoBust[p.id]) : "";
      img.src = "/api/photo/thumb?id=" + p.id + bust;

      var meta = document.createElement("div");
      meta.className = "photo-meta mono";
      var line1 = document.createElement("strong");
      line1.textContent = p.filename || ("#" + p.id);
      var line2 = document.createElement("span");
      line2.className = "soft";
      line2.textContent = "f/" + p.aperture + " · " + formatShutter(p.exposureTime) + " · ISO " + p.iso;
      meta.appendChild(line1);
      meta.appendChild(line2);

      btn.appendChild(img);
      btn.appendChild(meta);
      btn.addEventListener("click", function () {
        if (selectMode) {
          if (selectedIds[p.id]) delete selectedIds[p.id];
          else selectedIds[p.id] = true;
          updateBulkUi();
          renderGallery();
        } else {
          openLightboxAt(idx);
        }
      });
      grid.appendChild(btn);
    });
  }

  async function loadPhotos(append) {
    var grid = document.getElementById("photosGrid");
    var offset = append ? galleryPhotos.length : 0;
    try {
      var res = await fetch(
        "/api/photos?offset=" + offset + "&limit=" + galleryPageSize + "&order=" + encodeURIComponent(galleryOrder),
        { cache: "no-store" }
      );
      var data = await res.json();
      var list = data.photos || [];
      galleryTotal = data.total !== undefined ? data.total : list.length;
      if (data.freeBytes !== undefined) galleryFreeBytes = data.freeBytes;
      if (append) {
        galleryPhotos = galleryPhotos.concat(list);
      } else {
        galleryPhotos = list;
      }
      if (!liveEnabled && previewEmpty && !previewEmpty.hidden && galleryPhotos[0]) {
        previewImg.src = "/api/photo/thumb?id=" + galleryPhotos[0].id;
        previewImg.hidden = false;
        previewEmpty.hidden = true;
      }
      updateBulkUi();
      updateGallerySummary();
      renderGallery();
    } catch (e) {
      if (!append) {
        grid.innerHTML = '<p class="soft mono">No se pudieron leer las fotos.</p>';
      }
    }
  }

  document.getElementById("refreshPhotosBtn").addEventListener("click", function () { loadPhotos(false); });
  document.getElementById("loadMoreBtn").addEventListener("click", function () { loadPhotos(true); });
  document.getElementById("sortPhotosBtn").addEventListener("click", function (e) {
    galleryOrder = galleryOrder === "newest" ? "oldest" : "newest";
    e.currentTarget.textContent = galleryOrder === "newest" ? "Más recientes" : "Más antiguas";
    loadPhotos(false);
  });
  document.getElementById("selectModeBtn").addEventListener("click", function () {
    selectMode = !selectMode;
    if (!selectMode) selectedIds = {};
    updateBulkUi();
    renderGallery();
  });
  document.getElementById("selectAllBtn").addEventListener("click", function () {
    galleryPhotos.forEach(function (p) { selectedIds[p.id] = true; });
    updateBulkUi();
    renderGallery();
  });
  document.getElementById("clearSelBtn").addEventListener("click", function () {
    selectedIds = {};
    updateBulkUi();
    renderGallery();
  });
  document.getElementById("bulkDeleteBtn").addEventListener("click", function () {
    askDelete(selectedIdList());
  });
  document.getElementById("bulkDownloadBtn").addEventListener("click", function () {
    var ids = selectedIdList();
    ids.forEach(function (id, i) {
      var p = galleryPhotos.find(function (x) { return x.id === id; });
      var fname = (p && p.filename) ? p.filename : ("DSC_" + id + ".jpg");
      setTimeout(function () {
        var a = document.createElement("a");
        a.href = "/api/photo/full?id=" + id + "&dl=1&name=" + encodeURIComponent(fname);
        a.download = fname;
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
      }, i * 300);
    });
  });

  refreshStatus();
  loadPhotos(false);
  setInterval(refreshStatus, 1800);
})();
