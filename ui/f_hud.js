window.F_HUD_DATA=@@ASSET:f_hud-001-window_F_HUD_DATA.json@@;
(function () {
  'use strict';

  const DATA = window.F_HUD_DATA;
  const AET = DATA.aet;
  const W = AET.w, H = AET.h;

  const IMG = {};
  for (const name in DATA.spr) {
    const img = new Image();
    img.src = DATA.spr[name][0];
    IMG[name] = img;
  }

  const PURPLE = {};
  function purpleOf(name) {
    if (PURPLE[name] !== undefined) return PURPLE[name];
    const src = IMG[name];
    if (!src || !src.complete || !src.naturalWidth) return null;
    const c = document.createElement('canvas');
    c.width = src.naturalWidth;
    c.height = src.naturalHeight;
    const g = c.getContext('2d');
    g.filter = 'hue-rotate(-80deg) saturate(1.15)';
    g.drawImage(src, 0, 0);
    PURPLE[name] = c;
    return c;
  }

  const GLOW = {};
  function glowOf(name, src) {
    if (GLOW[name] !== undefined) return GLOW[name];
    if (!src || !src.complete || !src.naturalWidth) return null;
    const c = document.createElement('canvas');
    c.width = src.naturalWidth || src.width;
    c.height = src.naturalHeight || src.height;
    const g = c.getContext('2d');
    g.drawImage(src, 0, 0);
    const img = g.getImageData(0, 0, c.width, c.height), px = img.data;
    for (let i = 0; i < px.length; i += 4) {
      const peak = Math.max(px[i], px[i + 1], px[i + 2]);
      if (peak === 0) { px[i + 3] = 0; continue; }
      const k = 255 / peak;
      px[i] = Math.min(255, px[i] * k);
      px[i + 1] = Math.min(255, px[i + 1] * k);
      px[i + 2] = Math.min(255, px[i + 2] * k);
      px[i + 3] = px[i + 3] * peak / 255;
    }
    g.putImageData(img, 0, 0);
    GLOW[name] = c;
    return c;
  }

  function sample(curve, f) {
    if (curve == null) return null;
    if (typeof curve === 'number') return curve;
    const n = curve.length;
    if (f <= curve[0][0]) return curve[0][1];
    if (f >= curve[n - 1][0]) return curve[n - 1][1];
    let i = 0;
    while (i < n - 2 && f >= curve[i + 1][0]) i++;
    const a = curve[i], b = curve[i + 1], dt = b[0] - a[0];
    if (dt <= 0) return b[1];
    const t = (f - a[0]) / dt, t2 = t * t, t3 = t2 * t;
    return (2 * t3 - 3 * t2 + 1) * a[1] + (t3 - 2 * t2 + t) * dt * a[2] + (-2 * t3 + 3 * t2) * b[1] + (t3 - t2) * dt * b[2];
  }

  const ROOT = {};
  for (const L of AET.comps[AET.comps.length - 1]) ROOT[L.n] = L;

  function mul(a, b) {
    return [
      a[0] * b[0] + a[2] * b[1], a[1] * b[0] + a[3] * b[1],
      a[0] * b[2] + a[2] * b[3], a[1] * b[2] + a[3] * b[3],
      a[0] * b[4] + a[2] * b[5] + a[4], a[1] * b[4] + a[3] * b[5] + a[5]
    ];
  }

  function layerMatrix(v, f) {
    const x = sample(v.x, f) || 0, y = sample(v.y, f) || 0;
    const ax = sample(v.ax, f) || 0, ay = sample(v.ay, f) || 0;
    const r = (sample(v.rot, f) || 0) * Math.PI / 180;
    let sx = sample(v.sx, f), sy = sample(v.sy, f);
    if (sx == null) sx = 1;
    if (sy == null) sy = 1;
    const c = Math.cos(r), s = Math.sin(r);
    const a = c * sx, b = s * sx, cc = -s * sy, d = c * sy;
    return [a, b, cc, d, x - (a * ax + cc * ay), y - (b * ax + d * ay)];
  }

  function drawLayer(g, L, f, M, op, parentBlend, opts) {
    if (f < L.st || f >= L.en) return;
    const v = L.v || {};
    const m = mul(M, layerMatrix(v, f));
    let o = sample(v.op, f);
    if (o == null) o = 1;
    o *= op;
    if (o <= 0.002) return;
    const blend = (parentBlend === 5 || L.b === 5) ? 5 : 3;

    if (L.t === 1 && L.s != null) {
      const surf = AET.surfs[L.s];
      const sprName = surf[0];
      g.setTransform(m[0], m[1], m[2], m[3], m[4], m[5]);
      g.globalAlpha = Math.min(1, o);
      g.globalCompositeOperation = blend === 5 ? 'lighter' : 'source-over';

      if (opts && opts.only && !opts.only(sprName || L.n)) return;
      if (!sprName) {
        if (!opts || !opts.fill) return;
        const r = opts.fill(L.n);
        if (!r) return;
        if (typeof r === 'string') {
          const img = IMG[r];
          if (!img) return;
          const w = DATA.spr[r][1], h = DATA.spr[r][2];
          g.drawImage(img, (surf[1] - w) / 2, (surf[2] - h) / 2, w, h);
        } else if (Array.isArray(r)) {
          let total = 0;
          for (const k of r) total += DATA.spr[k] ? DATA.spr[k][1] : 0;
          let x = /_rt$/.test(L.n) ? surf[1] - total : (/_lt$/.test(L.n) ? 0 : (surf[1] - total) / 2);
          for (const k of r) {
            const img = IMG[k];
            if (!img) continue;
            const w = DATA.spr[k][1], h = DATA.spr[k][2];
            g.drawImage(img, x, (surf[2] - h) / 2, w, h);
            x += w;
          }
        } else if (r.draw) {
          r.draw(g);
        } else if (r.text) {
          g.font = r.font || 'bold 20px sans-serif';
          g.textBaseline = 'top';
          g.fillStyle = r.color || '#fff';
          g.shadowColor = 'rgba(0,0,0,.8)';
          g.shadowBlur = 4;
          g.fillText(r.text, 0, 0, r.maxW || 1000);
          g.shadowBlur = 0;
        }
        return;
      }

      let img = (opts && opts.purple && purpleOf(sprName)) || IMG[sprName];
      if (!img) return;
      if (blend === 5) img = glowOf(sprName, img) || img;
      g.drawImage(img, 0, 0, surf[1], surf[2]);
    } else if (L.t === 3 && L.c != null) {
      const cf = (f - L.st) * L.spd + L.off;
      drawComp(g, L.c, cf, m, o, blend, opts);
    }
  }

  const scratch = [];
  function takeScratch() {
    const c = scratch.pop() || document.createElement('canvas');
    c.width = W;
    c.height = H;
    return c;
  }

  function drawLayerWithMatte(g, L, f, M, op, parentBlend, opts, matte) {
    if (!matte) {
      if (!L.h) drawLayer(g, L, f, M, op, parentBlend, opts);
      return;
    }
    if (f < L.st || f >= L.en) return;
    const cut = (L.tm === 2 || L.tm === 4) ? 'destination-out' : 'destination-in';
    const layerCv = takeScratch(), lg = layerCv.getContext('2d');
    drawLayer(lg, L, f, M, op, 3, opts);
    const matteCv = takeScratch(), mg = matteCv.getContext('2d');
    drawLayer(mg, Object.assign({}, matte, { b: 3 }), f, M, 1, 3, opts);
    lg.setTransform(1, 0, 0, 1, 0, 0);
    lg.globalCompositeOperation = cut;
    lg.globalAlpha = 1;
    lg.drawImage(matteCv, 0, 0);
    const keep = g.getTransform();
    g.setTransform(1, 0, 0, 1, 0, 0);
    g.globalAlpha = 1;
    g.globalCompositeOperation = (parentBlend === 5 || L.b === 5) ? 'lighter' : 'source-over';
    g.drawImage(layerCv, 0, 0);
    g.setTransform(keep);
    scratch.push(layerCv, matteCv);
  }

  function drawComp(g, ci, f, M, op, parentBlend, opts) {
    const layers = AET.comps[ci];
    for (let i = layers.length - 1; i >= 0; i--) {
      const L = layers[i];
      drawLayerWithMatte(g, L, f, M, op, parentBlend, opts, L.tm && i > 0 ? layers[i - 1] : null);
    }
  }

  function drawRoot(g, name, frame, pos, opts, M) {
    const L = ROOT[name];
    if (!L) return;
    if (pos) {
      const v = Object.assign({}, L.v, { x: pos.x, y: pos.y });
      drawLayer(g, Object.assign({}, L, { v }), Math.min(frame, L.en - 0.001), M, 1, 3, opts);
      return;
    }
    drawLayer(g, L, Math.min(Math.max(frame, L.st), L.en - 0.001), M, 1, 3, opts);
  }
  const rootLength = (name) => (ROOT[name] ? ROOT[name].en : 0);
  function markersOf(name) {
    const out = {};
    for (const m of (ROOT[name] && ROOT[name].m) || []) out[m[1]] = m[0];
    return out;
  }

  const PRIORITY = {
    frame_bottom: 9, frame_up: 9, frame_bottom_danger: 9, frame_up_danger: 9,
    chance_frame_bottom: 11, chance_frame_top: 11, chance_frame_bottom_gauge: 11,
    song_icon_loop: 12, level_info_easy: 12, level_info_normal: 12, level_info_hard: 12, level_info_extreme: 12, pv_mark: 12,
    rank_base: 13, rank_base_chance: 13, rank_border_standard: 13.1, rank_border_great: 13.1, rank_border_excellent: 13.1,
    chance_start_txt: 13, chance_end_txt: 13, chance_result_success_txt: 13, chance_point_even: 13, chance_point_odd: 13, rank_perfect: 13,
    white_fade: 20
  };
  function priorityOf(n) {
    if (PRIORITY[n] != null) return PRIORITY[n];
    if (/^gauge_ch/.test(n)) return 12;
    if (/^gauge/.test(n)) return 10;
    if (/^rank_bar/.test(n)) return 13.05;
    if (/^value_text/.test(n)) return 16;
    if (/^hit_eff/.test(n)) return 15;
    if (/^p_score/.test(n)) return 10;
    if (/^p_song/.test(n)) return 12;
    return 14;
  }

  const pad2 = (n) => String(n).padStart(2, '0');
  const lifeLevel = (life) => Math.min(15, Math.floor(life / 17));

  const S = {
    on: false,
    diff: 'normal', exExtreme: false, title: '',
    life: 127, lifeLevel: 7, danger: false, icon: 0,
    score: 0, shownScore: 0,
    rank: 0, rankShown: 0, borders: { standard: 70, great: 85, excellent: 95 },
    chance: false, chanceGauge: 0, chanceScoreAtStart: 0,
    levelStart: 0,
  };
  let live = [];
  let iconAnim = null;
  let valueAnim = null;
  let clockBase = performance.now() / 1000;
  let lastTick = 0;
  const now = () => performance.now() / 1000 - clockBase;

  function play(name, pos, extra) {
    const it = Object.assign({ name, t0: now(), pos: pos || null }, extra || {});
    live.push(it);
    return it;
  }
  const stop = (it) => { live = live.filter((x) => x !== it); };
  const stopMatching = (re) => { live = live.filter((x) => !re.test(x.name)); };

  function setIcon(i) {
    S.icon = i;
    if (iconAnim) stop(iconAnim);
    iconAnim = null;
    const name = [null, 'gauge_icon_up', 'gauge_icon_down', 'gauge_icon_note', 'gauge_icon_exclamation'][i];
    if (name) iconAnim = play(name, null, { hold: true });
  }

  function gaugeFlash(level, delta, levelChanged) {
    if (!delta || S.chance) return;
    let i = level;
    if (levelChanged) { if (delta < 0) i = level + 1; } else if (delta > 0) i = level + 1;
    i = Math.max(0, Math.min(15, i));
    stopMatching(/^gauge_(up|down)\d/);
    play((delta > 0 ? 'gauge_up' : 'gauge_down') + pad2(i));
  }

  function setLife(v) {
    v = Math.max(0, Math.min(255, Math.round(v)));
    if (v === S.life) return;
    const delta = v - S.life;
    S.life = v;
    const lv = lifeLevel(v);
    if (lv !== S.lifeLevel) {
      gaugeFlash(lv, delta, true);
      S.danger = lv <= 2;
      if (S.danger) setIcon(4);
      else setIcon(lv < S.lifeLevel ? 2 : 1);
      S.lifeLevel = lv;
    } else if (v > 0) {
      gaugeFlash(lv, delta, false);
    }
  }

  const isLifePart = (name) => /^gauge(\d|_up|_down|_icon)/.test(name);

  const VALUE_TEXT = {
    COOL: 'value_text_cool01', FINE: 'value_text_fine01', SAFE: 'value_text_safe',
    SAD: 'value_text_sad', WORST: 'value_text_worst', WRONG: 'value_text_cool_r'
  };
  const HIT_EFFECT = { COOL: 'hit_eff00', FINE: 'hit_eff02', SAFE: 'hit_eff03', SAD: 'hit_eff04' };
  const GS = W / 480;

  function judge(kind, x, y, combo) {
    const good = kind === 'COOL' || kind === 'FINE';
    const shownCombo = good ? combo : 0;
    let gx = x / GS, gy = y / GS - 20;
    if (gx >= 440) gx -= 32;
    if (shownCombo > 0) gx += 4 - Math.min(4, String(shownCombo).length);
    if (valueAnim) stop(valueAnim);
    valueAnim = play(VALUE_TEXT[kind] || VALUE_TEXT.COOL, { x: gx * GS, y: gy * GS }, {
      cut: shownCombo > 0 ? null : 30,
      fill: (n) => {
        const m = /^p_combo2_num(\d\d)_c$/.exec(n);
        if (!m || shownCombo <= 0) return null;
        const digits = String(shownCombo).slice(-4);
        const i = +m[1] - 1;
        return i < digits.length ? 'COMBO2_NUM_' + pad2(+digits[i]) : null;
      }
    });
  }

  function hitAt(kind, x, y) {
    if (!S.on) return;
    if (HIT_EFFECT[kind]) play(HIT_EFFECT[kind], { x: x * W / 1920, y: y * H / 1080 });
  }

  function chanceStart() {
    if (S.chance) return;
    S.chance = true;
    S.chanceGauge = 0;
    S.chanceScoreAtStart = S.score;
  }

  function resultDigits(value) {
    const s = String(value);
    return (n) => {
      const m = /^p_chance_rslt_num(\d\d)_c$/.exec(n);
      if (!m) return null;
      const ch = s[s.length - +m[1]];
      return ch == null ? null : 'CHANCE_RSLT_NUM_' + pad2(+ch);
    };
  }

  function chanceEnd(success) {
    if (!S.chance) return;
    S.chance = false;
    const points = Math.max(0, S.score - S.chanceScoreAtStart);
    stopMatching(/^chance_(start_txt|point_)/);
    play(success ? 'chance_result_success_txt' : 'chance_end_txt', null, { fill: resultDigits(points) });
  }

  function tick60() {
    const d = S.score - S.shownScore;
    if (d > 140) S.shownScore += Math.floor(d * 0.4);
    else if (d > 20) S.shownScore += 20;
    else S.shownScore = S.score;

    const r = S.rank - S.rankShown;
    S.rankShown = Math.abs(r) < 0.2 ? S.rank : S.rankShown + Math.sign(r) * Math.max(0.2, Math.abs(r) * 0.1);

    if (iconAnim && (S.icon === 1 || S.icon === 2) && (now() - iconAnim.t0) * 60 >= rootLength(iconAnim.name)) {
      setIcon(S.lifeLevel === 15 ? 3 : 0);
    }
    for (const it of live) {
      if (it.until != null && now() - it.t0 >= it.until && (now() - it.t0) * 60 >= rootLength(it.name)) it.dead = true;
    }
  }

  function rankName() {
    const b = S.borders, p = S.rank;
    return p >= 100 ? 'perfect' : p >= b.excellent ? 'excellent' : p >= b.great ? 'great' : p >= b.standard ? 'standard' : 'cheap';
  }

  function steadyLayers(t) {
    const f = t * 60;
    const loop = (a, b) => a + (f % (b - a));
    const list = [];
    if (S.danger) { list.push(['frame_up_danger', loop(15, 300)], ['frame_bottom_danger', loop(15, 300)]); }
    else { list.push(['frame_up', loop(0, 300)], ['frame_bottom', loop(0, 300)]); }

    if (S.chance) {
      list.push(['chance_frame_top', 29], ['chance_frame_bottom', 60], ['chance_frame_bottom_gauge', 60]);
      list.push(['gauge_ch' + pad2(S.chanceGauge), loop(0, 80)], ['rank_base_chance', 50]);
    } else {
      if (S.life > 0) list.push(['gauge' + pad2(S.lifeLevel), loop(0, 80)]);
      list.push(['rank_base', 50]);
    }

    const rn = rankName();
    list.push(['rank_bar_' + rn, Math.min(100, S.rankShown)]);
    const order = ['cheap', 'standard', 'great', 'excellent', 'perfect'];
    if (S.lastRank != null && order.indexOf(rn) > order.indexOf(S.lastRank)) {
      S.rankFlashName = rn;
      S.rankFlashUntil = t + 0.6;
      if (rn === 'perfect' && ROOT.rank_perfect) play('rank_perfect', null);
    }
    S.lastRank = rn;
    if (rn === 'perfect' && ROOT.rank_bar_perfect_eff) list.push(['rank_bar_perfect_eff', Math.min(100, S.rankShown)]);
    else if (S.rankFlashName && t < S.rankFlashUntil && ROOT['rank_bar_' + S.rankFlashName + '_eff']) list.push(['rank_bar_' + S.rankFlashName + '_eff', Math.min(100, S.rankShown)]);
    for (const k of ['standard', 'great', 'excellent']) list.push(['rank_border_' + k, S.borders[k]]);

    list.push(['level_info_' + S.diff, Math.min(79, (t - S.levelStart) * 60), null, null, S.exExtreme]);
    list.push(['song_icon_loop', loop(0, 60)]);
    if (S.title) {
      list.push(['p_song_title_lt', 0, null, () => (S.drawTitle
        ? { draw: (c) => S.drawTitle(c, S.title) }
        : { text: S.title, maxW: 560, font: 'bold 20px "FOT-Rodin Pro",sans-serif' })]);
    }

    const digits = String(S.shownScore);
    for (let i = 1; i <= 7; i++) {
      const ch = digits[digits.length - i];
      if (ch != null) list.push(['p_score' + pad2(i) + '_c', 0, null, () => 'SCORE_NUM_' + pad2(+ch)]);
    }
    return list;
  }

  function frameOf(it, t) {
    const f = (t - it.t0) * 60;
    const len = rootLength(it.name);
    if (it.cut != null && f >= it.cut) { it.dead = true; return f; }
    if (f >= len) {
      if (it.hold) return len - 0.01;
      it.dead = true;
    }
    return f;
  }

  function placements() {
    const s = cv.height / H;
    const extra = Math.max(0, cv.width / s - W);
    const centre = [{ M: [s, 0, 0, s, extra * s / 2, 0] }];
    if (!window.__fWide || extra < 1) return () => centre;
    const left = [{ M: [s, 0, 0, s, 0, 0] }];
    const right = [{ M: [s, 0, 0, s, extra * s, 0] }];
    const half = cv.width / 2;
    const split = [{ M: left[0].M, clip: [0, 0, half, cv.height] }, { M: right[0].M, clip: [half, 0, cv.width - half, cv.height] }];
    const bx0 = 173, bx1 = 1258, k = (bx1 + extra - bx0) / (bx1 - bx0);
    const rank = [{ M: [k * s, 0, 0, s, bx0 * (1 - k) * s, 0] }];
    return (name) => {
      if (/^(frame_|chance_frame_top|chance_frame_bottom$)/.test(name)) return split;
      if (/^rank_(bar|base|border)/.test(name)) return rank;
      if (/^(song_icon|p_song_title|gauge|chance_frame_bottom_gauge)/.test(name)) return left;
      if (/^(p_score|level_info)/.test(name)) return right;
      return centre;
    };
  }

  let cv = null, g = null, follow = null;

  function attach(stageCanvas) {
    follow = stageCanvas;
    if (!cv) {
      cv = document.createElement('canvas');
      cv.id = 'f-hud';
      cv.style.cssText = 'position:absolute;pointer-events:none;z-index:6;';
      g = cv.getContext('2d');
    }
    if (cv.parentNode !== stageCanvas.parentNode) stageCanvas.parentNode.insertBefore(cv, stageCanvas.nextSibling);
  }

  function fitToStage() {
    const r = follow.getBoundingClientRect();
    const pr = follow.offsetParent ? follow.offsetParent.getBoundingClientRect() : { left: 0, top: 0 };
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const bw = Math.max(1, Math.round(r.width * dpr)), bh = Math.max(1, Math.round(r.height * dpr));
    if (cv.width !== bw || cv.height !== bh) { cv.width = bw; cv.height = bh; }
    cv.style.left = (r.left - pr.left) + 'px';
    cv.style.top = (r.top - pr.top) + 'px';
    cv.style.width = r.width + 'px';
    cv.style.height = r.height + 'px';
  }

  function start(opts) {
    S.on = true;
    const layer = opts.diffLayer || '';
    S.diff = /easy/.test(layer) ? 'easy' : /normal/.test(layer) ? 'normal' : /hard/.test(layer) ? 'hard' : 'extreme';
    S.exExtreme = /extra/.test(layer);
    S.title = opts.title || '';
    S.drawTitle = opts.drawTitle || null;
    S.borders = { standard: opts.clearBorder || 70, great: opts.greatBorder || 85, excellent: opts.excellentBorder || 95 };
    S.life = opts.life == null ? 127 : opts.life;
    S.lifeLevel = lifeLevel(S.life);
    S.danger = S.lifeLevel <= 2;
    S.score = S.shownScore = 0;
    S.rank = S.rankShown = 0;
    S.lastRank = null; S.rankFlashName = null; S.rankFlashUntil = 0;
    S.chance = false;
    live = [];
    iconAnim = valueAnim = null;
    clockBase = performance.now() / 1000;
    lastTick = 0;
    lastDrawMs = 0;
    S.levelStart = 0;
    setIcon(S.danger ? 4 : (S.lifeLevel === 15 ? 3 : 0));
    if (cv) cv.style.display = '';
  }

  function hide() {
    S.on = false;
    if (cv) cv.style.display = 'none';
  }

  let lastDrawMs = 0;
  function draw(view) {
    if (!S.on || !cv) return;
    const wall = performance.now();
    if (lastDrawMs && wall - lastDrawMs > 200) clockBase += (wall - lastDrawMs) / 1000;
    lastDrawMs = wall;
    fitToStage();
    setLife(view.life);
    S.score = Math.max(0, Math.min(9999999, Math.round(view.score)));
    S.rank = Math.max(0, Math.min(100, view.rank || 0));
    if (view.chance && !S.chance) chanceStart();
    if (S.chance) S.chanceGauge = Math.max(0, Math.min(15, view.chanceLevel | 0));

    const t = now();
    let steps = Math.min(10, Math.floor((t - lastTick) * 60));
    if (steps > 0) { lastTick += steps / 60; while (steps--) tick60(); }
    if (t - lastTick > 1) lastTick = t;

    g.setTransform(1, 0, 0, 1, 0, 0);
    g.globalAlpha = 1;
    g.globalCompositeOperation = 'source-over';
    g.clearRect(0, 0, cv.width, cv.height);

    const place = placements();

    const items = steadyLayers(t).map((x) => ({ name: x[0], f: x[1], pos: x[2], fill: x[3], purple: x[4] }));
    for (const it of live) {
      const f = frameOf(it, t);
      if (S.chance && isLifePart(it.name)) continue;
      items.push({ name: it.name, f, pos: it.pos, fill: it.fill });
    }
    live = live.filter((it) => !it.dead || it === iconAnim);
    items.forEach((x, i) => { x.i = i; });
    items.sort((a, b) => (priorityOf(a.name) - priorityOf(b.name)) || (a.i - b.i));
    for (const it of items) {
      for (const pass of place(it.name)) {
        if (pass.clip) { g.save(); g.setTransform(1, 0, 0, 1, 0, 0); g.beginPath(); g.rect(pass.clip[0], pass.clip[1], pass.clip[2], pass.clip[3]); g.clip(); }
        drawRoot(g, it.name, it.f, it.pos, { fill: it.fill, purple: it.purple, only: pass.only }, pass.M);
        if (pass.clip) g.restore();
      }
    }
    g.setTransform(1, 0, 0, 1, 0, 0);
    g.globalAlpha = 1;
    g.globalCompositeOperation = 'source-over';
  }

  function onJudge(kind, x, y, combo) {
    if (!S.on) return;
    judge(kind, x * W / 1920, y * H / 1080, combo);
  }

  window.FHud = { attach, start, hide, draw, onJudge, hitAt, chanceEnd, state: S };
})();
