import * as THREE from 'three';

export const ORB_PROFILES = {
  low:      { dprMax: 1.0, segs: 28, particles: 0,  fpsCap: 30, label: 'Low · 30fps battery saver' },
  balanced: { dprMax: 1.5, segs: 44, particles: 36, fpsCap: 45, label: 'Balanced · 45fps cap' },
  high:     { dprMax: 2.0, segs: 64, particles: 72, fpsCap: 60, label: 'High · 60fps volumetric' },
};

export const ORB_STATE_TARGETS = {
  IDLE:          { speed: 0.48, bright: 1.00, swirl: 0.35, pulse: 0.04, sat: 1.00, rim: 0.90 },
  CONNECTING:    { speed: 1.15, bright: 1.12, swirl: 1.05, pulse: 0.08, sat: 1.05, rim: 1.10 },
  CONNECTED:     { speed: 0.56, bright: 1.05, swirl: 0.42, pulse: 0.05, sat: 1.02, rim: 0.96 },
  LISTENING:     { speed: 0.95, bright: 1.32, swirl: 0.65, pulse: 0.14, sat: 1.12, rim: 1.35 },
  USER_SPEAKING: { speed: 1.10, bright: 1.36, swirl: 0.78, pulse: 0.18, sat: 1.15, rim: 1.40 },
  PROCESSING:    { speed: 1.55, bright: 1.18, swirl: 1.45, pulse: 0.09, sat: 1.08, rim: 1.15 },
  THINKING:      { speed: 1.55, bright: 1.18, swirl: 1.45, pulse: 0.09, sat: 1.08, rim: 1.15 },
  YUE_SPEAKING:  { speed: 1.25, bright: 1.38, swirl: 0.85, pulse: 0.24, sat: 1.15, rim: 1.40 },
  SPEAKING:      { speed: 1.25, bright: 1.38, swirl: 0.85, pulse: 0.24, sat: 1.15, rim: 1.40 },
  RECONNECTING:  { speed: 1.25, bright: 0.92, swirl: 1.15, pulse: 0.07, sat: 0.85, rim: 0.95 },
  ERROR:         { speed: 0.22, bright: 0.56, swirl: 0.15, pulse: 0.02, sat: 0.62, rim: 0.45 },
  STOPPING:      { speed: 0.20, bright: 0.52, swirl: 0.12, pulse: 0.02, sat: 0.70, rim: 0.45 },
  DISCONNECTED:  { speed: 0.18, bright: 0.55, swirl: 0.12, pulse: 0.02, sat: 0.72, rim: 0.45 },
};

const VERT_CORE = `
  uniform float uTime;
  uniform float uAudio;
  uniform float uPulse;
  uniform float uSwirl;
  uniform float uTouchAmp;
  uniform vec3 uTouchDir;
  uniform float uReducedMotion;
  varying vec3 vNormal;
  varying vec3 vViewDir;
  varying vec3 vPos;

  float hash(vec3 p) {
    p = fract(p * 0.3183099 + vec3(0.1, 0.2, 0.3));
    p *= 17.0;
    return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
  }

  float noise(vec3 x) {
    vec3 i = floor(x);
    vec3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
      mix(mix(hash(i + vec3(0,0,0)), hash(i + vec3(1,0,0)), f.x),
          mix(hash(i + vec3(0,1,0)), hash(i + vec3(1,1,0)), f.x), f.y),
      mix(mix(hash(i + vec3(0,0,1)), hash(i + vec3(1,0,1)), f.x),
          mix(hash(i + vec3(0,1,1)), hash(i + vec3(1,1,1)), f.x), f.y),
      f.z
    );
  }

  void main() {
    vec3 pos = position;
    float motionScale = mix(1.0, 0.15, uReducedMotion);
    float n1 = noise(pos * 2.1 + vec3(uTime * 0.55, uTime * 0.35, -uTime * 0.4));
    float n2 = noise(pos * 4.2 - vec3(uTime * 0.7 * uSwirl, -uTime * 0.45, uTime * 0.5));
    float speechDisp = (n1 * 0.65 + n2 * 0.35 - 0.5) * (uPulse + uAudio * 0.26) * motionScale;

    float touchAlign = max(0.0, dot(normalize(pos), normalize(uTouchDir)));
    float touchRipple = sin(touchAlign * 10.0 - uTime * 9.0) * pow(touchAlign, 2.5) * uTouchAmp * 0.16 * motionScale;

    pos += normal * (speechDisp + touchRipple);
    vPos = pos;

    vec4 mvPos = modelViewMatrix * vec4(pos, 1.0);
    vNormal = normalize(normalMatrix * normal);
    vViewDir = normalize(-mvPos.xyz);
    gl_Position = projectionMatrix * mvPos;
  }
`;

const FRAG_CORE = `
  uniform float uTime;
  uniform float uAudio;
  uniform float uBright;
  uniform float uSwirl;
  uniform float uRim;
  uniform float uSat;
  varying vec3 vNormal;
  varying vec3 vViewDir;
  varying vec3 vPos;

  float hash(vec3 p) {
    p = fract(p * 0.3183099 + vec3(0.1, 0.2, 0.3));
    p *= 17.0;
    return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
  }

  float noise(vec3 x) {
    vec3 i = floor(x);
    vec3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(
      mix(mix(hash(i + vec3(0,0,0)), hash(i + vec3(1,0,0)), f.x),
          mix(hash(i + vec3(0,1,0)), hash(i + vec3(1,1,0)), f.x), f.y),
      mix(mix(hash(i + vec3(0,0,1)), hash(i + vec3(1,0,1)), f.x),
          mix(hash(i + vec3(0,1,1)), hash(i + vec3(1,1,1)), f.x), f.y),
      f.z
    );
  }

  float fbm(vec3 p) {
    float v = 0.0;
    float a = 0.5;
    for (int i = 0; i < 4; i++) {
      v += a * noise(p);
      p = p * 2.05 + vec3(0.14, -0.18, 0.22);
      a *= 0.5;
    }
    return v;
  }

  void main() {
    vec3 N = normalize(vNormal);
    vec3 V = normalize(vViewDir);
    float ndotv = clamp(dot(N, V), 0.0, 1.0);
    float fresnel = pow(1.0 - ndotv, 2.7);

    float ang = uTime * (0.42 + uSwirl * 0.55);
    mat2 rot = mat2(cos(ang), -sin(ang), sin(ang), cos(ang));
    vec3 p = vPos * 1.85;
    p.xz = rot * p.xz;

    float e1 = fbm(p + vec3(0.0, uTime * 0.35, -uTime * 0.25));
    float e2 = fbm(p * 1.6 - vec3(e1 * 1.2, uTime * 0.45, e1 * 0.8));
    float filaments = smoothstep(0.36, 0.82, e2);

    vec3 cDeep     = vec3(0.145, 0.063, 0.267);
    vec3 cMidnight = vec3(0.063, 0.043, 0.125);
    vec3 cViolet   = vec3(0.545, 0.361, 0.965);
    vec3 cElectric = vec3(0.659, 0.333, 0.969);
    vec3 cLavender = vec3(0.769, 0.647, 1.000);
    vec3 cBlueViol = vec3(0.396, 0.329, 1.000);

    vec3 col = mix(cMidnight, cDeep, ndotv * 0.85 + 0.15);
    col = mix(col, cBlueViol, smoothstep(0.25, 0.78, e1) * 0.58);
    col = mix(col, cViolet, filaments * 0.82);
    col += cElectric * pow(filaments, 2.2) * (0.42 + uAudio * 0.55);

    col += cLavender * fresnel * (0.78 * uRim + uAudio * 0.35);

    vec3 L1 = normalize(vec3(-0.55, 0.78, 0.85));
    vec3 H1 = normalize(L1 + V);
    float spec1 = pow(max(dot(N, H1), 0.0), 48.0);

    vec3 L2 = normalize(vec3(0.65, -0.45, 0.62));
    vec3 H2 = normalize(L2 + V);
    float spec2 = pow(max(dot(N, H2), 0.0), 22.0);

    col += vec3(0.96, 0.93, 1.0) * spec1 * 0.68;
    col += cLavender * spec2 * 0.26;

    float luma = dot(col, vec3(0.299, 0.587, 0.114));
    col = mix(vec3(luma), col, uSat) * uBright;

    gl_FragColor = vec4(col, 0.98);
  }
`;

const VERT_HALO = `
  varying vec3 vNormal;
  varying vec3 vViewDir;
  void main() {
    vec4 mvPos = modelViewMatrix * vec4(position, 1.0);
    vNormal = normalize(normalMatrix * normal);
    vViewDir = normalize(-mvPos.xyz);
    gl_Position = projectionMatrix * mvPos;
  }
`;

const FRAG_HALO = `
  uniform float uBright;
  uniform float uAudio;
  varying vec3 vNormal;
  varying vec3 vViewDir;
  void main() {
    float facing = clamp(dot(normalize(-vNormal), normalize(vViewDir)), 0.0, 1.0);
    float glow = pow(facing, 4.2);
    vec3 col = mix(vec3(0.396, 0.329, 1.0), vec3(0.769, 0.647, 1.0), pow(facing, 1.6));
    float alpha = glow * (0.55 * uBright + uAudio * 0.28);
    gl_FragColor = vec4(col, clamp(alpha, 0.0, 0.62));
  }
`;

export class YueOrbRenderer {
  constructor(canvas, opts = {}) {
    this.canvas = canvas;
    this.profile = ORB_PROFILES[opts.profile] ? opts.profile : 'balanced';
    this.state = 'IDLE';
    this.reducedMotion = Boolean(opts.reducedMotion);
    this.audioLevel = 0;
    this.isVisible = true;
    this.rafId = null;
    this.lastDraw = 0;
    this.simTime = 0;

    this.rotX = 0;
    this.rotY = 0;
    this.velX = 0;
    this.velY = 0;
    this.offsetX = 0;
    this.offsetY = 0;
    this.targetOffsetX = 0;
    this.targetOffsetY = 0;
    this.touchAmp = 0;
    this.dragging = false;
    this.lastPtrX = 0;
    this.lastPtrY = 0;

    this.cur = { speed: 0.48, bright: 1.0, swirl: 0.35, pulse: 0.04, sat: 1.0, rim: 0.9 };
    this.initThree();
    this.bindPointer();
    this.bindVisibility();
    this.start();
  }

  initThree() {
    if (!this.canvas) return;
    try {
      this.scene = new THREE.Scene();
      this.camera = new THREE.PerspectiveCamera(34, 1, 0.1, 20);
      this.camera.position.set(0, 0, 4.65);

      this.renderer = new THREE.WebGLRenderer({
        canvas: this.canvas,
        alpha: true,
        antialias: this.profile !== 'low',
        powerPreference: this.profile === 'low' ? 'low-power' : 'high-performance',
      });
      this.renderer.setClearColor(0x000000, 0);

      this.canvas.addEventListener('webglcontextlost', (e) => {
        e.preventDefault();
        this.setVisible(false);
        window.AndroidBridge?.onOrbError?.('Orb WebGL context lost');
      });
      this.canvas.addEventListener('webglcontextrestored', () => {
        this.setVisible(true);
      });

      this.orbGroup = new THREE.Group();
      this.scene.add(this.orbGroup);

      this.buildGeometry();
      this.resize();
      window.addEventListener('resize', () => this.resize());
      window.AndroidBridge?.onOrbReady?.(this.profile);
    } catch (err) {
      window.AndroidBridge?.onOrbError?.(err?.message || String(err));
    }
  }

  buildGeometry() {
    if (!this.scene) return;
    this.disposeMeshes();
    const cfg = ORB_PROFILES[this.profile] || ORB_PROFILES.balanced;

    this.coreGeo = new THREE.SphereGeometry(1.0, cfg.segs, cfg.segs);
    this.coreMat = new THREE.ShaderMaterial({
      vertexShader: VERT_CORE,
      fragmentShader: FRAG_CORE,
      transparent: true,
      uniforms: {
        uTime: { value: 0 },
        uAudio: { value: 0 },
        uBright: { value: 1.0 },
        uSwirl: { value: 0.35 },
        uPulse: { value: 0.04 },
        uRim: { value: 0.9 },
        uSat: { value: 1.0 },
        uTouchAmp: { value: 0 },
        uTouchDir: { value: new THREE.Vector3(0, 0, 1) },
        uReducedMotion: { value: this.reducedMotion ? 1.0 : 0.0 },
      },
    });
    this.coreMesh = new THREE.Mesh(this.coreGeo, this.coreMat);
    this.orbGroup.add(this.coreMesh);

    const haloSegs = Math.max(20, Math.floor(cfg.segs * 0.7));
    this.haloGeo = new THREE.SphereGeometry(1.36, haloSegs, haloSegs);
    this.haloMat = new THREE.ShaderMaterial({
      vertexShader: VERT_HALO,
      fragmentShader: FRAG_HALO,
      transparent: true,
      blending: THREE.AdditiveBlending,
      side: THREE.BackSide,
      depthWrite: false,
      uniforms: {
        uBright: { value: 1.0 },
        uAudio: { value: 0 },
      },
    });
    this.haloMesh = new THREE.Mesh(this.haloGeo, this.haloMat);
    this.orbGroup.add(this.haloMesh);

    if (cfg.particles > 0) {
      this.partGeo = new THREE.BufferGeometry();
      const positions = new Float32Array(cfg.particles * 3);
      for (let i = 0; i < cfg.particles; i++) {
        const r = 1.12 + Math.random() * 0.38;
        const theta = Math.random() * Math.PI * 2;
        const phi = Math.acos(2 * Math.random() - 1);
        positions[i * 3]     = r * Math.sin(phi) * Math.cos(theta);
        positions[i * 3 + 1] = r * Math.sin(phi) * Math.sin(theta);
        positions[i * 3 + 2] = r * Math.cos(phi);
      }
      this.partGeo.setAttribute('position', new THREE.BufferAttribute(positions, 3));
      this.partMat = new THREE.PointsMaterial({
        color: 0xc4a5ff,
        size: 0.032,
        transparent: true,
        opacity: 0.48,
        blending: THREE.AdditiveBlending,
        depthWrite: false,
      });
      this.particles = new THREE.Points(this.partGeo, this.partMat);
      this.orbGroup.add(this.particles);
    }

    if (this.renderer) {
      this.renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, cfg.dprMax));
    }
  }

  disposeMeshes() {
    if (!this.orbGroup) return;
    while (this.orbGroup.children.length) {
      this.orbGroup.remove(this.orbGroup.children[0]);
    }
    [this.coreGeo, this.coreMat, this.haloGeo, this.haloMat, this.partGeo, this.partMat].forEach((r) => {
      if (r && typeof r.dispose === 'function') r.dispose();
    });
    this.particles = null;
  }

  resize() {
    if (!this.renderer || !this.canvas) return;
    const w = Math.max(120, this.canvas.clientWidth || window.innerWidth || 300);
    const h = Math.max(120, this.canvas.clientHeight || window.innerHeight || 300);
    const side = Math.min(w, h, 420);
    this.renderer.setSize(side, side, false);
    this.camera.aspect = 1;
    this.camera.updateProjectionMatrix();
  }

  bindPointer() {
    const c = this.canvas;
    if (!c) return;
    const onDown = (e) => {
      this.dragging = true;
      this.lastPtrX = e.clientX;
      this.lastPtrY = e.clientY;
      this.touchAmp = 1.0;

      const rect = c.getBoundingClientRect();
      const nx = ((e.clientX - rect.left) / Math.max(1, rect.width)) * 2 - 1;
      const ny = -(((e.clientY - rect.top) / Math.max(1, rect.height)) * 2 - 1);
      if (this.coreMat) {
        this.coreMat.uniforms.uTouchDir.value.set(nx, ny, 0.85).normalize();
      }
      this.velY += nx * 0.08;
      this.velX -= ny * 0.08;
      this.targetOffsetX = nx * 0.14;
      this.targetOffsetY = ny * 0.14;
    };

    const onMove = (e) => {
      if (!this.dragging) return;
      const dx = e.clientX - this.lastPtrX;
      const dy = e.clientY - this.lastPtrY;
      this.lastPtrX = e.clientX;
      this.lastPtrY = e.clientY;
      this.velY += dx * 0.0045;
      this.velX += dy * 0.0045;
      this.touchAmp = Math.min(1.2, this.touchAmp + 0.14);

      const rect = c.getBoundingClientRect();
      const nx = Math.max(-1, Math.min(1, ((e.clientX - rect.left) / Math.max(1, rect.width)) * 2 - 1));
      const ny = Math.max(-1, Math.min(1, -(((e.clientY - rect.top) / Math.max(1, rect.height)) * 2 - 1)));
      this.targetOffsetX = nx * 0.18;
      this.targetOffsetY = ny * 0.18;
      if (this.coreMat) {
        this.coreMat.uniforms.uTouchDir.value.set(nx, ny, 0.8).normalize();
      }
    };

    const onUp = () => {
      this.dragging = false;
      this.targetOffsetX = 0;
      this.targetOffsetY = 0;
    };

    c.addEventListener('pointerdown', onDown);
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onUp);
    window.addEventListener('pointercancel', onUp);
  }

  bindVisibility() {
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', () => {
        this.setVisible(!document.hidden);
      });
    }
  }

  setVisible(v) {
    this.isVisible = Boolean(v);
    if (this.isVisible && !this.rafId) this.start();
    if (!this.isVisible && this.rafId) {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
  }

  setState(newState) {
    const key = String(newState || 'IDLE').trim().toUpperCase();
    this.state = ORB_STATE_TARGETS[key] ? key : 'IDLE';
  }

  setAudioLevel(level) {
    this.audioLevel = Math.max(0, Math.min(1, Number(level) || 0));
  }

  setProfile(profile) {
    const key = String(profile || 'balanced').trim().toLowerCase();
    if (!ORB_PROFILES[key] || key === this.profile) return;
    this.profile = key;
    this.buildGeometry();
    this.resize();
  }

  setReducedMotion(flag) {
    this.reducedMotion = Boolean(flag);
    if (this.coreMat) {
      this.coreMat.uniforms.uReducedMotion.value = this.reducedMotion ? 1.0 : 0.0;
    }
  }

  start() {
    if (!this.renderer || this.rafId) return;
    const loop = (now) => {
      if (!this.isVisible) {
        this.rafId = null;
        return;
      }
      this.rafId = requestAnimationFrame(loop);

      const cfg = ORB_PROFILES[this.profile] || ORB_PROFILES.balanced;
      const minFrameMs = 1000 / cfg.fpsCap;
      const elapsed = now - this.lastDraw;
      if (elapsed < minFrameMs) return;
      const dt = Math.min(0.05, Math.max(0.001, elapsed / 1000));
      this.lastDraw = now;

      const tgt = ORB_STATE_TARGETS[this.state] || ORB_STATE_TARGETS.IDLE;
      const k = Math.min(1, dt * 4.2);
      this.cur.speed  += (tgt.speed  - this.cur.speed)  * k;
      this.cur.bright += (tgt.bright - this.cur.bright) * k;
      this.cur.swirl  += (tgt.swirl  - this.cur.swirl)  * k;
      this.cur.pulse  += (tgt.pulse  - this.cur.pulse)  * k;
      this.cur.sat    += (tgt.sat    - this.cur.sat)    * k;
      this.cur.rim    += (tgt.rim    - this.cur.rim)    * k;

      const mScale = this.reducedMotion ? 0.18 : 1.0;
      this.simTime += dt * this.cur.speed * mScale;

      this.velX *= 0.91;
      this.velY *= 0.91;
      this.rotX += this.velX;
      this.rotY += this.velY + dt * (0.22 + this.cur.swirl * 0.25) * mScale;
      this.offsetX += (this.targetOffsetX - this.offsetX) * Math.min(1, dt * 7);
      this.offsetY += (this.targetOffsetY - this.offsetY) * Math.min(1, dt * 7);
      this.touchAmp = Math.max(0, this.touchAmp - dt * 2.2);

      const speakingNow = this.state === 'SPEAKING' || this.state === 'YUE_SPEAKING';
      const listeningNow = this.state === 'LISTENING' || this.state === 'USER_SPEAKING';
      const speakBounceY = speakingNow
        ? Math.sin(this.simTime * 5.2) * (0.04 + this.audioLevel * 0.08) * mScale
        : Math.sin(this.simTime * 1.4) * 0.03 * mScale;
      const speakTiltZ = speakingNow
        ? Math.cos(this.simTime * 3.8) * (0.04 + this.audioLevel * 0.07) * mScale
        : 0;
      const dynScale =
        1.0 +
        (speakingNow ? this.audioLevel * 0.075 : listeningNow ? 0.035 + this.audioLevel * 0.04 : 0) * mScale +
        this.touchAmp * 0.03;

      this.orbGroup.position.set(this.offsetX, this.offsetY + speakBounceY, 0);
      this.orbGroup.rotation.set(this.rotX, this.rotY, speakTiltZ);
      this.orbGroup.scale.setScalar(dynScale);

      if (this.coreMat) {
        const u = this.coreMat.uniforms;
        u.uTime.value = this.simTime;
        u.uAudio.value = this.audioLevel;
        u.uBright.value = this.cur.bright;
        u.uSwirl.value = this.cur.swirl;
        u.uPulse.value = this.cur.pulse;
        u.uSat.value = this.cur.sat;
        u.uRim.value = this.cur.rim;
        u.uTouchAmp.value = this.touchAmp;
      }
      if (this.haloMat) {
        this.haloMat.uniforms.uBright.value = this.cur.bright;
        this.haloMat.uniforms.uAudio.value = this.audioLevel;
      }
      if (this.particles && !this.reducedMotion) {
        this.particles.rotation.y -= dt * (0.18 + this.cur.swirl * 0.35);
        this.particles.rotation.x += dt * 0.09;
      }

      this.renderer.render(this.scene, this.camera);
    };
    this.rafId = requestAnimationFrame(loop);
  }
}

if (typeof window !== 'undefined' && typeof document !== 'undefined') {
  const qs = new URLSearchParams(window.location.search);
  const profile = qs.get('profile') || 'balanced';
  const reduced = qs.get('reduced') === '1';
  const canvas = document.getElementById('yueOrbCanvas');
  const orb = new YueOrbRenderer(canvas, { profile, reducedMotion: reduced });
  window.yueOrb = {
    setState: (s) => orb.setState(s),
    setAudioLevel: (lvl) => orb.setAudioLevel(lvl),
    setProfile: (p) => orb.setProfile(p),
    setReducedMotion: (f) => orb.setReducedMotion(f),
    setPaused: (paused) => orb.setVisible(!paused),
  };
}
