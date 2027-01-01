import http from 'node:http';

const PORT = Number(process.env.PORT) || 3000;

const HTML = `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>PixelDualCam — Interactive Android Preview</title>
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; user-select: none; }
    body {
      background: #0b0d12;
      color: #f1f3f4;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      min-height: 100vh;
      display: flex;
      align-items: center;
      justify-content: center;
      gap: 28px;
      padding: 20px;
      flex-wrap: wrap;
    }
    .phone {
      width: 340px;
      height: 710px;
      background: #000;
      border-radius: 36px;
      border: 6px solid #20242d;
      box-shadow: 0 24px 64px rgba(0,0,0,0.7);
      position: relative;
      overflow: hidden;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
    }
    .viewfinder-wrap {
      position: relative;
      background: #000;
      overflow: hidden;
      display: flex;
      align-items: center;
      justify-content: center;
      transition: all 180ms ease;
    }
    .viewfinder-wrap.ratio-16-9 { width: 100%; aspect-ratio: 9 / 16; border-radius: 12px; }
    .viewfinder-wrap.ratio-4-3  { width: 100%; aspect-ratio: 3 / 4; border-radius: 12px; }
    .viewfinder-wrap.ratio-full { width: 100%; height: 100%; border-radius: 0; }
    canvas#cam { width: 100%; height: 100%; display: block; cursor: grab; }
    canvas#cam:active { cursor: grabbing; }
    .top-bar {
      position: absolute;
      top: 14px;
      left: 10px;
      right: 10px;
      background: rgba(0,0,0,0.58);
      backdrop-filter: blur(8px);
      border-radius: 20px;
      padding: 6px 10px;
      display: flex;
      align-items: center;
      justify-content: space-between;
      z-index: 10;
      font-size: 11px;
    }
    .pill-btn {
      background: rgba(255,255,255,0.14);
      border: none;
      color: #fff;
      border-radius: 10px;
      padding: 4px 8px;
      font-size: 11px;
      font-weight: 600;
      cursor: pointer;
    }
    .pill-btn.active { background: #a8c7fa; color: #000; }
    .pill-btn.lime { background: #c5f82a; color: #000; }
    .badge-dual { color: #c5f82a; font-weight: 700; letter-spacing: 0.7px; font-size: 10px; }
    .bottom-stack {
      position: absolute;
      bottom: 0;
      left: 0;
      right: 0;
      background: rgba(0,0,0,0.7);
      backdrop-filter: blur(10px);
      padding: 10px 12px 14px;
      display: flex;
      flex-direction: column;
      gap: 8px;
      z-index: 10;
    }
    .row { display: flex; align-items: center; justify-content: center; gap: 6px; flex-wrap: wrap; }
    .shutter-row { display: flex; align-items: center; justify-content: space-around; margin-top: 2px; }
    .shutter {
      width: 58px; height: 58px; border-radius: 50%;
      border: 3px solid #fff; padding: 4px; background: transparent; cursor: pointer;
    }
    .shutter-inner { width: 100%; height: 100%; border-radius: 50%; background: #fff; transition: all 140ms; }
    .shutter.rec .shutter-inner { border-radius: 10px; background: #d93025; transform: scale(0.75); }
    .shutter.video .shutter-inner { background: #ea4335; }
    .small-circle {
      width: 40px; height: 40px; border-radius: 50%;
      background: rgba(255,255,255,0.16); border: 1px solid rgba(255,255,255,0.28);
      color: #fff; font-size: 11px; font-weight: 700; cursor: pointer;
    }
    .mode-btn {
      background: none; border: none; color: rgba(255,255,255,0.65);
      font-size: 11px; font-weight: 600; cursor: pointer; padding: 3px 8px;
    }
    .mode-btn.active { color: #a8c7fa; font-weight: 700; }
    .panel {
      max-width: 390px;
      background: #141821;
      border: 1px solid #262c3a;
      border-radius: 20px;
      padding: 20px;
      display: flex;
      flex-direction: column;
      gap: 14px;
    }
    h1 { font-size: 20px; font-weight: 700; display: flex; align-items: center; gap: 8px; }
    .tag {
      font-size: 10px; font-weight: 700; letter-spacing: 0.6px;
      background: rgba(197,248,42,0.16); color: #c5f82a;
      padding: 3px 8px; border-radius: 8px;
    }
    p { font-size: 13px; line-height: 1.5; color: #b5becf; }
    .control-group { display: flex; flex-direction: column; gap: 6px; }
    .control-label { font-size: 11px; font-weight: 600; color: #8b95a7; text-transform: uppercase; letter-spacing: 0.6px; }
    .swatches { display: flex; gap: 8px; }
    .swatch {
      width: 22px; height: 22px; border-radius: 50%; cursor: pointer;
      border: 2px solid rgba(255,255,255,0.25);
    }
    .swatch.active { border-color: #a8c7fa; transform: scale(1.12); }
    input[type="range"] { width: 100%; accent-color: #a8c7fa; }
    .fixes {
      background: #0d1017; border: 1px solid #222736; border-radius: 12px;
      padding: 12px; font-size: 12px; line-height: 1.55; color: #cdd5e3;
    }
    .fixes li { margin-left: 16px; margin-bottom: 4px; }
    .flash-overlay {
      position: absolute; inset: 0; background: #fff; opacity: 0;
      pointer-events: none; transition: opacity 110ms;
    }
    .flash-overlay.on { opacity: 0.5; }
  </style>
</head>
<body>
  <div class="phone">
    <div class="top-bar">
      <button class="pill-btn" id="btnRatio">9:16</button>
      <span class="badge-dual" id="statusBadge">DUAL LIVE</span>
      <button class="pill-btn" id="btnMirror">Mirrored</button>
      <button class="pill-btn active" id="btnGrid">Grid</button>
    </div>

    <div class="viewfinder-wrap ratio-16-9" id="vfWrap">
      <canvas id="cam" width="540" height="960"></canvas>
      <div class="flash-overlay" id="flash"></div>
    </div>

    <div class="bottom-stack">
      <div class="row" id="zoomChips">
        <button class="pill-btn" data-zoom="0.5">0.5x</button>
        <button class="pill-btn active" data-zoom="1">1x</button>
        <button class="pill-btn" data-zoom="2">2x</button>
        <button class="pill-btn" data-zoom="5">5x</button>
      </div>
      <div class="row">
        <button class="mode-btn" data-mode="PHOTO">PHOTO</button>
        <button class="mode-btn" data-mode="VIDEO">VIDEO</button>
        <button class="mode-btn active" data-mode="DUAL_PIP">DUAL PIP</button>
      </div>
      <div class="shutter-row">
        <button class="small-circle" id="btnOrient" title="Simulate Device Rotation">0°</button>
        <button class="shutter" id="btnShutter" title="Capture / Record"><div class="shutter-inner"></div></button>
        <button class="small-circle" id="btnSwap" title="Swap Front/Back">Swap</button>
      </div>
    </div>
  </div>

  <div class="panel">
    <h1>PixelDualCam <span class="tag">ANDROID APK</span></h1>
    <p>
      Interactive web simulator for your native Android (Kotlin + CameraX + OpenGL ES 3.0) project.
      Drag the PiP directly in the viewfinder, switch shapes, or change aspect ratios to preview the exact shader geometry.
    </p>

    <div class="control-group">
      <span class="control-label">PiP / Split Layout</span>
      <div class="row" style="justify-content: flex-start;" id="shapeBtns">
        <button class="pill-btn" data-shape="0">Circle</button>
        <button class="pill-btn lime" data-shape="1">Card 3:4</button>
        <button class="pill-btn" data-shape="2">Pill</button>
        <button class="pill-btn" data-shape="3">Square</button>
        <button class="pill-btn" data-shape="4">Top/Bot</button>
        <button class="pill-btn" data-shape="5">Side</button>
      </div>
    </div>

    <div class="control-group">
      <span class="control-label">Outline Color</span>
      <div class="swatches" id="swatches"></div>
    </div>

    <div class="control-group">
      <span class="control-label">PiP Scale (<span id="scaleVal">30%</span>)</span>
      <input type="range" id="scaleSlider" min="0.18" max="0.50" step="0.01" value="0.30" />
    </div>

    <div class="control-group">
      <span class="control-label">Border / Divider Thickness</span>
      <input type="range" id="borderSlider" min="0" max="0.024" step="0.001" value="0.010" />
    </div>

    <div class="fixes">
      <strong style="color:#fff;">Key Android Fixes Included:</strong>
      <ul style="margin-top:6px;">
        <li>Matrix-invariant orientation &amp; mirror sync via <code>SurfaceTexture</code> Jacobian (no double rotation or inverted selfie)</li>
        <li>Exact per-shape aspect ratios (Card 3:4, Pill, Circle, Square, Top/Bot &amp; Side split)</li>
        <li>WYSIWYG <code>3:4</code> / <code>9:16</code> / <code>FULL</code> framing + offscreen FBO high-res stills</li>
        <li>Monotonic video timestamps, pause/resume, mid-video snapshot, 0.5x ultrawide &amp; volume shutter</li>
      </ul>
    </div>
  </div>

  <script>
    const canvas = document.getElementById('cam');
    const ctx = canvas.getContext('2d');
    const vfWrap = document.getElementById('vfWrap');
    const flash = document.getElementById('flash');

    const colors = ['#ffffff', '#a8c7fa', '#c5f82a', '#ff6b6b', '#ffd166', '#141414'];
    const state = {
      mode: 'DUAL_PIP',
      ratio: '9:16',
      shape: 1,
      centerX: 0.74,
      centerY: 0.26,
      scale: 0.30,
      border: 0.010,
      color: '#ffffff',
      swap: false,
      mirror: true,
      grid: true,
      zoom: 1,
      orient: 0,
      recording: false,
      dragging: false
    };

    const swatchEl = document.getElementById('swatches');
    colors.forEach((c, idx) => {
      const d = document.createElement('div');
      d.className = 'swatch' + (idx === 0 ? ' active' : '');
      d.style.background = c;
      d.onclick = () => {
        state.color = c;
        document.querySelectorAll('.swatch').forEach(s => s.classList.remove('active'));
        d.classList.add('active');
      };
      swatchEl.appendChild(d);
    });

    document.querySelectorAll('#shapeBtns button').forEach(btn => {
      btn.onclick = () => {
        state.shape = Number(btn.dataset.shape);
        document.querySelectorAll('#shapeBtns button').forEach(b => b.classList.remove('lime'));
        btn.classList.add('lime');
      };
    });

    document.querySelectorAll('.mode-btn').forEach(btn => {
      btn.onclick = () => {
        state.mode = btn.dataset.mode;
        state.recording = false;
        document.querySelectorAll('.mode-btn').forEach(b => b.classList.remove('active'));
        btn.classList.add('active');
        document.getElementById('statusBadge').textContent = state.mode === 'DUAL_PIP' ? 'DUAL LIVE' : 'SINGLE';
        const sh = document.getElementById('btnShutter');
        sh.classList.toggle('video', state.mode === 'VIDEO');
        sh.classList.remove('rec');
        updateRatioClass();
      };
    });

    document.querySelectorAll('#zoomChips button').forEach(btn => {
      btn.onclick = () => {
        state.zoom = Number(btn.dataset.zoom);
        document.querySelectorAll('#zoomChips button').forEach(b => b.classList.remove('active'));
        btn.classList.add('active');
      };
    });

    function updateRatioClass() {
      const r = state.mode === 'VIDEO' ? '9:16' : state.ratio;
      vfWrap.className = 'viewfinder-wrap ' + (r === '3:4' ? 'ratio-4-3' : r === 'FULL' ? 'ratio-full' : 'ratio-16-9');
      canvas.width = 540;
      canvas.height = r === '3:4' ? 720 : r === 'FULL' ? 1120 : 960;
    }

    document.getElementById('btnRatio').onclick = (e) => {
      state.ratio = state.ratio === '9:16' ? '3:4' : state.ratio === '3:4' ? 'FULL' : '9:16';
      e.target.textContent = state.ratio;
      updateRatioClass();
    };
    document.getElementById('btnMirror').onclick = (e) => {
      state.mirror = !state.mirror;
      e.target.textContent = state.mirror ? 'Mirrored' : 'True View';
    };
    document.getElementById('btnGrid').onclick = (e) => {
      state.grid = !state.grid;
      e.target.classList.toggle('active', state.grid);
    };
    document.getElementById('btnSwap').onclick = () => { state.swap = !state.swap; };
    document.getElementById('btnOrient').onclick = (e) => {
      state.orient = (state.orient + 90) % 360;
      e.target.textContent = state.orient + '°';
    };
    document.getElementById('btnShutter').onclick = (e) => {
      if (state.mode === 'VIDEO') {
        state.recording = !state.recording;
        e.currentTarget.classList.toggle('rec', state.recording);
        document.getElementById('statusBadge').textContent = state.recording ? 'REC 00:01' : 'SINGLE';
      } else {
        flash.classList.add('on');
        setTimeout(() => flash.classList.remove('on'), 120);
      }
    };
    document.getElementById('scaleSlider').oninput = (e) => {
      state.scale = Number(e.target.value);
      document.getElementById('scaleVal').textContent = Math.round(state.scale * 100) + '%';
    };
    document.getElementById('borderSlider').oninput = (e) => { state.border = Number(e.target.value); };

    canvas.addEventListener('pointerdown', (e) => {
      if (state.mode !== 'DUAL_PIP' || state.shape >= 4) return;
      state.dragging = true;
      canvas.setPointerCapture(e.pointerId);
    });
    canvas.addEventListener('pointermove', (e) => {
      if (!state.dragging) return;
      const rect = canvas.getBoundingClientRect();
      state.centerX = Math.max(0.18, Math.min(0.82, (e.clientX - rect.left) / rect.width));
      state.centerY = Math.max(0.16, Math.min(0.84, (e.clientY - rect.top) / rect.height));
    });
    canvas.addEventListener('pointerup', () => { state.dragging = false; });

    function drawScene(x, y, w, h, isFront, t, zoom) {
      ctx.save();
      ctx.beginPath();
      ctx.rect(x, y, w, h);
      ctx.clip();
      const cx = x + w / 2, cy = y + h / 2;
      ctx.translate(cx, cy);
      if (isFront && state.mirror) ctx.scale(-1, 1);
      const z = Math.max(0.5, zoom);
      ctx.scale(z, z);

      const g = ctx.createLinearGradient(-w / 2, -h / 2, w / 2, h / 2);
      if (!isFront) {
        g.addColorStop(0, '#132a4a');
        g.addColorStop(0.55, '#1d5b79');
        g.addColorStop(1, '#f3aa60');
      } else {
        g.addColorStop(0, '#2a1b3d');
        g.addColorStop(0.6, '#44318d');
        g.addColorStop(1, '#d83f87');
      }
      ctx.fillStyle = g;
      ctx.fillRect(-w, -h, w * 2, h * 2);

      // Keep 1:1 circular geometry to visually prove zero aspect distortion
      const unit = Math.min(w, h) * 0.22;
      ctx.strokeStyle = 'rgba(255,255,255,0.28)';
      ctx.lineWidth = 2;
      ctx.beginPath();
      ctx.arc(Math.sin(t) * unit * 0.25, Math.cos(t * 0.8) * unit * 0.2, unit, 0, Math.PI * 2);
      ctx.stroke();

      ctx.fillStyle = 'rgba(255,255,255,0.85)';
      ctx.font = '700 ' + Math.max(12, Math.round(unit * 0.28)) + 'px sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText(isFront ? 'SELFIE' : 'REAR', 0, 5);
      ctx.restore();
    }

    function render(now) {
      const t = now * 0.0012;
      const w = canvas.width, h = canvas.height;
      ctx.clearRect(0, 0, w, h);

      const bgFront = state.mode === 'DUAL_PIP' ? state.swap : false;
      const fgFront = !bgFront;

      if (state.mode !== 'DUAL_PIP') {
        drawScene(0, 0, w, h, false, t, state.zoom);
      } else if (state.shape === 4) {
        drawScene(0, 0, w, h / 2, fgFront, t, 1);
        drawScene(0, h / 2, w, h / 2, bgFront, t, state.zoom);
        if (state.border > 0.0005) {
          ctx.fillStyle = state.color;
          ctx.fillRect(0, h / 2 - state.border * w * 0.35, w, state.border * w * 0.7);
        }
      } else if (state.shape === 5) {
        drawScene(0, 0, w / 2, h, bgFront, t, state.zoom);
        drawScene(w / 2, 0, w / 2, h, fgFront, t, 1);
        if (state.border > 0.0005) {
          ctx.fillStyle = state.color;
          ctx.fillRect(w / 2 - state.border * w * 0.35, 0, state.border * w * 0.7, h);
        }
      } else {
        drawScene(0, 0, w, h, bgFront, t, state.zoom);

        const r = state.scale * 0.5 * w;
        const mult = state.shape === 1 ? [0.78, 1.04] : state.shape === 2 ? [0.68, 1.15] : state.shape === 3 ? [0.95, 0.95] : [1, 1];
        const hw = r * mult[0], hh = r * mult[1];
        const cx = state.centerX * w, cy = state.centerY * h;
        const corner = state.shape === 0 ? hw : state.shape === 1 ? r * 0.24 : state.shape === 2 ? hw : r * 0.18;

        ctx.save();
        ctx.shadowColor = 'rgba(0,0,0,0.45)';
        ctx.shadowBlur = 18;
        ctx.beginPath();
        ctx.roundRect(cx - hw, cy - hh, hw * 2, hh * 2, corner);
        ctx.fillStyle = state.color;
        ctx.fill();
        ctx.restore();

        ctx.save();
        ctx.beginPath();
        ctx.roundRect(cx - hw, cy - hh, hw * 2, hh * 2, corner);
        ctx.clip();
        drawScene(cx - hw, cy - hh, hw * 2, hh * 2, fgFront, t, 1);
        ctx.restore();

        if (state.border > 0.0005) {
          ctx.beginPath();
          ctx.roundRect(cx - hw, cy - hh, hw * 2, hh * 2, corner);
          ctx.strokeStyle = state.color;
          ctx.lineWidth = state.border * w * 1.6;
          ctx.stroke();
        }
      }

      if (state.grid) {
        ctx.strokeStyle = 'rgba(255,255,255,0.22)';
        ctx.lineWidth = 1.5;
        ctx.beginPath();
        ctx.moveTo(w / 3, 0); ctx.lineTo(w / 3, h);
        ctx.moveTo(w * 2 / 3, 0); ctx.lineTo(w * 2 / 3, h);
        ctx.moveTo(0, h / 3); ctx.lineTo(w, h / 3);
        ctx.moveTo(0, h * 2 / 3); ctx.lineTo(w, h * 2 / 3);
        ctx.stroke();
      }
      requestAnimationFrame(render);
    }
    requestAnimationFrame(render);
  </script>
</body>
</html>`;

const server = http.createServer((req, res) => {
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
  res.end(HTML);
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`PixelDualCam preview running on http://0.0.0.0:${PORT}`);
});
