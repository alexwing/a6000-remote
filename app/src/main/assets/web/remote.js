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

  var liveEnabled = true; // lo que eligió el usuario con "Pausar visor"
  var inGallery = false; // pestaña Galería abierta: el stream se detiene sin tocar liveEnabled
  var mjpegActive = false;
  var lastPreviewFrames = -1;
  var stalledPolls = 0;
  var wasOffline = false;
  var wasShooting = false;

  var feedbackText = document.getElementById("feedbackText");
  var feedbackUse = feedbackEl.querySelector("use");
  var feedbackTimer = null;

  // Los botones y badges llevan icono: el texto se escribe en su <span> interior para no borrarlo
  function setBtn(btn, text, icon) {
    var lb = btn.querySelector(".btn-label");
    if (lb) lb.textContent = text;
    if (btn.dataset.tip === "label") btn.title = text; // botones solo icono: el tooltip sigue al estado
    var u = icon && btn.querySelector("use");
    if (u) u.setAttribute("href", "#" + icon);
  }

  function setBadge(el, text, kind, icon) {
    el.classList.remove("is-good", "is-bad", "is-warn");
    if (kind) el.classList.add("is-" + kind);
    el.querySelector(".badge-text").textContent = text;
    var u = icon && el.querySelector("use");
    if (u) u.setAttribute("href", "#" + icon);
  }

  function setPressed(btn, on) {
    btn.classList.toggle("is-on", on);
    btn.setAttribute("aria-pressed", on ? "true" : "false");
  }

  function iconSvg(id) {
    return '<svg class="icon" aria-hidden="true"><use href="#' + id + '"/></svg>';
  }

  function emptyState(icon, text, isErr) {
    return '<div class="empty-state' + (isErr ? " is-err" : "") + '">' + iconSvg(icon) + "<p>" + text + "</p></div>";
  }

  function setFeedback(text, isErr) {
    feedbackText.textContent = text;
    feedbackEl.classList.toggle("is-err", !!isErr);
    feedbackUse.setAttribute("href", isErr ? "#i-alert-circle" : "#i-check-circle");
    // Aviso superpuesto en el visor: un OK se atenúa a los 4 s; un error se queda hasta el siguiente aviso
    feedbackEl.classList.add("is-shown");
    if (feedbackTimer) clearTimeout(feedbackTimer);
    feedbackTimer = isErr ? null : setTimeout(function () {
      feedbackTimer = null;
      feedbackEl.classList.remove("is-shown");
    }, 4000);
  }

  function setFps(text, kind, icon) {
    setBadge(fpsBadge, text, kind, icon);
  }

  async function apiPost(url) {
    try {
      // El servidor exige POST + esta cabecera en toda ruta que cambia estado
      var res = await fetch(url, { method: "POST", headers: { "X-A6000-Remote": "1" } });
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
    var ui = el._ui;
    var held = !!(ui && ui.holding());
    if (el.dataset.opts !== key) {
      var prev = el.value;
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
      if (held) el.value = prev;
    }
    // Mientras el usuario interactúa o hay un envío pendiente, el valor del status no pisa el suyo
    if (!held && current !== undefined && current !== null && String(current) !== "") {
      el.value = String(current);
    }
    if (ui) ui.refresh();
  }

  var ES_LABELS = {
    sceneMode: {
      "program-auto": "P (Programa)", "aperture-priority": "A (Prioridad apertura)",
      "shutter-speed": "S (Prioridad velocidad)", "manual-exposure": "M (Manual)", "auto": "Auto",
      "portrait": "Retrato", "landscape": "Paisaje", "night": "Nocturno", "night-portrait": "Retrato nocturno",
      "sunset": "Puesta de sol", "sports": "Deportes", "hand-held-twilight": "Crepúsculo a mano",
      "anti-motion-blur": "Anti-movimiento", "macro": "Macro"
    },
    pictureEffect: {
      "off": "No", "toy-camera": "Cámara de juguete", "pop-color": "Color pop", "posterization": "Posterización",
      "retro-photo": "Foto retro", "soft-high-key": "Alta luminosidad suave", "part-color": "Color parcial",
      "rough-mono": "Mono granulado", "soft-focus": "Enfoque suave", "hdr-art": "HDR pintura",
      "richtone-mono": "Mono tonos ricos", "miniature": "Miniatura", "illust": "Ilustración", "watercolor": "Acuarela"
    },
    dro: { "off": "Desactivado", "auto": "Auto", "on": "Activado" },
    hdr: { "off": "Desactivado", "auto": "Auto", "on": "Activado" },
    meteringMode: { "multi": "Múltiple", "center-weighted": "Ponderada al centro", "center-spot": "Puntual" },
    flashMode: { "auto": "Auto", "on": "Forzado", "off": "Desactivado" },
    storageFormat: { "jpeg": "JPEG", "raw": "RAW", "rawjpeg": "RAW + JPEG" },
    focusAreaMode: {
      "multi": "Múltiple", "center": "Centro", "flex-spot": "Punto flexible"
    },
    afMode: { "af-a": "AF-A (automático)", "af-s": "AF-S (simple)", "af-c": "AF-C (continuo)" },
    burstSpeed: { "low": "Baja", "middle": "Media", "high": "Alta" },
    bracketMode: { "exposure": "Exposición", "white-balance": "Balance de blancos", "dro": "DRO" },
    imageSize: { "small": "Pequeño (S)", "midium": "Medio (M)", "large": "Grande (L)" },
    wb: {
      "auto": "Auto", "daylight": "Luz día", "shade": "Sombra", "cloudy": "Nublado", "cloudy-daylight": "Nublado",
      "incandescent": "Incandescente", "fluorescent": "Fluorescente", "warm-fluorescent": "Fluor. cálido",
      "cool-white-fluorescent": "Fluor. blanco frío", "day-white-fluorescent": "Fluor. blanco día",
      "daylight-fluorescent": "Fluor. luz día",
      "fluorescent-coolwhite": "Fluor. blanco frío", "fluorescent-daywhite": "Fluor. blanco día",
      "fluorescent-daylight": "Fluor. luz día", "underwater-auto": "Subacuático", "white-fluorescent": "Fluor. blanco", "flash": "Flash",
      "custom": "Personalizado", "custom1": "Personalizado 1", "custom2": "Personalizado 2", "custom3": "Personalizado 3",
      "color-temp": "Temp. color", "color-temperature": "Temp. color", "underwater": "Subacuático", "twilight": "Crepúsculo"
    },
    focusMode: {
      "auto": "AF", "af-s": "AF-S", "af-c": "AF-C", "continuous-picture": "AF-C", "dmf": "DMF",
      "direct-manual-focus": "DMF", "manual": "MF", "mf": "MF", "macro": "Macro", "infinity": "Infinito", "fixed": "Fijo"
    },
    driveMode: { "single": "Único", "burst": "Ráfaga", "continuous": "Ráfaga", "bracket": "Bracket" },
    colorMode: {
      "standard": "Estándar", "vivid": "Vivo", "neutral": "Neutro", "portrait": "Retrato", "landscape": "Paisaje",
      "mono": "B/N", "red-leaves": "Hojas de otoño", "black-white": "B/N", "black-and-white": "B/N", "bw": "B/N", "clear": "Claro", "deep": "Profundo",
      "light": "Luminoso", "sunset": "Atardecer", "night": "Nocturno", "night-scene": "Nocturno",
      "autumn-leaves": "Hojas de otoño", "autumn": "Hojas de otoño", "sepia": "Sepia"
    }
  };

  // Claves sin mapa completo: el valor crudo se muestra legible en vez de tal cual
  var PRETTY_KEYS = { wb: 1, focusMode: 1, driveMode: 1, colorMode: 1 };

  function esLabel(key, v) {
    if (key === "bracketCount") return v + " fotos";
    if (key === "bracketStep") return "±" + (Number(v) / 10).toFixed(1).replace(".", ",") + " EV";
    var m = ES_LABELS[key];
    if (m && m[v] !== undefined) return m[v];
    var norm = String(v).toLowerCase().replace(/[_\s]+/g, "-");
    if (m && m[norm] !== undefined) return m[norm];
    if (PRETTY_KEYS[key]) {
      var t = String(v).replace(/[-_]+/g, " ");
      return t.charAt(0).toUpperCase() + t.slice(1);
    }
    return String(v);
  }

  function labeler(key) {
    return function (v) { return esLabel(key, v); };
  }

  // [id del select, clave de ajuste (status.supported / data-setting), clave en status.exposure]
  var ADV_SELECTS = [
    ["sceneModeSelect", "sceneMode", "sceneMode"],
    ["meteringSelect", "meteringMode", "meteringMode"],
    ["flashSelect", "flashMode", "flashMode"],
    ["effectSelect", "pictureEffect", "pictureEffect"],
    ["droSelect", "dro", "dro"],
    ["hdrSelect", "hdr", "hdr"],
    ["storageSelect", "storageFormat", "storageFormat"],
    ["aspectSelect", "aspectRatio", "aspectRatio"],
    ["sizeSelect", "imageSize", "imageSize"],
    ["areaSelect", "focusAreaMode", "focusArea"],
    ["afModeSelect", "afMode", "afMode"],
    ["burstSelect", "burstSpeed", "burstSpeed"],
    ["bracketModeSelect", "bracketMode", "bracketMode"],
    ["bracketCountSelect", "bracketCount", "bracketCount"],
    ["bracketStepSelect", "bracketStep", "bracketStep"]
  ];

  var magOn = false;
  var histSupported = false;
  var histVisible = true;
  try { histVisible = localStorage.getItem("a6000-hist") !== "0"; } catch (e) {}
  var lastTouch = { x: 0.5, y: 0.5 };

  // Frase bajo cada control con lo que hace la opción elegida
  var HINTS = {
    sceneMode: {
      "program-auto": "La cámara elige apertura y velocidad; el resto lo decides tú.",
      "aperture-priority": "Eliges la apertura (cuánto fondo sale borroso) y la cámara pone la velocidad.",
      "shutter-speed": "Eliges la velocidad (congelar o dejar rastro) y la cámara pone la apertura.",
      "manual-exposure": "Eliges apertura y velocidad."
    },
    meteringMode: {
      "multi": "Mide la luz de todo el encuadre. Para casi todo.",
      "center-weighted": "Mide todo, pero cuenta más el centro.",
      "center-spot": "Mide solo un círculo pequeño en el centro. Para contraluces."
    },
    focusMode: {
      "manual": "Enfocas tú con el anillo del objetivo.",
      "auto": "Enfoca la cámara.",
      "dmf": "Enfoca la cámara y luego puedes retocar con el anillo."
    },
    afMode: {
      "af-a": "La cámara decide entre AF-S y AF-C según se mueva el sujeto.",
      "af-s": "Enfoca una vez y se queda ahí. Para sujetos quietos.",
      "af-c": "Sigue enfocando todo el rato. Para sujetos en movimiento."
    },
    focusAreaMode: {
      "multi": "La cámara elige entre 25 zonas de casi todo el encuadre. Para escenas generales.",
      "center": "Enfoca siempre en el centro. Para encuadrar primero y recomponer después.",
      "flex-spot": "Enfoca en el punto marcado. Toca la imagen del visor para moverlo."
    },
    driveMode: {
      "single": "Una foto por disparo.",
      "burst": "Fotos seguidas, muy juntas en el tiempo.",
      "bracket": "Varias fotos de la misma escena, cada una con un ajuste distinto."
    },
    bracketMode: {
      "exposure": "Cada foto con distinta luz: más oscura, normal y más clara.",
      "white-balance": "Tres fotos, cada una con un tono de blanco distinto.",
      "dro": "Tres fotos, cada una con las sombras más o menos aclaradas."
    },
    dro: {
      "off": "Sin corrección de sombras.", "auto": "La cámara aclara las sombras si hace falta.",
      "on": "Aclara siempre las sombras."
    },
    hdr: {
      "off": "Una sola toma.", "auto": "Une tres tomas para no perder luces ni sombras.",
      "on": "Une tres tomas para no perder luces ni sombras, con la diferencia de exposición fija."
    },
    storageFormat: {
      "jpeg": "Lista para compartir, ocupa poco. Permite HDR y efectos.",
      "raw": "Para revelar en el ordenador. Sin HDR ni efectos.",
      "rawjpeg": "Guarda las dos versiones de cada foto. Sin HDR ni efectos."
    }
  };
  // Recetas de color: solo afectan al JPEG. No tocan la exposición, así que el RAW queda igual.
  // Lo que una receta no dice va a su valor neutro. pic: cielo, sol y suelo del dibujo.
  var RECIPE_BASE = {
    wb: "auto", wbAmber: 0, wbMagenta: 0, colorMode: "standard",
    contrast: 0, saturation: 0, sharpness: 0, dro: "auto"
  };
  var RECIPES = {
    none: { name: "Sin receta", hint: "El color normal de la cámara.", pic: ["#9cc4e4", "#fff3c4", "#7fa05a"], set: {} },
    warm: {
      name: "Cálido suave", hint: "Tonos cálidos y contraste suave. Para interiores y retratos.",
      pic: ["#e8cfae", "#fff0cf", "#b08d57"], set: { wbAmber: 3, wbMagenta: 1, contrast: -1, saturation: -1 }
    },
    film: {
      name: "Película", hint: "Color contenido, algo cálido y un punto verdoso, como un carrete.",
      pic: ["#a9c3b4", "#f4e3b0", "#6f7d4c"],
      set: { colorMode: "neutral", wbAmber: 2, wbMagenta: -1, contrast: 1, saturation: 2 }
    },
    golden: {
      name: "Hora dorada", hint: "Refuerza naranjas y rojos, como al atardecer.",
      pic: ["#f0a35e", "#ffe08a", "#7a4a2a"], set: { colorMode: "sunset", wbAmber: 2, wbMagenta: 1 }
    },
    street: {
      name: "Reportaje", hint: "Poco color, contraste alto y detalle marcado. Para calle.",
      pic: ["#a3abb0", "#e4e2da", "#565b52"],
      set: { colorMode: "neutral", wbAmber: -1, contrast: 2, saturation: -4, sharpness: 1 }
    },
    night: {
      name: "Noche fría", hint: "Azulado y con más contraste. Para luces de ciudad de noche.",
      pic: ["#2b3a75", "#f08ac0", "#141a38"], set: { wbAmber: -2, wbMagenta: 1, contrast: 1 }
    },
    pastel: {
      name: "Pastel", hint: "Claro, con poco contraste y las sombras abiertas.",
      pic: ["#cfe3ee", "#fdeee4", "#bccdae"],
      set: { colorMode: "light", wbAmber: 1, wbMagenta: 1, contrast: -3, saturation: -4, dro: "on", droLevel: 5 }
    },
    bw: {
      name: "B/N intenso", hint: "Blanco y negro con negros profundos.",
      pic: ["#8a8a8a", "#ffffff", "#161616"], set: { colorMode: "mono", contrast: 2, sharpness: 1 }
    },
    bwsoft: {
      name: "B/N suave", hint: "Blanco y negro con muchos grises y sombras abiertas.",
      pic: ["#c4c4c4", "#efefef", "#7d7d7d"], set: { colorMode: "mono", contrast: -2, dro: "on", droLevel: 2 }
    }
  };
  function recipeValues(id) {
    var out = {};
    [RECIPE_BASE, RECIPES[id].set].forEach(function (o) { Object.keys(o).forEach(function (k) { out[k] = o[k]; }); });
    return out;
  }
  // La receta que coincide con lo que hay puesto en la cámara; "" si has retocado algo
  function activeRecipe(exp) {
    return Object.keys(RECIPES).filter(function (id) {
      var v = recipeValues(id);
      return Object.keys(v).every(function (k) {
        return (hasHdr(exp) && /^dro/.test(k)) || String(exp[k]) === String(v[k]);
      });
    })[0] || "";
  }

  var FINE_SELECTS = [
    ["fineAmber", "wbAmber", 1], ["fineMagenta", "wbMagenta", 1], ["fineSaturation", "saturation", 1],
    ["fineContrast", "contrast", 1], ["fineSharpness", "sharpness", 1],
    ["wbTempSelect", "wbTemp", 100], ["droLevelSelect", "droLevel", 1]
  ];
  function fineLabel(key, v) {
    var n = Number(v);
    if (key === "wbTemp") return n + " K";
    if (key === "droLevel") return "Nivel " + n;
    if (key === "wbAmber" && n) return (n > 0 ? "Ámbar " : "Azul ") + Math.abs(n);
    if (key === "wbMagenta" && n) return (n > 0 ? "Magenta " : "Verde ") + Math.abs(n);
    return (n > 0 ? "+" : "") + n;
  }
  function updateColor(exp, sup) {
    FINE_SELECTS.forEach(function (d) {
      var r = sup[d[1]], items = [];
      if (r) for (var v = r[0]; v <= r[1]; v += d[2]) items.push(v);
      populateSelect(document.getElementById(d[0]), items, exp[d[1]], function (x) { return fineLabel(d[1], x); });
    });
    var sel = document.getElementById("recipeSelect");
    var id = activeRecipe(exp);
    populateSelect(sel, Object.keys(RECIPES), id || "custom", function (x) { return RECIPES[x].name; });
  }

  var IMAGE_SIZES = {
    "3:2": { "large": "6000×4000, 24 MP", "midium": "4240×2832, 12 MP", "small": "3008×2000, 6 MP" },
    "16:9": { "large": "6000×3376, 20 MP", "midium": "4240×2400, 10 MP", "small": "3008×1688, 5 MP" }
  };
  var curExp = {};

  function hintFor(key, v) {
    if (key === "focusAreaMode" && curExp.focusMode === "manual") return "En MF enfocas tú: el área se usará al volver a AF.";
    if (key === "recipe") {
      if (curExp.storageFormat === "raw") return "Solo afecta al JPEG: ahora guardas únicamente RAW.";
      return RECIPES[v] ? RECIPES[v].hint : "Ajustes propios: no coinciden con ninguna receta.";
    }
    if (key === "imageSize") {
      if (curExp.storageFormat === "raw") return "Solo afecta al JPEG: ahora guardas únicamente RAW.";
      return (IMAGE_SIZES[curExp.aspectRatio] || {})[v] || "";
    }
    if (key === "selfTimer") {
      if (Number(v)) return "Mientras esté puesto no hay bracket.";
      return curExp.driveMode && curExp.driveMode !== "single" ? "Al ponerlo, el tipo de disparo vuelve a Único." : "";
    }
    if (key === "bracketStep" && Number(v) > 7) return "Con pasos de 1 EV o más, la cámara hace 3 fotos.";
    return (HINTS[key] || {})[v] || "";
  }

  // Comprobado en la A6000 ajuste a ajuste: la cámara anuncia estas opciones siempre, pero las ignora según lo demás que
  // haya puesto. Solo se ofrecen las que surten efecto.
  function isCreative(mode) {
    return /^(program-auto|aperture-priority|shutter-speed|manual-exposure)$/.test(mode);
  }
  // Lo que admite cada escena; en todas, la cámara decide además exposición, color, área de enfoque y modo AF
  var SCENE_FLASH = {
    "landscape": /^(on|off)$/, "sunset": /^(on|off)$/, "sports": /^(on|off)$/,
    "night": /^off$/, "hand-held-twilight": /^off$/, "anti-motion-blur": /^off$/, "night-portrait": /^on$/
  };
  function isMultiShot(mode) { return mode === "hand-held-twilight" || mode === "anti-motion-blur"; }
  function hasHdr(exp) { return !!exp.hdr && exp.hdr !== "off"; }

  function offered(key, list, exp) {
    var mode = exp.sceneMode;
    var free = isCreative(mode);
    var scene = !free && mode !== "auto";
    return (list || []).filter(function (v) {
      v = String(v);
      if (key === "focusAreaMode") return !!HINTS.focusAreaMode[v];
      if (key === "flashMode") return free ? v !== "auto" : !SCENE_FLASH[mode] || SCENE_FLASH[mode].test(v);
      if (key === "driveMode") {
        if (scene) return v === (mode === "sports" ? "burst" : "single");
        if (v === "bracket") return free && !hasHdr(exp) && !exp.selfTimer;
        return v === "single" || !hasHdr(exp);
      }
      if (key === "selfTimer") return v === "0" || !(mode === "sports" || isMultiShot(mode) || hasHdr(exp));
      if (key === "storageFormat") return v === "jpeg" || !isMultiShot(mode);
      if (key === "bracketCount") return v !== "5" || (exp.bracketMode === "exposure" && exp.bracketStep <= 7);
      return true;
    });
  }

  function setNote(id, text, action, key, value) {
    var note = document.getElementById(id);
    note.hidden = !text;
    if (!text) return;
    var btn = note.querySelector("button");
    note.querySelector("p").textContent = text;
    btn.textContent = action;
    btn.dataset.key = key;
    btn.dataset.value = value;
  }
  ["expNote", "colorNote", "focusNote", "shootNote", "fileNote"].forEach(function (id) {
    document.querySelector("#" + id + " button").addEventListener("click", function (e) {
      var d = e.currentTarget.dataset;
      apiPost("/api/setting?key=" + encodeURIComponent(d.key) + "&value=" + encodeURIComponent(d.value));
    });
  });

  // Campos que la cámara bloquea ahora: se ocultan y una nota explica cómo recuperarlos
  function updateLocks(exp) {
    var mode = exp.sceneMode;
    var free = isCreative(mode);
    var raw = exp.storageFormat !== "jpeg";
    var effect = !!exp.pictureEffect && exp.pictureEffect !== "off";
    var hdr = hasHdr(exp);
    var scene = !free && mode !== "auto";
    var toP = ["Pasar a P (Programa)", "sceneMode", "program-auto"];
    function show(id, on) { document.getElementById(id).closest(".field").hidden = !on; }
    function note(id, text, act) { setNote.apply(null, [id, text].concat(act || [])); }
    // Con una sola opción no hay nada que elegir
    function choice(id) { return document.getElementById(id).options.length > 1; }

    document.querySelector(".stepper-grid").hidden = !free;
    ["evRange", "isoSelect", "meteringSelect"].forEach(function (id) { show(id, free); });
    note("expNote", free ? "" : "En este modo la cámara decide la exposición, el ISO y la medición.", toP);
    [["valAp", mode === "aperture-priority" || mode === "manual-exposure"],
      ["valSs", mode === "shutter-speed" || mode === "manual-exposure"]].forEach(function (d) {
      var box = document.getElementById(d[0]).closest(".stepper-box");
      box.classList.toggle("is-auto", !d[1]);
      box.querySelectorAll("button").forEach(function (b) { b.disabled = !d[1]; });
    });

    show("recipeSelect", free && !effect);
    document.getElementById("fineColor").hidden = !free || effect;
    show("wbSelect", free);
    show("wbTempSelect", free && exp.wb === "color-temp");
    show("droLevelSelect", free && !effect && !hdr && exp.dro === "on");
    show("colorSelect", free && !effect);
    show("droSelect", free && !effect && !hdr);
    show("effectSelect", free && !raw);
    show("hdrSelect", free && !raw && !effect);
    if (!free) note("colorNote", "En este modo la cámara decide el color.", toP);
    else if (raw) note("colorNote", "Los efectos y el HDR solo funcionan guardando en JPEG.", ["Guardar solo JPEG", "storageFormat", "jpeg"]);
    else if (effect) note("colorNote", "Con un efecto puesto no se aplican estilo, DRO ni HDR.", ["Quitar el efecto", "pictureEffect", "off"]);
    else note("colorNote", "");

    show("afModeSelect", !scene);
    show("areaSelect", !scene);
    note("focusNote", scene ? "En esta escena la cámara elige el área de enfoque y el modo AF." : "", toP);

    show("driveSelect", choice("driveSelect"));
    show("selfTimerSelect", choice("selfTimerSelect"));
    show("flashSelect", choice("flashSelect"));
    if (exp.driveMode === "bracket") show("bracketCountSelect", choice("bracketCountSelect"));
    if (scene) note("shootNote", mode === "sports" ? "En Deportes la cámara dispara siempre en ráfaga." : "En esta escena no hay ráfaga ni bracket.", toP);
    else if (hdr) note("shootNote", "Con HDR no hay ráfaga, bracket ni autodisparador.", ["Quitar el HDR", "hdr", "off"]);
    else note("shootNote", "");

    show("storageSelect", choice("storageSelect"));
    note("fileNote", isMultiShot(mode) ? "Esta escena solo guarda en JPEG." : "", toP);
  }

  function updateAdvanced(st, exp, sup) {
    ADV_SELECTS.forEach(function (d) {
      populateSelect(document.getElementById(d[0]), offered(d[1], sup[d[1]], exp), exp[d[2]], function (v) { return esLabel(d[1], v); });
    });
    updateFlexPoint(exp.focusPoint);
    updateColor(exp, sup);

    var drive = exp.driveMode || "";
    document.querySelectorAll(".field[data-drive]").forEach(function (f) {
      var show = f.dataset.drive === drive &&
        (!f.dataset.bracketMode || exp.bracketMode === f.dataset.bracketMode);
      f.hidden = !show;
    });
    updateLocks(exp);

    var af = st.lastAf || {};
    var afEl = document.getElementById("afResult");
    if (af.known) {
      setBadge(afEl, "AF: " + (af.ok ? "enfocado" : "sin enfoque") +
        (af.ageMs >= 0 ? " · hace " + Math.round(af.ageMs / 1000) + " s" : ""),
        af.ok ? "good" : "bad", af.ok ? "i-check-circle" : "i-x-circle");
    } else {
      setBadge(afEl, "AF: --", null, "i-focus");
    }

    var touch = st.touchAf || {};
    var restoreBtn = document.getElementById("afRestoreBtn");
    restoreBtn.disabled = !touch.savedArea;
    restoreBtn.title = touch.savedArea
      ? "Vuelve al área de enfoque anterior: " + esLabel("focusAreaMode", touch.savedArea)
      : "Vuelve al área de enfoque que había antes del toque";

    var mag = st.magnify || {};
    magOn = !!mag.on;
    var magBtn = document.getElementById("magBtn");
    setBtn(magBtn, magOn ? "Lupa: activa" : "Lupa");
    setPressed(magBtn, magOn);

    histSupported = !!(st.histogram && st.histogram.available);
    document.getElementById("histBtn").hidden = !histSupported;
    setPressed(document.getElementById("histBtn"), histVisible);
    document.getElementById("histCanvas").hidden = !(histSupported && histVisible);
  }

  var lastSaved = -1;
  var lastLost = -1;
  var lastFailed = -1;
  var savingShots = 0;
  var failedUntil = 0;
  var ownNetwork = false;

  document.getElementById("netBtn").addEventListener("click", async function (e) {
    var btn = e.currentTarget;
    var toOwn = !ownNetwork;
    btn.disabled = true;
    try {
      var res = await fetch("/api/network?mode=" + (toOwn ? "own" : "home"), { method: "POST", headers: { "X-A6000-Remote": "1" } });
      if (!res.ok) throw new Error("HTTP " + res.status);
      setFeedback(toOwn
        ? "Mira la pantalla de la cámara y escanea el QR. Si nadie se conecta en 3 minutos, vuelve a la Wi-Fi anterior."
        : "La cámara vuelve a la Wi-Fi de casa.");
    } catch (err) {
      setFeedback("No se pudo cambiar de red", true);
    }
    setTimeout(function () { btn.disabled = false; }, 3000);
  });

  async function refreshStatus() {
    var connPill = document.getElementById("connPill");
    var connText = document.getElementById("connText");
    try {
      var res = await fetch("/api/status", { cache: "no-store" });
      var st = await res.json();

      connPill.className = "estado-pill is-online";
      connText.textContent = st.ip + ":" + st.port + (st.adbActive ? " · ADB" : "");
      var batOk = st.batteryPct >= 0;
      document.getElementById("batText").textContent = batOk ? st.batteryPct + "%" : "--%";
      document.getElementById("batFill").setAttribute("width", batOk ? (12 * Math.min(100, st.batteryPct) / 100).toFixed(1) : "0");
      document.getElementById("batPill").classList.toggle("is-low", batOk && st.batteryPct <= 20);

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
      curExp = exp;

      var evRange = document.getElementById("evRange");
      evStepCur = evStep;
      // Mientras se arrastra (o acaba de enviarse) el EV, el status no pisa el valor del usuario
      if (!evBusy()) {
        if (exp.evMin !== undefined && exp.evMax !== undefined && exp.evMax > exp.evMin) {
          evRange.min = exp.evMin;
          evRange.max = exp.evMax;
          evRange.value = exp.ev || 0;
        }
        document.getElementById("evVal").textContent = evText;
        evSync();
      }

      populateSelect(document.getElementById("isoSelect"), sup.iso, exp.iso, function (v) {
        return Number(v) === 0 ? "Auto" : "ISO " + v;
      });
      populateSelect(document.getElementById("wbSelect"), sup.wb, exp.wb, labeler("wb"));
      populateSelect(document.getElementById("focusSelect"), sup.focusMode, exp.focusMode, labeler("focusMode"));
      populateSelect(document.getElementById("driveSelect"), offered("driveMode", sup.driveMode, exp), exp.driveMode, labeler("driveMode"));
      populateSelect(document.getElementById("colorSelect"), sup.colorMode, exp.colorMode, labeler("colorMode"));
      populateSelect(document.getElementById("selfTimerSelect"), offered("selfTimer", sup.selfTimer, exp), exp.selfTimer, function (v) {
        return Number(v) === 0 ? "Off" : v + " s";
      });

      try {
        updateAdvanced(st, exp, sup);
      } catch (e) {
        if (window.console) console.warn("updateAdvanced", e);
      }

      updateStack(st);
      var tl = st.timelapse || {};
      var tlBadge = document.getElementById("tlStateBadge");
      setBadge(tlBadge, tl.active ? "Activo" : "Inactivo", tl.active ? "good" : null, "i-timer");
      document.getElementById("tabTlDot").hidden = !tl.active;
      document.getElementById("tlStartBtn").disabled = !!tl.active;
      document.getElementById("tlStopBtn").disabled = !tl.active;
      var target = tl.target || 0;
      var done = tl.done || 0;
      document.getElementById("tlProgressText").textContent =
        done + " / " + (target > 0 ? target : "∞") + (tl.failed > 0 ? " · " + tl.failed + " fallidas" : "");
      var prog = document.getElementById("tlProgress");
      prog.max = target > 0 ? target : 100;
      prog.value = target > 0 ? Math.min(target, done) : (tl.active ? (done * 10) % 100 : 0);

      document.getElementById("sysModel").textContent = st.model || "--";
      document.getElementById("sysFw").textContent = st.firmware || "--";
      document.getElementById("sysSerial").textContent = st.serial || "--";
      document.getElementById("sysWifi").textContent = st.wifiSsid || "--";
      ownNetwork = !!(st.network && st.network.own);
      document.getElementById("netHint").textContent = ownNetwork
        ? "Conectado a la red de la cámara. Al volver a la Wi-Fi de casa, conecta también este dispositivo a ella."
        : "Para usar el mando sin router: la cámara crea su Wi-Fi y enseña en su pantalla un código QR para entrar. También con el botón Fn de la cámara.";
      setBtn(document.getElementById("netBtn"), ownNetwork ? "Volver a la Wi-Fi de casa" : "Crear la red de la cámara", "i-wifi");
      updateShots(st.shot || {});

      var isShooting = !!(st.shot && st.shot.shooting);
      if (st.preview && st.preview.available) {
        if (wasOffline || (wasShooting && !isShooting)) {
          restartMjpegStream();
        } else {
          startMjpegIfNeeded();
        }
        wasOffline = false;
        wasShooting = isShooting;

        if (!liveEnabled || inGallery) {
          setFps("Pausado", null, "i-pause");
          stalledPolls = 0;
        } else if (isShooting && !st.shot.timerMs) {
          setFps("Capturando...", "warn", "i-aperture");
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
          if (mjpegActive) setFps(liveFpsText(), "good", "i-radio");
          else setFps("Reconectando...", null, "i-radio");
        }
      } else {
        wasOffline = false;
        wasShooting = isShooting;
        setFps("Monitor cámara", null, "i-radio");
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

  // La cámara captura la foto y la escribe después: solo se da por buena cuando está en la tarjeta
  var timerEnd = 0;
  var timerTick = null;

  function showCountdown() {
    var left = Math.ceil((timerEnd - Date.now()) / 1000);
    if (left > 0) {
      setFeedback("Foto en " + left + " s. Dispara otra vez para cancelar.", false);
    } else {
      clearInterval(timerTick);
      timerTick = null;
    }
  }

  // Autodisparador: el estado llega cada 1,8 s; entre medias la cuenta sigue aquí
  function updateCountdown(ms) {
    timerEnd = ms > 0 ? Date.now() + ms : 0;
    if (ms > 0 && !timerTick) {
      timerTick = setInterval(showCountdown, 500);
      showCountdown();
    } else if (!ms && timerTick) {
      clearInterval(timerTick);
      timerTick = null;
    }
  }

  function updateShots(shot) {
    updateCountdown(shot.timerMs || 0);
    var saved = shot.saved || 0;
    var lost = shot.lost || 0;
    var saving = shot.saving || 0;
    var failed = shot.failed || 0;
    var known = lastSaved >= 0;
    // Que el aviso de otra foto no tape enseguida el de la que ha fallado
    var quiet = Date.now() < failedUntil;
    document.getElementById("sysShots").textContent = (shot.total || 0) + (lost ? " · " + lost + " sin guardar" : "");
    if (saving > 0 && saving !== savingShots && !quiet) {
      setFeedback(saving === 1 ? "Guardando la foto..." : "Guardando " + saving + " fotos...", false);
    }
    savingShots = saving;
    // Un contador que baja es la app reiniciada: se toma como nuevo punto de partida
    if (known && saved > lastSaved) {
      if (!saving && !quiet) setFeedback(saved - lastSaved === 1 ? "Foto guardada" : "Fotos guardadas", false);
      awaitNewPhotos(saved - lastSaved);
    }
    if (known && lost > lastLost) {
      var n = lost - lastLost;
      setFeedback((n === 1 ? "Una foto no se ha guardado" : n + " fotos no se han guardado") +
        " en la tarjeta. Si se repite, apaga la cámara y saca la batería.", true);
    }
    if (known && failed > lastFailed) {
      setFeedback("La cámara ha cancelado un disparo: esa foto no se ha hecho. Espera un poco y repítela.", true);
      failedUntil = Date.now() + 8000;
    }
    lastSaved = saved;
    lastLost = lost;
    lastFailed = failed;
  }

  // El stream solo corre con el visor a la vista: no pausado por el usuario, fuera de Galería y con la página visible
  function streamWanted() {
    return liveEnabled && !inGallery && !document.hidden;
  }

  // Visor: la cámara envía como mucho dos fotogramas sin confirmar, y se confirman al pintarlos. Así, con mala red
  // o un dispositivo lento bajan los fotogramas por segundo, pero no crece el retraso.
  var ACK = new Uint8Array([1]);
  var liveWs = null;
  var liveRetry = null;
  var liveBeat = null;
  var liveUrl = null;
  var paintingUrl = null;
  var nextFrame = null;
  var liveCount = 0;
  var liveSince = 0;
  var liveBase = null;
  var liveDelay = 0;

  function ackFrame() {
    if (liveWs && liveWs.readyState === 1) liveWs.send(ACK);
  }

  function painted(ok) {
    if (!paintingUrl) return;
    if (ok) {
      if (liveUrl) URL.revokeObjectURL(liveUrl);
      liveUrl = paintingUrl;
      liveCount++;
      previewImg.hidden = false;
      previewEmpty.hidden = true;
    } else {
      URL.revokeObjectURL(paintingUrl);
    }
    paintingUrl = null;
    ackFrame();
    var buf = nextFrame;
    nextFrame = null;
    if (buf) paintFrame(buf);
  }
  previewImg.addEventListener("load", function () { painted(true); });
  previewImg.addEventListener("error", function () { painted(false); });

  function paintFrame(buf) {
    if (paintingUrl) { nextFrame = buf; return; }
    paintingUrl = URL.createObjectURL(new Blob([new Uint8Array(buf, 8)], { type: "image/jpeg" }));
    previewImg.src = paintingUrl;
  }

  // Los relojes no coinciden: el retraso se cuenta sobre el fotograma que menos ha tardado en llegar
  function noteDelay(buf) {
    var v = new DataView(buf);
    var diff = performance.now() - (v.getUint32(0) * 4294967296 + v.getUint32(4));
    if (liveBase === null || diff < liveBase) liveBase = diff;
    liveDelay += (diff - liveBase - liveDelay) * 0.1;
  }

  function liveFpsText() {
    var now = performance.now();
    var fps = liveSince ? Math.round(liveCount * 1000 / (now - liveSince)) : 0;
    liveSince = now;
    liveCount = 0;
    return fps ? fps + " fps" + (liveDelay >= 100 ? " · +" + Math.round(liveDelay) + " ms" : "") : "EN VIVO";
  }

  function restartMjpegStream() {
    stopMjpeg();
    startMjpegIfNeeded();
  }

  function startMjpegIfNeeded() {
    if (!streamWanted() || mjpegActive) return;
    mjpegActive = true;
    stalledPolls = 0;
    liveSince = 0;
    liveCount = 0;
    liveBase = null;
    liveDelay = 0;
    paintingUrl = null;
    nextFrame = null;
    var ws = liveWs = new WebSocket("ws://" + location.host + "/live");
    ws.binaryType = "arraybuffer";
    ws.onmessage = function (e) {
      if (ws !== liveWs) return;
      noteDelay(e.data);
      paintFrame(e.data);
    };
    ws.onclose = function () {
      if (ws !== liveWs) return;
      stopMjpeg();
      liveRetry = setTimeout(startMjpegIfNeeded, 700);
    };
    // Sin fotogramas (durante un disparo) no hay confirmaciones: el latido evita que la cámara cierre
    liveBeat = setInterval(function () {
      if (ws.readyState === 1) ws.send(new Uint8Array(0));
    }, 2000);
  }

  function stopMjpeg() {
    clearTimeout(liveRetry);
    if (!mjpegActive) return;
    mjpegActive = false;
    clearInterval(liveBeat);
    var ws = liveWs;
    liveWs = null;
    ws.close();
  }

  liveToggleBtn.addEventListener("click", function () {
    liveEnabled = !liveEnabled;
    setBtn(liveToggleBtn, liveEnabled ? "Pausar visor" : "Reanudar visor", liveEnabled ? "i-pause" : "i-play");
    if (streamWanted()) {
      startMjpegIfNeeded();
    } else {
      stopMjpeg();
    }
  });

  document.addEventListener("visibilitychange", function () {
    if (document.hidden) {
      stopMjpeg();
    } else {
      startMjpegIfNeeded();
    }
  });

  document.getElementById("afBtn").addEventListener("click", function () {
    apiPost("/api/af");
  });
  document.getElementById("shootAfBtn").addEventListener("click", function () {
    apiPost("/api/shoot?af=1");
  });
  document.getElementById("shootBtn").addEventListener("click", function () {
    apiPost("/api/shoot?af=0");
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
      apiPost("/api/shoot?af=1");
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

  (function () {
    var sel = document.getElementById("recipeSelect");
    sel.addEventListener("change", function () {
      if (!RECIPES[sel.value]) return;
      var v = recipeValues(sel.value);
      var p = apiPost("/api/recipe?" + Object.keys(v).map(function (k) { return k + "=" + encodeURIComponent(v[k]); }).join("&"));
      if (sel._ui) sel._ui.track(p);
    });
  })();

  document.querySelectorAll("select[data-setting]").forEach(function (sel) {
    sel.addEventListener("change", function () {
      var key = sel.dataset.setting;
      var p = apiPost("/api/setting?key=" + encodeURIComponent(key) + "&value=" + encodeURIComponent(sel.value));
      if (sel._ui) sel._ui.track(p);
    });
  });

  // La camara a veces ignora un ajuste (p. ej. en modo Auto): se avisa si no se aplico
  document.querySelectorAll("select.adv-select").forEach(function (sel) {
    sel.addEventListener("change", function () {
      var expKey = sel.dataset.exp;
      var wanted = sel.value;
      setTimeout(async function () {
        try {
          var res = await fetch("/api/status", { cache: "no-store" });
          var st = await res.json();
          var now = (st.exposure || {})[expKey];
          if (now !== undefined && String(now) !== String(wanted)) {
            var ex = st.exposure || {};
            var why = "La cámara no aplicó el ajuste (bloqueado por el modo o el drive actual)";
            if (expKey === "pictureEffect" && ex.storageFormat && ex.storageFormat !== "jpeg") {
              why = "El efecto de imagen solo funciona en JPEG: cambia el formato (ahora RAW o RAW+JPEG)";
            } else if (ex.sceneMode === "auto") {
              why = "La cámara no aplicó el ajuste: el modo Auto lo bloquea, usa P/A/S/M";
            }
            setFeedback(why, true);
          }
        } catch (e) {}
      }, 1100);
    });
  });

  // Controles visibles de ajuste (slider / segmentado / chips).
  // Cada <select data-ui> sigue en el DOM como fuente de verdad (oculto con .visually-hidden): el control
  // visible se pinta a partir de sus <option>, escribe select.value y dispara su evento change, que es el
  // flujo que ya envía el ajuste. populateSelect llama a ui.refresh() para sincronizar en sentido contrario.
  var SEG_MAX = 4;
  var reduceMotion = !!(window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches);

  // Iconos opcionales por valor (clave de ajuste -> [regex sobre el valor, id del sprite])
  var OPT_ICONS = {
    wb: [
      [/^auto$/, "i-wand"], [/^daylight$/, "i-sun"], [/shade/, "i-shade"], [/cloud/, "i-cloud"],
      [/incandescent/, "i-lightbulb"], [/fluorescent/, "i-tube"], [/flash/, "i-zap"], [/custom/, "i-sliders"],
      [/color-temp/, "i-thermometer"], [/underwater/, "i-droplet"], [/twilight/, "i-sunset"]
    ],
    colorMode: [[/portrait/, "i-user"], [/landscape/, "i-mountain"], [/sunset/, "i-sunset"], [/night/, "i-moon"]],
    sceneMode: [
      [/portrait/, "i-user"], [/landscape/, "i-mountain"], [/sunset/, "i-sunset"], [/night/, "i-moon"],
      [/macro/, "i-zoom-in"], [/sports/, "i-zap"]
    ]
  };

  function isoStop(v) {
    var x = Number(v) / 100;
    return x >= 1 && x === Math.floor(x) && (x & (x - 1)) === 0;
  }

  // Marcas y etiquetas de los sliders discretos (sin entrada: una marca por opción si hay pocas)
  var SLIDER_CFG = {
    iso: {
      tick: function (o) { return isoStop(o.value); },
      label: function (o) { return isoStop(o.value) && Math.log2(Number(o.value) / 100) % 2 === 0 ? o.value : ""; }
    },
    bracketStep: {
      tick: function () { return true; },
      label: function (o) { return (Number(o.value) / 10).toFixed(1).replace(".", ","); }
    }
  };

  // "P (Programa)" -> "P", "Grande (L)" -> "L", "AF-A (automático)" -> "AF-A"
  function shortLabel(label) {
    var m = /^(.*?)\s*\((.+)\)$/.exec(label);
    if (!m) return label;
    return m[2].length <= 2 ? m[2] : m[1];
  }

  function optIcon(key, value) {
    var rules = OPT_ICONS[key] || [];
    var v = String(value).toLowerCase();
    for (var i = 0; i < rules.length; i++) {
      if (rules[i][0].test(v)) return rules[i][1];
    }
    return "";
  }

  function readOptions(sel) {
    var list = [];
    for (var i = 0; i < sel.options.length; i++) {
      var o = sel.options[i];
      if (o.value !== "") list.push({ value: o.value, label: o.textContent });
    }
    if (sel.dataset.sort === "num") list.sort(function (a, b) { return Number(a.value) - Number(b.value); });
    return list;
  }

  // Grupo de radios (segmentado o chips): un solo tab stop, flechas mueven la selección
  function makeRadios(ui, opts, cls, optCls, compact) {
    var el = document.createElement("div");
    el.className = cls;
    el.setAttribute("role", "radiogroup");
    el.setAttribute("aria-labelledby", ui.labelId);
    var btns = opts.map(function (o) {
      var b = document.createElement("button");
      b.type = "button";
      b.className = optCls;
      b.tabIndex = -1;
      b.setAttribute("role", "radio");
      b.setAttribute("aria-checked", "false");
      b.dataset.value = o.value;
      var ic = CARD_PICS[ui.key] ? "" : optIcon(ui.key, o.value);
      var text = compact ? shortLabel(o.label) : o.label;
      b.innerHTML = (ic ? iconSvg(ic) : "") + "<span></span>";
      b.lastChild.textContent = text;
      if (text !== o.label) {
        b.title = o.label;
        b.setAttribute("aria-label", o.label);
      }
      b.addEventListener("click", function () { ui.choose(o.value); });
      el.appendChild(b);
      return b;
    });
    el.addEventListener("keydown", function (e) {
      var i = btns.indexOf(document.activeElement);
      if (i < 0) return;
      var n = btns.length;
      var t = -1;
      if (e.key === "ArrowRight" || e.key === "ArrowDown") t = (i + 1) % n;
      else if (e.key === "ArrowLeft" || e.key === "ArrowUp") t = (i - 1 + n) % n;
      else if (e.key === "Home") t = 0;
      else if (e.key === "End") t = n - 1;
      if (t < 0) return;
      e.preventDefault();
      btns[t].focus();
      ui.schedule(opts[t].value);
    });
    return {
      el: el,
      // Marca la opción activa (si la hay) y deja ese botón como único tab stop
      set: function (v) {
        var hit = -1;
        btns.forEach(function (b, i) {
          var on = b.dataset.value === String(v);
          if (on) hit = i;
          b.setAttribute("aria-checked", on ? "true" : "false");
        });
        btns.forEach(function (b, i) { b.tabIndex = i === (hit < 0 ? 0 : hit) ? 0 : -1; });
        return hit >= 0 ? btns[hit] : null;
      }
    };
  }

  function makeSegmented(ui, opts) {
    return makeRadios(ui, opts, "ui-seg", "ui-seg-opt", true);
  }

  // Tarjetas con un dibujo de lo que hace cada opción, sobre un encuadre 3:2 de 300x200.
  // Los recuadros de enfoque son los que devuelve la cámara para cada área.
  var AREA_W = 45, AREA_H = 34;
  function box(w, h, extra) {
    return '<rect x="' + (300 - w) / 2 + '" y="' + (200 - h) / 2 + '" width="' + w + '" height="' + h + '" rx="4"' + (extra || "") + "/>";
  }
  function grid(cols, rows, x, y, stepX, stepY) {
    var out = "";
    for (var i = 0; i < cols * rows; i++) {
      out += '<rect x="' + (x + (i % cols) * stepX) + '" y="' + (y + Math.floor(i / cols) * stepY) +
        '" width="' + (stepX - 5) + '" height="' + (stepY - 5) + '" rx="4"/>';
    }
    return out;
  }
  function circle(r, extra) { return '<circle cx="150" cy="100" r="' + r + '"' + (extra || "") + "/>"; }
  function frame(x, y, opacity) {
    return '<rect class="solid" x="' + x + '" y="' + y + '" width="84" height="60" rx="6" fill-opacity="' + opacity + '"/>';
  }
  var DASH = ' stroke-dasharray="10 8" fill="none"';
  var CARD_PICS = {
    focusAreaMode: {
      "multi": grid(5, 5, 32, 18, 47.4, 33),
      "center": box(AREA_W, AREA_H),
      "flex-spot": box(AREA_W, AREA_H)
    },
    meteringMode: {
      "multi": grid(6, 4, 14, 14, 46, 44),
      "center-weighted": circle(80, DASH) + circle(42),
      "center-spot": circle(16)
    },
    driveMode: {
      "single": frame(108, 70, 0.35),
      "burst": frame(60, 40, 0.15) + frame(84, 56, 0.25) + frame(108, 72, 0.35) + frame(132, 88, 0.5),
      "bracket": frame(14, 70, 0.1) + frame(108, 70, 0.4) + frame(202, 70, 0.85)
    },
    aspectRatio: { "3:2": box(222, 148), "16:9": box(222, 125) },
    imageSize: {
      "large": box(240, 160),
      "midium": box(240, 160, DASH) + box(170, 113),
      "small": box(240, 160, DASH) + box(120, 80)
    }
  };

  CARD_PICS.recipe = {};
  Object.keys(RECIPES).forEach(function (id) {
    var p = RECIPES[id].pic;
    CARD_PICS.recipe[id] = '<rect width="300" height="200" stroke="none" fill="' + p[0] + '"/>' +
      '<circle cx="205" cy="82" r="34" stroke="none" fill="' + p[1] + '"/>' +
      '<path d="M0 140 90 88l70 52 60-28 80 42v46H0z" stroke="none" fill="' + p[2] + '"/>';
  });

  function makeCards(ui, opts) {
    var radios = makeRadios(ui, opts, "ui-cards", "ui-card", false);
    if (ui.key === "recipe") radios.el.classList.add("is-recipes");
    else radios.el.style.setProperty("--n", opts.length);
    radios.el.querySelectorAll(".ui-card").forEach(function (b) {
      b.insertAdjacentHTML("afterbegin", '<svg class="ui-card-pic" viewBox="0 0 300 200"' +
        (ui.key === "recipe" ? ' preserveAspectRatio="xMidYMid slice"' : "") + ' aria-hidden="true"><g>' +
        ((CARD_PICS[ui.key] || {})[b.dataset.value] || "") + "</g></svg>");
    });
    return radios;
  }

  // El dibujo de "Punto flexible" muestra dónde está el punto ahora: "x,y" de -1000 a 1000 desde el centro
  function updateFlexPoint(point) {
    var g = document.querySelector('.ui-card[data-value="flex-spot"] g');
    var p = String(point || "").split(",").map(Number);
    if (!g || p.length !== 2 || isNaN(p[0]) || isNaN(p[1])) return;
    var maxX = (300 - AREA_W) / 2, maxY = (200 - AREA_H) / 2;
    var x = Math.max(-maxX, Math.min(maxX, p[0] * 0.15));
    var y = Math.max(-maxY, Math.min(maxY, p[1] * 0.1));
    g.setAttribute("transform", "translate(" + x.toFixed(1) + " " + y.toFixed(1) + ")");
  }

  function makeChips(ui, opts) {
    return makeRadios(ui, opts, "ui-chips", "ui-chip", false);
  }

  // Segmentado con las opciones destacadas (data-lead) y el resto como chips debajo; una sola selección
  function makeSplit(ui, lead, rest) {
    var el = document.createElement("div");
    el.className = "ui-split";
    var a = makeSegmented(ui, lead);
    var b = makeChips(ui, rest);
    el.appendChild(a.el);
    el.appendChild(b.el);
    return { el: el, set: function (v) { a.set(v); b.set(v); } };
  }

  // Slider discreto sobre la lista de opciones (índice 0 = primera): el valor se envía al soltar, no al arrastrar
  function makeSlider(ui, opts) {
    var cfg = SLIDER_CFG[ui.key] || {};
    var n = opts.length;
    var root = document.createElement("div");
    root.className = "ui-slider";
    root.innerHTML =
      '<span class="ui-slider-val"></span>' +
      '<div class="ui-slider-row">' +
      '<button type="button" class="btn-sec ui-step" aria-label="Valor anterior" title="Menos">' + iconSvg("i-minus") + "</button>" +
      '<div class="ui-slider-main"><input type="range" min="0" max="' + (n - 1) + '" step="1" value="0">' +
      '<div class="ui-ticks" aria-hidden="true"></div><div class="ui-tick-labels" aria-hidden="true"></div></div>' +
      '<button type="button" class="btn-sec ui-step" aria-label="Valor siguiente" title="Más">' + iconSvg("i-plus") + "</button>" +
      "</div>";
    var val = root.querySelector(".ui-slider-val");
    var input = root.querySelector("input");
    var ticks = root.querySelector(".ui-ticks");
    var labels = root.querySelector(".ui-tick-labels");
    var steps = root.querySelectorAll(".ui-step");
    input.setAttribute("aria-labelledby", ui.labelId);

    opts.forEach(function (o, i) {
      var f = n > 1 ? i / (n - 1) : 0;
      if (cfg.tick ? cfg.tick(o) : n <= 12) {
        var t = document.createElement("span");
        t.className = "ui-tick";
        t.style.setProperty("--f", f);
        ticks.appendChild(t);
      }
      var txt = cfg.label ? cfg.label(o) : "";
      if (txt) {
        var l = document.createElement("span");
        l.className = "ui-tick-label";
        l.style.setProperty("--f", f);
        l.textContent = txt;
        labels.appendChild(l);
      }
    });

    function paint(i) {
      var text = i >= 0 && opts[i] ? opts[i].label : "--";
      if (i >= 0) {
        input.value = i;
        input.style.setProperty("--f", n > 1 ? i / (n - 1) : 0);
      }
      val.textContent = text;
      input.setAttribute("aria-valuetext", text);
    }
    function commit() {
      ui.choose(opts[Number(input.value)].value);
    }
    function nudge(d) {
      var i = Math.max(0, Math.min(n - 1, Number(input.value) + d));
      if (i === Number(input.value)) return;
      paint(i);
      ui.schedule(opts[i].value);
    }

    input.addEventListener("pointerdown", function () { ui.markActive(); });
    input.addEventListener("input", function () { ui.markActive(); paint(Number(input.value)); });
    input.addEventListener("change", commit);
    input.addEventListener("pointercancel", function () { ui.active = false; });
    input.addEventListener("pointerup", function () { setTimeout(function () { ui.active = false; }, 60); });
    steps[0].addEventListener("click", function () { nudge(-1); });
    steps[1].addEventListener("click", function () { nudge(1); });

    return {
      el: root,
      set: function (v) {
        var i = -1;
        opts.forEach(function (o, k) { if (o.value === String(v)) i = k; });
        paint(i);
      }
    };
  }

  function enhanceSelect(sel) {
    var field = sel.closest(".field");
    var label = field && field.querySelector('label[for="' + sel.id + '"]');
    if (!label) return;
    if (!label.id) label.id = sel.id + "Label";
    sel.classList.add("visually-hidden");
    sel.tabIndex = -1;
    sel.setAttribute("aria-hidden", "true");
    var wrap = document.createElement("div");
    wrap.className = "ui-ctl";
    sel.insertAdjacentElement("afterend", wrap);

    var ui = {
      sel: sel,
      wrap: wrap,
      key: sel.dataset.setting || sel.dataset.key,
      labelId: label.id,
      sig: "",
      comp: null,
      active: false,
      activeAt: 0,
      holdUntil: 0,
      timer: null
    };

    // Interacción en curso o envío reciente: el status no debe pisar el valor
    ui.holding = function () {
      return (ui.active && Date.now() - ui.activeAt < 10000) || Date.now() < ui.holdUntil;
    };
    ui.markActive = function () {
      ui.active = true;
      ui.activeAt = Date.now();
    };
    // Elige un valor: actualiza select y control, y dispara el change que envía el ajuste
    ui.choose = function (v) {
      clearTimeout(ui.timer);
      ui.active = false;
      if (ui.comp) ui.comp.set(v);
      if (sel.value === v) return;
      sel.value = v;
      ui.holdUntil = Date.now() + 8000;
      sel.dispatchEvent(new Event("change", { bubbles: true }));
    };
    // Teclado y botones -/+: se refleja al momento y se envía cuando se deja de pulsar
    ui.schedule = function (v) {
      if (ui.comp) ui.comp.set(v);
      ui.markActive();
      clearTimeout(ui.timer);
      ui.timer = setTimeout(function () { ui.choose(v); }, 300);
    };
    // Al terminar el envío se libera el valor tras un margen para que la cámara lo aplique
    ui.track = function (p) {
      var done = function () { ui.holdUntil = Date.now() + 300; };
      p.then(done, done);
    };

    function kindFor(opts) {
      var pref = sel.dataset.ui;
      if (!opts.length) return "empty";
      if (pref === "slider" && opts.length >= 2) return "slider";
      if (pref === "cards" && CARD_PICS[ui.key]) return "cards";
      if (pref === "segmented" && opts.length <= SEG_MAX) return "segmented";
      return sel.dataset.lead ? "split" : "chips";
    }

    function build(kind, opts) {
      wrap.textContent = "";
      wrap.dataset.kind = kind;
      ui.comp = null;
      if (kind === "empty") {
        var span = document.createElement("span");
        span.className = "ui-empty";
        span.textContent = "--";
        wrap.appendChild(span);
        return;
      }
      if (kind === "slider") ui.comp = makeSlider(ui, opts);
      else if (kind === "segmented") ui.comp = makeSegmented(ui, opts);
      else if (kind === "cards") ui.comp = makeCards(ui, opts);
      else if (kind === "split") {
        var lead = sel.dataset.lead.split(",");
        var first = lead.map(function (v) {
          return opts.filter(function (o) { return o.value === v; })[0];
        }).filter(Boolean);
        var rest = opts.filter(function (o) { return first.indexOf(o) < 0; });
        ui.comp = !first.length ? makeChips(ui, opts) : (!rest.length ? makeSegmented(ui, first) : makeSplit(ui, first, rest));
      } else ui.comp = makeChips(ui, opts);
      wrap.appendChild(ui.comp.el);
      var hint = document.createElement("p");
      hint.className = "soft adv-hint";
      wrap.appendChild(hint);
      var paint = ui.comp.set;
      ui.comp.set = function (v) {
        paint(v);
        var text = hintFor(ui.key, v);
        if (hint.textContent !== text) hint.textContent = text;
        hint.hidden = !text;
      };
      ui.comp.set(sel.value);
    }

    // Repinta solo si cambian las opciones; si no, solo sincroniza el valor (sin tocar el DOM)
    ui.refresh = function () {
      var opts = readOptions(sel);
      var kind = kindFor(opts);
      var sig = kind + "|" + JSON.stringify(opts);
      if (sig !== ui.sig) {
        ui.sig = sig;
        build(kind, opts);
      }
      wrap.classList.toggle("is-disabled", sel.disabled);
      var ctl = wrap.querySelectorAll("button, input");
      for (var i = 0; i < ctl.length; i++) ctl[i].disabled = sel.disabled;
      if (ui.comp && !ui.holding()) ui.comp.set(sel.value);
    };

    // El label sigue nombrando el control: al pulsarlo se enfoca el control visible
    label.addEventListener("click", function (e) {
      e.preventDefault();
      var t = wrap.querySelector('[tabindex="0"], input');
      if (t) t.focus();
    });
    if (window.MutationObserver) {
      new MutationObserver(function () { ui.refresh(); }).observe(sel, { attributes: true, attributeFilter: ["disabled"] });
    }

    sel._ui = ui;
    ui.refresh();
  }

  document.querySelectorAll("select[data-ui]").forEach(enhanceSelect);

  // Altura real de la cabecera (puede partirse en dos filas): el panel de pestañas se pega justo debajo
  (function () {
    var bar = document.querySelector(".topbar");
    function sync() { document.documentElement.style.setProperty("--topbar-h", bar.offsetHeight + "px"); }
    sync();
    if (window.ResizeObserver) new ResizeObserver(sync).observe(bar);
    else window.addEventListener("resize", sync);
  })();

  // Panel de pestañas de icono (patrón tabs de WAI-ARIA, activación automática, roving tabindex).
  // Sirve para varios paneles independientes: cada uno con su raíz, su clave de localStorage y,
  // opcionalmente, un título (.tabs-title) y un callback al cambiar de pestaña.
  function initTabs(root, storageKey, onSelect) {
    var btns = Array.prototype.slice.call(root.querySelectorAll('[role="tab"]'));
    var title = root.querySelector(".tabs-title");

    function select(btn, focus) {
      btns.forEach(function (b) {
        var on = b === btn;
        b.setAttribute("aria-selected", on ? "true" : "false");
        b.tabIndex = on ? 0 : -1;
        document.getElementById(b.getAttribute("aria-controls")).hidden = !on;
      });
      if (title) title.textContent = btn.getAttribute("aria-label");
      if (focus) btn.focus();
      try { localStorage.setItem(storageKey, btn.dataset.tab); } catch (e) {}
      if (onSelect) onSelect(btn);
    }

    btns.forEach(function (btn, i) {
      btn.addEventListener("click", function () { select(btn, false); });
      btn.addEventListener("keydown", function (e) {
        var n = btns.length;
        var t = -1;
        if (e.key === "ArrowRight") t = (i + 1) % n;
        else if (e.key === "ArrowLeft") t = (i - 1 + n) % n;
        else if (e.key === "Home") t = 0;
        else if (e.key === "End") t = n - 1;
        if (t < 0) return;
        e.preventDefault();
        select(btns[t], true);
      });
    });

    var saved = null;
    try { saved = localStorage.getItem(storageKey); } catch (e) {}
    select(btns.filter(function (b) { return b.dataset.tab === saved; })[0] || btns[0], false);
  }

  initTabs(document.getElementById("settingsTabs"), "a6000-tab");

  // Visor / Galería: las herramientas de la pestaña activa se muestran en la fila de pestañas, y al entrar en
  // Galería se detiene el stream MJPEG (sin tocar liveEnabled: al volver al visor se reanuda solo si el usuario no lo pausó).
  initTabs(document.getElementById("viewTabs"), "a6000-view", function (btn) {
    document.querySelectorAll("#viewTabs [data-tab-for]").forEach(function (g) {
      g.hidden = g.dataset.tabFor !== btn.dataset.tab;
    });
    var was = inGallery;
    inGallery = btn.dataset.tab === "gallery";
    if (inGallery) stopMjpeg();
    else if (was) startMjpegIfNeeded(); // al arrancar no: lo lanza refreshStatus cuando hay preview
  });

  // Enfoque tactil sobre el visor
  var visorWrap = document.querySelector(".visor-wrap");
  var afBox = document.getElementById("afBox");
  var afBoxTimers = [];

  // Rectangulo realmente ocupado por la imagen (object-fit: contain) en coordenadas de pantalla
  function visibleImageRect() {
    var r = previewImg.getBoundingClientRect();
    var nw = previewImg.naturalWidth;
    var nh = previewImg.naturalHeight;
    if (!nw || !nh || !r.width || !r.height) return null;
    var scale = Math.min(r.width / nw, r.height / nh);
    var w = nw * scale;
    var h = nh * scale;
    return { left: r.left + (r.width - w) / 2, top: r.top + (r.height - h) / 2, width: w, height: h };
  }

  function clearAfBoxTimers() {
    afBoxTimers.forEach(function (t) { clearTimeout(t); });
    afBoxTimers = [];
  }

  function showAfBox(clientX, clientY, imgRect) {
    var wr = visorWrap.getBoundingClientRect();
    var size = Math.max(30, Math.round(imgRect.width * 0.08));
    clearAfBoxTimers();
    afBox.className = "af-box";
    afBox.style.width = size + "px";
    afBox.style.height = size + "px";
    afBox.style.left = Math.round(clientX - wr.left - size / 2) + "px";
    afBox.style.top = Math.round(clientY - wr.top - size / 2) + "px";
    afBox.hidden = false;
  }

  function finishAfBox(focused) {
    afBox.classList.add(focused ? "is-ok" : "is-fail");
    clearAfBoxTimers();
    afBoxTimers.push(setTimeout(function () { afBox.classList.add("is-fading"); }, 1000));
    afBoxTimers.push(setTimeout(function () { afBox.hidden = true; }, 1800));
  }

  visorWrap.addEventListener("click", function (e) {
    if (e.target && e.target.closest && e.target.closest("button")) return;
    if (previewImg.hidden) return;
    var r = visibleImageRect();
    if (!r) return;
    var nx = (e.clientX - r.left) / r.width;
    var ny = (e.clientY - r.top) / r.height;
    if (nx < 0 || nx > 1 || ny < 0 || ny > 1) return;
    if (magOn) {
      setFeedback("Desactiva la lupa para enfocar tocando el visor", true);
      return;
    }
    if (stackPicking) {
      if (stackPoints.length < 20) stackPoints.push({ x: nx, y: ny });
      stackStates = "";
      renderStack();
      return;
    }
    lastTouch = { x: nx, y: ny };
    showAfBox(e.clientX, e.clientY, r);
    apiPost("/api/touchaf?x=" + nx.toFixed(4) + "&y=" + ny.toFixed(4)).then(function (data) {
      finishAfBox(!!(data && data.ok && data.focused));
    });
  });

  // Apilado de enfoque: puntos en coordenadas 0..1 de la imagen, en el orden de disparo
  var stackPoints = [];
  var stackPicking = false;
  var stackActive = false;
  var stackStates = "";

  function renderStack() {
    var marks = document.getElementById("stackMarks");
    var r = previewImg.hidden ? null : visibleImageRect();
    var wr = visorWrap.getBoundingClientRect();
    marks.innerHTML = "";
    if (r) {
      stackPoints.forEach(function (p, i) {
        var m = document.createElement("button");
        var state = stackStates.charAt(i);
        m.type = "button";
        m.className = "stack-mark" + (state === "k" ? " is-ok" : state === "f" ? " is-fail" : "");
        m.textContent = i + 1;
        m.title = "Quitar el punto " + (i + 1);
        m.setAttribute("aria-label", m.title);
        m.disabled = stackActive;
        m.style.left = (r.left - wr.left + p.x * r.width) + "px";
        m.style.top = (r.top - wr.top + p.y * r.height) + "px";
        m.addEventListener("click", function () {
          stackPoints.splice(i, 1);
          stackStates = "";
          renderStack();
        });
        marks.appendChild(m);
      });
    }
    var n = stackPoints.length;
    var ok = stackStates.split("k").length - 1;
    var fail = stackStates.length - ok;
    document.getElementById("stackProgress").textContent = stackActive || stackStates
      ? ok + " de " + n + " fotos" + (fail ? " · " + fail + " sin enfocar o sin foto" : "") + (stackActive ? " · en curso" : "")
      : n + " punto" + (n === 1 ? "" : "s") + (n === 1 ? " · marca al menos 2" : "");
    setBtn(document.getElementById("stackPickBtn"), stackPicking ? "Listo" : "Marcar puntos", stackPicking ? "i-check" : "i-crosshair");
    setPressed(document.getElementById("stackPickBtn"), stackPicking);
    document.getElementById("stackPickBtn").disabled = stackActive;
    document.getElementById("stackClearBtn").disabled = stackActive || !n;
    document.getElementById("stackStartBtn").disabled = stackActive || n < 2;
    document.getElementById("stackStopBtn").disabled = !stackActive;
  }

  function updateStack(st) {
    var s = st.stack || {};
    var was = stackActive;
    stackActive = !!s.active;
    if ((stackActive || was) && s.total === stackPoints.length) stackStates = s.states || "";
    if (stackActive || was) renderStack();
  }

  document.getElementById("stackPickBtn").addEventListener("click", function () {
    stackPicking = !stackPicking;
    if (stackPicking) {
      document.getElementById("tab-live").click();
      visorWrap.scrollIntoView({ block: "nearest" });
      setFeedback("Toca el visor para añadir puntos, de cerca a lejos");
    }
    renderStack();
  });
  document.getElementById("stackClearBtn").addEventListener("click", function () {
    stackPoints = [];
    stackStates = "";
    renderStack();
  });
  document.getElementById("stackStartBtn").addEventListener("click", async function () {
    stackPicking = false;
    stackStates = "";
    var data = await apiPost("/api/stack/start?points=" + encodeURIComponent(stackPoints.map(function (p) {
      return p.x.toFixed(4) + "," + p.y.toFixed(4);
    }).join(";")));
    stackActive = !!(data && data.ok);
    renderStack();
  });
  document.getElementById("stackStopBtn").addEventListener("click", function () { apiPost("/api/stack/stop"); });
  window.addEventListener("resize", renderStack);
  previewImg.addEventListener("load", function () {
    if (stackPoints.length && !document.getElementById("stackMarks").children.length) renderStack();
  });

  document.getElementById("afRestoreBtn").addEventListener("click", function () {
    apiPost("/api/touchaf?restore=1");
  });

  document.getElementById("magBtn").addEventListener("click", function () {
    apiPost("/api/magnify?on=" + (magOn ? "0" : "1") + "&ratio=200&x=" + lastTouch.x.toFixed(4) +
      "&y=" + lastTouch.y.toFixed(4));
  });

  // Histograma en vivo (Y de la camara reducido a 64 barras)
  var histCanvas = document.getElementById("histCanvas");

  function drawHistogram(d) {
    var g = histCanvas.getContext("2d");
    var w = histCanvas.width;
    var h = histCanvas.height;
    g.clearRect(0, 0, w, h);
    if (!d || !d.y || !d.y.length) return;
    var n = d.y.length;
    var bw = w / n;
    var max = 0;
    for (var i = 1; i < n - 1; i++) max = Math.max(max, d.y[i]);
    if (max <= 0) max = 1;
    g.fillStyle = "rgba(255,255,255,0.85)";
    for (var j = 0; j < n; j++) {
      var bh = Math.min(1, d.y[j] / max) * (h - 2);
      g.fillRect(j * bw, h - bh, Math.max(1, bw - 0.5), bh);
    }
    [["r", "rgba(239,68,68,0.9)"], ["g", "rgba(34,197,94,0.9)"], ["b", "rgba(96,165,250,0.9)"]].forEach(function (c) {
      var arr = d[c[0]];
      if (!arr || !arr.length) return;
      var m = 0;
      for (var k = 1; k < arr.length - 1; k++) m = Math.max(m, arr[k]);
      if (m <= 0) return;
      g.strokeStyle = c[1];
      g.beginPath();
      for (var q = 0; q < arr.length; q++) {
        var yy = h - Math.min(1, arr[q] / m) * (h - 2);
        if (q === 0) g.moveTo(0, yy); else g.lineTo(q * bw + bw / 2, yy);
      }
      g.stroke();
    });
  }

  async function pollHistogram() {
    if (!histSupported || !histVisible || document.hidden) return;
    try {
      var res = await fetch("/api/histogram", { cache: "no-store" });
      drawHistogram(await res.json());
    } catch (e) {}
  }

  document.getElementById("histBtn").addEventListener("click", function () {
    histVisible = !histVisible;
    try { localStorage.setItem("a6000-hist", histVisible ? "1" : "0"); } catch (e) {}
    setPressed(document.getElementById("histBtn"), histVisible);
    histCanvas.hidden = !(histSupported && histVisible);
    pollHistogram();
  });

  setInterval(pollHistogram, 500);

  var evRange = document.getElementById("evRange");
  evRange.addEventListener("change", function () {
    apiPost("/api/setting?key=ev&value=" + encodeURIComponent(evRange.value));
  });

  // Slider de EV con el mismo aspecto que los sliders de ajuste: valor grande, marcas en los EV enteros y -/+
  var evValEl = document.getElementById("evVal");
  var evTicks = document.getElementById("evTicks");
  var evTickLabels = document.getElementById("evTickLabels");
  var evStepCur = 0.3333;
  var evMarksKey = "";
  var evActive = false;
  var evActiveAt = 0;
  var evHoldUntil = 0;
  var evTimer = null;

  function evBusy() {
    return (evActive && Date.now() - evActiveAt < 10000) || Date.now() < evHoldUntil;
  }

  // Marcas en los EV enteros (y etiquetas); se rehacen solo si cambian rango o paso
  function renderEvMarks() {
    var min = Number(evRange.min);
    var max = Number(evRange.max);
    var per = Math.max(1, Math.round(1 / evStepCur));
    var key = min + "|" + max + "|" + per;
    if (key === evMarksKey) return;
    evMarksKey = key;
    evTicks.textContent = "";
    evTickLabels.textContent = "";
    if (!(max > min)) return;
    for (var v = Math.ceil(min / per) * per; v <= max; v += per) {
      var f = (v - min) / (max - min);
      var k = v / per;
      var tick = document.createElement("span");
      tick.className = "ui-tick" + (k === 0 ? " is-zero" : "");
      tick.style.setProperty("--f", f);
      evTicks.appendChild(tick);
      var lab = document.createElement("span");
      lab.className = "ui-tick-label";
      lab.style.setProperty("--f", f);
      lab.textContent = k > 0 ? "+" + k : (k < 0 ? "−" + (-k) : "0");
      evTickLabels.appendChild(lab);
    }
  }

  // Relleno de la pista y texto accesible a partir del valor mostrado en #evVal
  function evSync() {
    renderEvMarks();
    var min = Number(evRange.min);
    var max = Number(evRange.max);
    evRange.style.setProperty("--f", max > min ? (Number(evRange.value) - min) / (max - min) : 0);
    evRange.setAttribute("aria-valuetext", "EV " + evValEl.textContent);
  }

  function evPaintFromInput() {
    var ev = Math.round(Number(evRange.value) * evStepCur * 10) / 10;
    evValEl.textContent = (ev > 0 ? "+" : "") + ev;
    evSync();
  }

  function evRelease() {
    evActive = false;
    evHoldUntil = Date.now() + 1200;
  }

  evRange.addEventListener("pointerdown", function () { evActive = true; evActiveAt = Date.now(); });
  evRange.addEventListener("input", function () { evActive = true; evActiveAt = Date.now(); evPaintFromInput(); });
  evRange.addEventListener("change", evRelease);
  evRange.addEventListener("pointercancel", function () { evActive = false; });
  evRange.addEventListener("pointerup", function () { setTimeout(function () { evActive = false; }, 60); });

  function evNudge(d) {
    var v = Math.max(Number(evRange.min), Math.min(Number(evRange.max), Number(evRange.value) + d));
    if (v === Number(evRange.value)) return;
    evRange.value = v;
    evActive = true;
    evActiveAt = Date.now();
    evPaintFromInput();
    clearTimeout(evTimer);
    evTimer = setTimeout(function () { evRange.dispatchEvent(new Event("change")); }, 350);
  }
  document.getElementById("evMinus").addEventListener("click", function () { evNudge(-1); });
  document.getElementById("evPlus").addEventListener("click", function () { evNudge(1); });
  evSync();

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
  var newPhotosExpected = 0;
  var newPhotosDeadline = 0;
  var newPhotosTimer = null;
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
    setBtn(selBtn, selectMode ? "Listo" : "Seleccionar", selectMode ? "i-check" : "i-check-square");
    setPressed(selBtn, selectMode);
    document.getElementById("bulkCountText").textContent = ids.length + " seleccionada" + (ids.length === 1 ? "" : "s");
    document.getElementById("bulkDownloadBtn").disabled = ids.length === 0;
    document.getElementById("bulkDeleteBtn").disabled = ids.length === 0;
  }

  function readablePhotos() {
    return galleryPhotos.filter(function (p) { return !p.unreadable; });
  }

  function updateGallerySummary() {
    var freeStr = formatBytes(galleryFreeBytes);
    var unreadable = galleryPhotos.length - readablePhotos().length;
    var count = galleryTotal - unreadable;
    var countStr = count + " foto" + (count === 1 ? "" : "s");
    document.getElementById("gallerySummary").textContent = freeStr ? (countStr + " · " + freeStr) : countStr;

    var pager = document.getElementById("galleryPager");
    var hasMore = galleryPhotos.length < galleryTotal;
    pager.hidden = galleryTotal === 0;
    document.getElementById("galleryPageInfo").textContent = "Mostrando " + readablePhotos().length + " de " + count;
    document.getElementById("galleryStale").hidden = !unreadable;
    document.getElementById("galleryStaleCount").textContent = unreadable;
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
    setBtn(dlgFullResBtn, dlgFullRes ? "HD rápido" : "24 MP");
    setPressed(dlgFullResBtn, dlgFullRes);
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
    var readable = readablePhotos();
    dlgIndexBadge.textContent = (readable.indexOf(galleryPhotos[idx]) + 1) + " / " +
      Math.max(galleryTotal - (galleryPhotos.length - readable.length), readable.length);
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
    // Las fotos ilegibles se saltan
    for (var target = dlgIndex + delta; target >= 0; target += delta) {
      if (target >= galleryPhotos.length && galleryPhotos.length < galleryTotal) {
        await loadPhotos(true);
      }
      if (target >= galleryPhotos.length) return;
      if (!galleryPhotos[target].unreadable) {
        openLightboxAt(target);
        return;
      }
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
        var nextIdx = Math.min(dlgIndex, galleryPhotos.length - 1);
        while (nextIdx >= 0 && galleryPhotos[nextIdx].unreadable) nextIdx--;
        if (nextIdx < 0) {
          photoDialog.close();
        } else {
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
    grid.removeAttribute("aria-busy");
    if (!readablePhotos().length) {
      grid.innerHTML = emptyState("i-image", "Sin capturas en la SD.");
      return;
    }
    galleryPhotos.forEach(function (p, idx) {
      if (p.unreadable) return; // entrada del índice sin archivo: se cuenta en el pie de la galería
      var btn = document.createElement("button");
      btn.type = "button";
      btn.className = "photo-tile" + (selectedIds[p.id] ? " is-selected" : "");

      if (selectMode || selectedIds[p.id]) {
        var chk = document.createElement("span");
        chk.className = "photo-check";
        chk.setAttribute("aria-hidden", "true");
        chk.innerHTML = selectedIds[p.id] ? iconSvg("i-check") : "";
        btn.appendChild(chk);
      }

      var img = document.createElement("img");
      img.loading = "lazy";
      img.alt = p.filename || "Captura";
      var bust = photoBust[p.id] ? ("&v=" + photoBust[p.id]) : "";
      img.src = "/api/photo/thumb?id=" + p.id + bust;

      var meta = document.createElement("div");
      meta.className = "photo-meta";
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

  // La camara tarda varios segundos en indexar una foto recien hecha: se consulta el total hasta que aparece.
  // Se activa con el contador de disparos del status, asi que cubre tambien el boton fisico y el timelapse.
  function awaitNewPhotos(count) {
    newPhotosExpected = Math.max(newPhotosExpected, galleryTotal) + count;
    newPhotosDeadline = Date.now() + 25000;
    if (!newPhotosTimer) newPhotosTimer = setTimeout(checkNewPhotos, 1000);
  }

  async function checkNewPhotos() {
    // Recargar con el visor abierto o en seleccion cambiaria la foto sobre la que actuan sus botones;
    // y mientras la camara escribe se la deja tranquila
    if (photoDialog.open || selectMode || savingShots > 0) {
      newPhotosDeadline = Date.now() + 25000;
      newPhotosTimer = setTimeout(checkNewPhotos, 1500);
      return;
    }
    try {
      var res = await fetch("/api/photos?offset=0&limit=1", { cache: "no-store" });
      var data = await res.json();
      if (data.ok !== false && data.total !== galleryTotal && !photoDialog.open && !selectMode) {
        await loadPhotos(false);
      }
    } catch (ignored) {}
    if (galleryTotal < newPhotosExpected && Date.now() < newPhotosDeadline) {
      newPhotosTimer = setTimeout(checkNewPhotos, 1500);
    } else {
      newPhotosTimer = null;
      newPhotosExpected = 0;
    }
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
      if (data.ok === false) throw new Error(data.error || "respuesta no válida");
      var list = data.photos || [];
      galleryTotal = data.total !== undefined ? data.total : list.length;
      if (data.freeBytes !== undefined) galleryFreeBytes = data.freeBytes;
      if (append) {
        galleryPhotos = galleryPhotos.concat(list);
      } else {
        galleryPhotos = list;
      }
      var firstReadable = readablePhotos()[0];
      if (!liveEnabled && previewEmpty && !previewEmpty.hidden && firstReadable) {
        previewImg.src = "/api/photo/thumb?id=" + firstReadable.id;
        previewImg.hidden = false;
        previewEmpty.hidden = true;
      }
      updateBulkUi();
      updateGallerySummary();
      renderGallery();
      // Página con pocas fotos reales: seguir, o quedaría casi vacía y con un total engañoso
      var missing = list.filter(function (p) { return p.unreadable; }).length;
      if (missing && missing * 2 >= list.length && galleryPhotos.length < galleryTotal) {
        await loadPhotos(true);
      }
    } catch (e) {
      if (!append) {
        grid.removeAttribute("aria-busy");
        grid.innerHTML = emptyState("i-alert-circle", "No se pudieron leer las fotos.", true);
      }
    }
  }

  document.getElementById("refreshPhotosBtn").addEventListener("click", function () { loadPhotos(false); });
  document.getElementById("loadMoreBtn").addEventListener("click", function () { loadPhotos(true); });
  document.getElementById("sortPhotosBtn").addEventListener("click", function (e) {
    galleryOrder = galleryOrder === "newest" ? "oldest" : "newest";
    setBtn(e.currentTarget, galleryOrder === "newest" ? "Más recientes" : "Más antiguas");
    loadPhotos(false);
  });
  document.getElementById("selectModeBtn").addEventListener("click", function () {
    selectMode = !selectMode;
    if (!selectMode) selectedIds = {};
    updateBulkUi();
    renderGallery();
  });
  document.getElementById("selectAllBtn").addEventListener("click", function () {
    readablePhotos().forEach(function (p) { selectedIds[p.id] = true; });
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
