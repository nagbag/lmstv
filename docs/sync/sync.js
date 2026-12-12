// LMS TV sync check: finds how far the TV is from the other players in a recording.
//
// While the check runs, LMS plays a track with a 4 ms 5000 Hz beep at every whole second.
// The other players play it as it is. The TV replaces it with a 4 ms 1250 Hz beep at the same
// moments. So in a recording, the high beeps are the other players and the low beeps are the TV,
// and the gap between them is how far the TV is out. Each band is picked out with its own
// filter of the same shape, so the filters' delay cancels.
//
// Works in the browser (window.SyncCheck) and in Node (require('./sync.js')).
(function (root) {
  'use strict';

  const REF_HZ = 5000, TV_HZ = 1250, BEEP_MS = 4;

  // Envelope of the signal near f: shift f down to 0 Hz, then smooth with a triangle as long
  // as the beep (two running means of half its length). Delays the envelope by BEEP_MS.
  function envelope(x, sr, f) {
    const n = x.length;
    const h = Math.max(2, Math.round(sr * BEEP_MS / 2000));
    const re = new Float64Array(n), im = new Float64Array(n);
    const cw = Math.cos(2 * Math.PI * f / sr), sw = Math.sin(2 * Math.PI * f / sr);
    let c = 1, s = 0;
    for (let i = 0; i < n; i++) {
      re[i] = x[i] * c; im[i] = -x[i] * s;
      const c2 = c * cw - s * sw; s = s * cw + c * sw; c = c2;
      if ((i & 1023) === 0) { const m = Math.hypot(c, s); c /= m; s /= m; }
    }
    runningMean(re, h); runningMean(re, h); runningMean(im, h); runningMean(im, h);
    const e = new Float64Array(n);
    for (let i = 0; i < n; i++) e[i] = Math.hypot(re[i], im[i]);
    return e;
  }

  function runningMean(a, h) {
    const ring = new Float64Array(h);
    let acc = 0;
    for (let i = 0; i < a.length; i++) {
      const v = a[i], j = i % h;
      acc += v - ring[j]; ring[j] = v; a[i] = acc / h;
    }
  }

  function median(v) {
    const a = Array.from(v).sort((p, q) => p - q);
    if (!a.length) return NaN;
    const m = a.length >> 1;
    return a.length % 2 ? a[m] : (a[m - 1] + a[m]) / 2;
  }

  // Beeps repeat every second, so fold the envelope over one second (1 ms bins) and find the
  // positions where it peaks: one per player (or group of players in step).
  function clusters(e, sr, noise, maxCount) {
    const period = Math.round(sr), bin = Math.round(sr / 1000), nb = Math.floor(period / bin);
    const cycles = Math.floor(e.length / period);
    if (cycles < 3) return [];
    const prof = new Float64Array(nb);
    for (let k = 0; k < cycles; k++) {
      for (let b = 0; b < nb; b++) {
        let m = 0; const o = k * period + b * bin;
        for (let j = 0; j < bin; j++) if (e[o + j] > m) m = e[o + j];
        prof[b] += m / cycles;
      }
    }
    const floor = Math.max(median(prof), noise);
    const found = [];
    const used = new Uint8Array(nb);
    while (found.length < maxCount) {
      let best = -1;
      for (let b = 0; b < nb; b++) if (!used[b] && (best < 0 || prof[b] > prof[best])) best = b;
      if (best < 0) break;
      const v = prof[best];
      // Room echoes make smaller peaks up to ~50 ms after each beep: not other players.
      if (v < 6 * floor || (found.length && v < 0.3 * found[0].level)) break;
      found.push({ phase: (best + 0.5) * bin, level: v });
      for (let d = -60; d <= 60; d++) used[(best + d + nb) % nb] = 1;
    }
    return found;
  }

  // Exact onset of each beep near the cluster's position: find the first rise above 30 % of the
  // window's peak, its local peak, and the point where the envelope crosses half that peak.
  function onsets(e, sr, phase, noise) {
    const period = Math.round(sr), win = Math.round(sr * 0.03), rise = Math.round(sr * 0.006);
    const out = [];
    for (let k = -1; ; k++) {
      const c = Math.round(k * period + phase);
      const a = c - win, b = c + win;
      if (b + rise >= e.length) break;
      if (a < 1) continue;
      let wmax = 0;
      for (let i = a; i < b; i++) if (e[i] > wmax) wmax = e[i];
      if (wmax < 8 * noise) continue;
      const det = noise + 0.3 * (wmax - noise);
      let i = a; while (i < b && e[i] <= det) i++;
      let p = i; const stop = i + rise;
      while (p < stop && e[p + 1] >= e[p]) p++;
      const half = noise + 0.5 * (e[p] - noise);
      let j = p; while (j > a && e[j] >= half) j--;
      const t = j + (half - e[j]) / (e[j + 1] - e[j]);
      out.push({ t: t / sr, level: e[p] });
    }
    return out;
  }

  function db(v) { return 20 * Math.log10(Math.max(v, 1e-9)); }

  // x: mono samples (-1..1), sr: sample rate. Returns what was heard and how far the TV is out.
  function analyze(x, sr) {
    const ref = envelope(x, sr, REF_HZ), tv = envelope(x, sr, TV_HZ);
    const step = Math.max(1, Math.floor(x.length / 20000));
    const sample = (e) => { const v = []; for (let i = 0; i < e.length; i += step) v.push(e[i]); return v; };
    const refNoise = Math.max(median(sample(ref)), 1e-6), tvNoise = Math.max(median(sample(tv)), 1e-6);
    const refC = clusters(ref, sr, refNoise, 4), tvC = clusters(tv, sr, tvNoise, 1);
    const res = {
      ok: false, refHeard: refC.length > 0, tvHeard: tvC.length > 0,
      seconds: x.length / sr, others: [],
    };
    if (!refC.length || !tvC.length) return res;
    const r = onsets(ref, sr, refC[0].phase, refNoise), u = onsets(tv, sr, tvC[0].phase, tvNoise);
    res.refLevelDb = db(median(r.map((o) => o.level)));
    res.tvLevelDb = db(median(u.map((o) => o.level)));
    let d = (tvC[0].phase - refC[0].phase) / sr;
    d -= Math.round(d);
    const pairs = [];
    for (const o of r) {
      let best = null;
      for (const q of u) if (!best || Math.abs(q.t - o.t - d) < Math.abs(best.t - o.t - d)) best = q;
      if (best && Math.abs(best.t - o.t - d) < 0.02) pairs.push({ t: o.t, d: best.t - o.t });
    }
    res.pairs = pairs.length;
    if (pairs.length < 4) return res;
    const ds = pairs.map((p) => p.d);
    const m = median(ds);
    res.ok = true;
    res.deltaMs = m * 1000;
    res.spreadMs = 1.4826 * median(ds.map((v) => Math.abs(v - m))) * 1000;
    // How the gap moved during the recording (ms per 10 s): shows players drifting apart.
    const n = pairs.length, mt = pairs.reduce((s, p) => s + p.t, 0) / n;
    let sxy = 0, sxx = 0;
    for (const p of pairs) { sxy += (p.t - mt) * (p.d - m); sxx += (p.t - mt) * (p.t - mt); }
    res.driftMsPer10s = sxx > 0 ? sxy / sxx * 10000 : 0;
    for (const c of refC.slice(1)) {
      let o = (c.phase - refC[0].phase) / sr; o -= Math.round(o);
      res.others.push({ offsetMs: o * 1000, levelDb: db(c.level) });
    }
    return res;
  }

  const api = { analyze, REF_HZ, TV_HZ, BEEP_MS };
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.SyncCheck = api;
})(typeof self !== 'undefined' ? self : this);
