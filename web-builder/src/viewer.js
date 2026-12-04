import * as THREE from 'three';
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js';
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js';
import { VRMLoaderPlugin, VRMUtils } from '@pixiv/three-vrm';

const TIER_ORDER = ['ULTRALOW', 'LOW', 'MEDIUM', 'HIGH'];

const TIER_PROFILES = {
  ULTRALOW: {
    name: 'ULTRALOW',
    targetFps: 30,
    resolutionScale: 0.52,
    maxDpr: 1.0,
    enableOutlines: false,
    enableShadows: false,
    shadowMapSize: 0,
    enableNormalMaps: false,
    lighting: 'simple',
    toneMapping: 'none',
    springStepHz: 24,
    maxTextureCap: 512,
    mipmaps: false,
    precision: 'mediump',
  },
  LOW: {
    name: 'LOW',
    targetFps: 30,
    resolutionScale: 0.62,
    maxDpr: 1.05,
    enableOutlines: false,
    enableShadows: false,
    shadowMapSize: 0,
    enableNormalMaps: false,
    lighting: 'simple',
    toneMapping: 'none',
    springStepHz: 30,
    maxTextureCap: 512,
    mipmaps: false,
    precision: 'mediump',
  },
  MEDIUM: {
    name: 'MEDIUM',
    targetFps: 45,
    resolutionScale: 0.80,
    maxDpr: 1.35,
    enableOutlines: false,
    enableShadows: false,
    shadowMapSize: 0,
    enableNormalMaps: true,
    lighting: 'balanced',
    toneMapping: 'none',
    springStepHz: 45,
    maxTextureCap: 1024,
    mipmaps: true,
    precision: 'mediump',
  },
  HIGH: {
    name: 'HIGH',
    targetFps: 60,
    resolutionScale: 0.95,
    maxDpr: 1.75,
    enableOutlines: true,
    enableShadows: true,
    shadowMapSize: 512,
    enableNormalMaps: true,
    lighting: 'high',
    toneMapping: 'aces',
    springStepHz: 60,
    maxTextureCap: 2048,
    mipmaps: true,
    precision: 'highp',
  },
};

function normalizeMode(name) {
  const key = String(name || 'AUTOMATIC').toUpperCase();
  if (key === 'AUTOMATIC' || key === 'HIGH' || key === 'MEDIUM' || key === 'LOW') {
    return key;
  }
  return 'AUTOMATIC';
}

function normalizeDeviceTier(name) {
  const key = String(name || 'MEDIUM').toUpperCase();
  if (key === 'HIGH' || key === 'MEDIUM' || key === 'LOW') return key;
  return 'MEDIUM';
}

const params = new URLSearchParams(window.location.search);
const initialMode = normalizeMode(params.get('quality') || 'AUTOMATIC');
const initialDeviceTier = normalizeDeviceTier(params.get('deviceTier') || 'MEDIUM');
const initialLowMem = params.get('lowMem') === '1';
const initialThermal = Math.max(0, Number(params.get('thermal') || 0));
const initialAntialias = params.get('aa') === '1';

let currentAvatarUrl = params.get('avatar') || './sample_avatar.vrm';
let currentAvatarName = params.get('avatarName') || 'Yue Default (sample_avatar.vrm)';

const canvasContainer = document.getElementById('canvas-wrap');
const loadingEl = document.getElementById('loading');

let renderer = null;
let scene = null;
let camera = null;
let controls = null;
let hemiLight = null;
let keyLight = null;
let rimLight = null;
let contactShadowMesh = null;
let currentVrm = null;
let isLoadingVrm = false;
let webGlMaxTex = 2048;

let targetMouth = 0;
let smoothMouth = 0;
let loudest = 0.08;
let speakingState = false;
let blinkTimer = 2.4;
let blinkProgress = -1;
let idleTime = 0;
let springAccumDt = 0;
let defaultCamPos = new THREE.Vector3(0, 1.35, 1.9);
let defaultTarget = new THREE.Vector3(0, 1.25, 0);

let isLifecyclePaused = false;
let isAvatarVisible = true;
let isContextLost = false;
let lastLoopTs = 0;
let lastRenderedTs = 0;
let nextFrameDueTs = 0;

class AdaptiveQualityController {
  constructor(mode, deviceTier, lowMem, thermal) {
    this.selectedMode = mode;
    this.deviceTier = deviceTier;
    this.lowMemPressure = lowMem;
    this.thermalSeverity = thermal;
    this.adaptationReason = 'Steady';

    this.activeTier = this.computeInitialTier(mode, deviceTier, lowMem, thermal);

    this.frameIntervalsMs = [];
    this.frameWorkMs = [];
    this.windowFrames = 0;
    this.windowStartTs = performance.now();
    this.badWindows = 0;
    this.goodWindows = 0;
    this.downgradeCooldownUntil = 0;

    this.liveFps = 0;
    this.avgFps = 0;
    this.onePercentLowFps = 0;
    this.avgFrameMs = 0;
    this.avgWorkMs = 0;
    this.lastAnimMs = 0;
    this.lastRenderMs = 0;
  }

  getDeviceCeilingIndex() {
    if (this.lowMemPressure || this.thermalSeverity >= 4) return TIER_ORDER.indexOf('LOW');
    if (this.thermalSeverity >= 3) return TIER_ORDER.indexOf('MEDIUM');
    if (this.deviceTier === 'LOW') return TIER_ORDER.indexOf('MEDIUM');
    return TIER_ORDER.indexOf('HIGH');
  }

  getModeCeilingIndex() {
    if (this.selectedMode === 'AUTOMATIC') {
      if (this.deviceTier === 'LOW') return TIER_ORDER.indexOf('LOW');
      if (this.deviceTier === 'MEDIUM') return TIER_ORDER.indexOf('MEDIUM');
      return TIER_ORDER.indexOf('HIGH');
    }
    const modeIdx = TIER_ORDER.indexOf(this.selectedMode);
    if (this.selectedMode === 'HIGH' && (this.lowMemPressure || this.thermalSeverity >= 3)) {
      return TIER_ORDER.indexOf('MEDIUM');
    }
    return Math.max(1, modeIdx);
  }

  computeInitialTier(mode, deviceTier, lowMem, thermal) {
    if (lowMem || thermal >= 3) return 'LOW';
    if (mode === 'AUTOMATIC') {
      if (deviceTier === 'HIGH') return 'MEDIUM';
      if (deviceTier === 'MEDIUM') return 'MEDIUM';
      return 'LOW';
    }
    if (mode === 'HIGH' && deviceTier === 'LOW') return 'MEDIUM';
    return TIER_PROFILES[mode] ? mode : 'MEDIUM';
  }

  getActiveProfile() {
    return TIER_PROFILES[this.activeTier] || TIER_PROFILES.LOW;
  }

  setMode(nextMode) {
    this.selectedMode = normalizeMode(nextMode);
    this.badWindows = 0;
    this.goodWindows = 0;
    this.downgradeCooldownUntil = 0;
    this.activeTier = this.computeInitialTier(
      this.selectedMode,
      this.deviceTier,
      this.lowMemPressure,
      this.thermalSeverity
    );
    this.adaptationReason = 'User preference';
    this.frameIntervalsMs.length = 0;
    this.frameWorkMs.length = 0;
    this.windowFrames = 0;
    this.windowStartTs = performance.now();
  }

  updateSystemPressure(thermalSeverity, lowMem) {
    const prevThermal = this.thermalSeverity;
    const prevLowMem = this.lowMemPressure;
    this.thermalSeverity = Math.max(0, Number(thermalSeverity) || 0);
    this.lowMemPressure = Boolean(lowMem);

    let changed = false;
    if ((this.lowMemPressure && !prevLowMem) || (this.thermalSeverity >= 3 && prevThermal < 3)) {
      const curIdx = TIER_ORDER.indexOf(this.activeTier);
      if (curIdx > 0) {
        this.activeTier = TIER_ORDER[curIdx - 1];
        this.downgradeCooldownUntil = performance.now() + 9000;
        this.badWindows = 0;
        this.goodWindows = 0;
        this.adaptationReason = this.lowMemPressure ? 'RAM pressure guard' : 'Thermal protection';
        changed = true;
      }
    }
    return changed;
  }

  recordFrame(intervalMs, animMs, renderMs, now) {
    this.lastAnimMs = animMs;
    this.lastRenderMs = renderMs;
    const clampedInterval = Math.min(250, Math.max(1, intervalMs));
    const totalWork = animMs + renderMs;

    this.frameIntervalsMs.push(clampedInterval);
    if (this.frameIntervalsMs.length > 90) this.frameIntervalsMs.shift();

    this.frameWorkMs.push(totalWork);
    if (this.frameWorkMs.length > 90) this.frameWorkMs.shift();

    this.windowFrames += 1;
    const windowElapsed = now - this.windowStartTs;
    if (windowElapsed < 1000) return false;

    this.liveFps = Math.round((this.windowFrames * 1000) / windowElapsed);
    this.windowFrames = 0;
    this.windowStartTs = now;

    if (this.frameIntervalsMs.length > 0) {
      const sumInt = this.frameIntervalsMs.reduce((a, b) => a + b, 0);
      this.avgFrameMs = sumInt / this.frameIntervalsMs.length;
      this.avgFps = Math.round(1000 / Math.max(1, this.avgFrameMs));

      const sorted = [...this.frameIntervalsMs].sort((a, b) => a - b);
      const p99Idx = Math.min(sorted.length - 1, Math.floor(sorted.length * 0.99));
      const p99Ms = sorted[p99Idx] || this.avgFrameMs;
      this.onePercentLowFps = Math.round(1000 / Math.max(1, p99Ms));
    }

    if (this.frameWorkMs.length > 0) {
      this.avgWorkMs =
        this.frameWorkMs.reduce((a, b) => a + b, 0) / this.frameWorkMs.length;
    }

    return this.evaluateAdaptation(now);
  }

  evaluateAdaptation(now) {
    const profile = this.getActiveProfile();
    const curIdx = TIER_ORDER.indexOf(this.activeTier);
    const ceilingIdx = Math.min(this.getModeCeilingIndex(), this.getDeviceCeilingIndex());
    const targetBudgetMs = 1000 / profile.targetFps;

    const frameSlow =
      this.liveFps < profile.targetFps * 0.72 ||
      this.onePercentLowFps < profile.targetFps * 0.48 ||
      this.avgWorkMs > targetBudgetMs * 0.9;

    const pressureHigh = this.thermalSeverity >= 3 || this.lowMemPressure;

    if (curIdx > ceilingIdx) {
      this.activeTier = TIER_ORDER[curIdx - 1];
      this.downgradeCooldownUntil = now + 7000;
      this.badWindows = 0;
      this.goodWindows = 0;
      this.adaptationReason = 'Device cap guard';
      return true;
    }

    if ((frameSlow || pressureHigh) && curIdx > 0) {
      this.badWindows += 1;
      this.goodWindows = 0;
      if (this.badWindows >= 3 || this.thermalSeverity >= 4) {
        this.activeTier = TIER_ORDER[curIdx - 1];
        this.badWindows = 0;
        this.downgradeCooldownUntil = now + 7000;
        this.adaptationReason = pressureHigh ? 'Thermal/RAM guard' : 'Frame-time guard';
        return true;
      }
      return false;
    }

    this.badWindows = 0;

    if (
      curIdx < ceilingIdx &&
      this.thermalSeverity < 2 &&
      !this.lowMemPressure &&
      now >= this.downgradeCooldownUntil
    ) {
      const nextProfile = TIER_PROFILES[TIER_ORDER[curIdx + 1]];
      const nextBudgetMs = 1000 / nextProfile.targetFps;
      const hasHeadroom =
        this.liveFps >= profile.targetFps * 0.92 &&
        this.onePercentLowFps >= profile.targetFps * 0.75 &&
        this.avgWorkMs < nextBudgetMs * 0.55;

      if (hasHeadroom) {
        this.goodWindows += 1;
        if (this.goodWindows >= 8) {
          this.activeTier = nextProfile.name;
          this.goodWindows = 0;
          this.adaptationReason = 'Adaptive headroom';
          return true;
        }
      } else {
        this.goodWindows = Math.max(0, this.goodWindows - 1);
      }
    }

    return false;
  }
}

const qualityController = new AdaptiveQualityController(
  initialMode,
  initialDeviceTier,
  initialLowMem,
  initialThermal
);

// 8-second real benchmark state
const benchmark = {
  active: false,
  startTs: 0,
  durationMs: 8000,
  startTier: 'MEDIUM',
  samplesMs: [],
  workMs: [],
  renderedFrames: 0,
  lastTickTs: 0,
  savedCamPos: null,
  savedTarget: null,
};

function createBackdropTexture() {
  const canvas = document.createElement('canvas');
  canvas.width = 2;
  canvas.height = 128;
  const ctx = canvas.getContext('2d');
  if (ctx) {
    const grad = ctx.createLinearGradient(0, 0, 0, 128);
    grad.addColorStop(0.0, '#28243d');
    grad.addColorStop(0.65, '#141320');
    grad.addColorStop(1.0, '#0c0b12');
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, 2, 128);
  }
  const tex = new THREE.CanvasTexture(canvas);
  tex.colorSpace = THREE.SRGBColorSpace;
  tex.minFilter = THREE.LinearFilter;
  tex.magFilter = THREE.LinearFilter;
  tex.generateMipmaps = false;
  return tex;
}

function createContactShadowMesh() {
  const size = 128;
  const canvas = document.createElement('canvas');
  canvas.width = size;
  canvas.height = size;
  const ctx = canvas.getContext('2d');
  if (ctx) {
    const grad = ctx.createRadialGradient(size / 2, size / 2, 4, size / 2, size / 2, size / 2);
    grad.addColorStop(0.0, 'rgba(0, 0, 0, 0.42)');
    grad.addColorStop(0.55, 'rgba(0, 0, 0, 0.16)');
    grad.addColorStop(1.0, 'rgba(0, 0, 0, 0.0)');
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, size, size);
  }
  const tex = new THREE.CanvasTexture(canvas);
  tex.minFilter = THREE.LinearFilter;
  tex.generateMipmaps = false;

  const geo = new THREE.PlaneGeometry(0.95, 0.95);
  const mat = new THREE.MeshBasicMaterial({
    map: tex,
    transparent: true,
    depthWrite: false,
  });
  const mesh = new THREE.Mesh(geo, mat);
  mesh.rotation.x = -Math.PI / 2;
  mesh.position.y = 0.002;
  return mesh;
}

function getEffectivePixelRatio(profile) {
  const nativeDpr = window.devicePixelRatio || 1;
  return Math.max(0.45, Math.min(nativeDpr, profile.maxDpr) * profile.resolutionScale);
}

function getInitialLoadTextureCap() {
  if (initialDeviceTier === 'LOW' || initialLowMem) {
    return Math.min(512, webGlMaxTex);
  }
  if (initialDeviceTier === 'MEDIUM') {
    return Math.min(1024, webGlMaxTex);
  }
  return Math.min(2048, webGlMaxTex);
}

function initSceneAndRenderer() {
  scene = new THREE.Scene();
  scene.background = createBackdropTexture();

  camera = new THREE.PerspectiveCamera(
    30,
    Math.max(1, window.innerWidth) / Math.max(1, window.innerHeight),
    0.1,
    20
  );
  camera.position.copy(defaultCamPos);

  const profile = qualityController.getActiveProfile();

  renderer = new THREE.WebGLRenderer({
    antialias: initialAntialias,
    alpha: false,
    powerPreference: initialDeviceTier === 'LOW' ? 'low-power' : 'default',
    stencil: false,
    depth: true,
    precision: profile.precision,
    preserveDrawingBuffer: false,
  });

  renderer.outputColorSpace = THREE.SRGBColorSpace;
  renderer.setPixelRatio(getEffectivePixelRatio(profile));
  renderer.setSize(window.innerWidth, window.innerHeight);

  canvasContainer.appendChild(renderer.domElement);

  renderer.domElement.addEventListener('webglcontextlost', (e) => {
    e.preventDefault();
    isContextLost = true;
    stopRenderLoop();
    if (loadingEl) {
      loadingEl.style.display = 'flex';
      loadingEl.textContent = 'Recovering WebGL context…';
    }
    window.AndroidBridge?.onAvatarStatus?.('WebGL Context Lost');
    window.AndroidBridge?.onCrashReport?.('WebGL', 'webglcontextlost event triggered');
  });

  renderer.domElement.addEventListener('webglcontextrestored', () => {
    isContextLost = false;
    if (loadingEl && currentVrm) loadingEl.style.display = 'none';
    applyTierSettingsToSceneAndAvatar();
    window.AndroidBridge?.onAvatarStatus?.('Ready');
    syncRenderLoopState();
  });

  try {
    const gl = renderer.getContext();
    webGlMaxTex = Number(gl.getParameter(gl.MAX_TEXTURE_SIZE) || 2048);
    const dbg = gl.getExtension('WEBGL_debug_renderer_info');
    const gpuName = dbg ? gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) : 'Android WebGL';
    window.AndroidBridge?.onWebGlCapabilities?.(webGlMaxTex, String(gpuName || 'WebGL'));
  } catch {
    // Optional GPU info query
  }

  controls = new OrbitControls(camera, renderer.domElement);
  controls.enableDamping = true;
  controls.dampingFactor = 0.08;
  controls.minDistance = 0.5;
  controls.maxDistance = 4.5;
  controls.maxPolarAngle = Math.PI * 0.85;
  controls.target.copy(defaultTarget);
  controls.update();

  hemiLight = new THREE.HemisphereLight(0xffffff, 0x8899aa, 1.35);
  scene.add(hemiLight);

  keyLight = new THREE.DirectionalLight(0xffffff, 1.75);
  keyLight.position.set(1.1, 1.8, 1.4);
  scene.add(keyLight);

  rimLight = new THREE.DirectionalLight(0xc4b5fd, 0.7);
  rimLight.position.set(-1.2, 1.4, -1.3);
  scene.add(rimLight);

  contactShadowMesh = createContactShadowMesh();
  scene.add(contactShadowMesh);

  window.addEventListener('resize', () => {
    if (!camera || !renderer) return;
    const w = Math.max(1, window.innerWidth);
    const h = Math.max(1, window.innerHeight);
    camera.aspect = w / h;
    camera.updateProjectionMatrix();
    const p = qualityController.getActiveProfile();
    renderer.setPixelRatio(getEffectivePixelRatio(p));
    renderer.setSize(w, h);
  });

  document.addEventListener('visibilitychange', () => {
    isLifecyclePaused = document.hidden;
    syncRenderLoopState();
  });

  applyTierSettingsToSceneAndAvatar();
}

function applyTierSettingsToSceneAndAvatar() {
  if (!renderer || !scene) return;
  const profile = qualityController.getActiveProfile();

  renderer.setPixelRatio(getEffectivePixelRatio(profile));
  renderer.setSize(Math.max(1, window.innerWidth), Math.max(1, window.innerHeight));

  if (profile.toneMapping === 'aces') {
    renderer.toneMapping = THREE.ACESFilmicToneMapping;
    renderer.toneMappingExposure = 1.04;
  } else {
    renderer.toneMapping = THREE.NoToneMapping;
  }

  if (profile.enableShadows && profile.shadowMapSize > 0) {
    renderer.shadowMap.enabled = true;
    renderer.shadowMap.type = THREE.PCFShadowMap;
    keyLight.castShadow = true;
    keyLight.shadow.mapSize.set(profile.shadowMapSize, profile.shadowMapSize);
    keyLight.shadow.camera.near = 0.2;
    keyLight.shadow.camera.far = 5.5;
    const d = 1.3;
    keyLight.shadow.camera.left = -d;
    keyLight.shadow.camera.right = d;
    keyLight.shadow.camera.top = d;
    keyLight.shadow.camera.bottom = -d;
    keyLight.shadow.bias = -0.0006;
  } else {
    renderer.shadowMap.enabled = false;
    keyLight.castShadow = false;
    if (keyLight.shadow.map) {
      keyLight.shadow.map.dispose();
      keyLight.shadow.map = null;
    }
  }

  if (profile.lighting === 'high') {
    hemiLight.intensity = 1.35;
    keyLight.intensity = 1.85;
    rimLight.visible = true;
    rimLight.intensity = 0.80;
  } else if (profile.lighting === 'balanced') {
    hemiLight.intensity = 1.4;
    keyLight.intensity = 1.72;
    rimLight.visible = true;
    rimLight.intensity = 0.42;
  } else {
    hemiLight.intensity = 1.5;
    keyLight.intensity = 1.6;
    rimLight.visible = false;
  }

  if (contactShadowMesh) {
    contactShadowMesh.visible = true;
  }

  if (currentVrm) {
    const toggledMats = new Set();
    currentVrm.scene.traverse((obj) => {
      if (!obj.isMesh) return;

      if (obj.userData.isOutlineMesh) {
        obj.visible = profile.enableOutlines;
        obj.castShadow = false;
        return;
      }

      obj.castShadow = Boolean(profile.enableShadows && obj.userData.castShadowEligible);
      obj.receiveShadow = false;

      const mats = Array.isArray(obj.material) ? obj.material : [obj.material];
      for (const mat of mats) {
        if (!mat || toggledMats.has(mat)) continue;
        toggledMats.add(mat);
        if (mat.userData.__origNormalMap) {
          const wantNormal = Boolean(profile.enableNormalMaps);
          const hasNormal = mat.normalMap !== null;
          if (wantNormal !== hasNormal) {
            mat.normalMap = wantNormal ? mat.userData.__origNormalMap : null;
            mat.needsUpdate = true;
          }
        }
      }
    });
  }
}

function disposeVrmObject(vrm) {
  if (!vrm) return;
  scene.remove(vrm.scene);
  try {
    VRMUtils.deepDispose(vrm.scene);
  } catch {
    vrm.scene.traverse((obj) => {
      if (obj.geometry) obj.geometry.dispose();
      if (obj.material) {
        const mats = Array.isArray(obj.material) ? obj.material : [obj.material];
        for (const m of mats) {
          for (const key of Object.keys(m)) {
            const val = m[key];
            if (val && typeof val === 'object' && val.isTexture) {
              val.dispose();
            }
          }
          m.dispose();
        }
      }
    });
  }
  THREE.Cache.clear();
}

function optimizeTextureOnLoad(tex, maxDim, useMipmaps) {
  if (!tex || !tex.isTexture) return;
  tex.anisotropy = 1;
  tex.generateMipmaps = useMipmaps;
  tex.minFilter = useMipmaps ? THREE.LinearMipmapLinearFilter : THREE.LinearFilter;

  const img = tex.image;
  if (!img) return;
  const w = img.width || img.naturalWidth || 0;
  const h = img.height || img.naturalHeight || 0;
  if (w <= maxDim && h <= maxDim) return;

  const scale = maxDim / Math.max(w, h);
  const targetW = Math.max(64, Math.round(w * scale));
  const targetH = Math.max(64, Math.round(h * scale));

  try {
    const canvas = document.createElement('canvas');
    canvas.width = targetW;
    canvas.height = targetH;
    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    ctx.drawImage(img, 0, 0, targetW, targetH);
    if (typeof img.close === 'function') {
      try {
        img.close();
      } catch {
        // Ignore if image is not closeable ImageBitmap
      }
    }
    tex.image = canvas;
    tex.needsUpdate = true;
  } catch {
    // Keep original texture if canvas rescale fails
  }
}

function prepareAndOptimizeVrm(vrm) {
  const safeCap = getInitialLoadTextureCap();
  const profile = qualityController.getActiveProfile();
  const useMipmaps = initialDeviceTier !== 'LOW' && !initialLowMem;
  const seenTex = new Set();

  if (vrm.meta?.thumbnailImage && typeof vrm.meta.thumbnailImage.close === 'function') {
    try {
      vrm.meta.thumbnailImage.close();
    } catch {
      // Ignore
    }
    vrm.meta.thumbnailImage = undefined;
  }

  vrm.scene.traverse((obj) => {
    if (!obj.isMesh) return;

    const mats = Array.isArray(obj.material) ? obj.material : [obj.material];
    const isOutline = mats.some((m) => m && m.isOutline === true);
    obj.userData.isOutlineMesh = isOutline;

    const meshName = String(obj.name || '');
    const hasTransparentMat = mats.some((m) => m && m.transparent === true);
    obj.userData.castShadowEligible =
      !isOutline && !hasTransparentMat && !meshName.toLowerCase().includes('hair');

    for (const mat of mats) {
      if (!mat) continue;
      if (!mat.userData) mat.userData = {};

      if (mat.normalMap) {
        if (initialDeviceTier === 'LOW' || initialLowMem) {
          mat.normalMap.dispose();
          mat.normalMap = null;
          mat.needsUpdate = true;
        } else {
          mat.userData.__origNormalMap = mat.normalMap;
          if (!profile.enableNormalMaps) {
            mat.normalMap = null;
            mat.needsUpdate = true;
          }
        }
      }

      for (const key of Object.keys(mat)) {
        const val = mat[key];
        if (val && typeof val === 'object' && val.isTexture && !seenTex.has(val)) {
          seenTex.add(val);
          optimizeTextureOnLoad(val, safeCap, useMipmaps);
        }
      }
      if (mat.userData.__origNormalMap && !seenTex.has(mat.userData.__origNormalMap)) {
        seenTex.add(mat.userData.__origNormalMap);
        optimizeTextureOnLoad(mat.userData.__origNormalMap, Math.min(safeCap, 1024), useMipmaps);
      }
    }
  });
}

function frameAvatar(vrm) {
  const head = vrm.humanoid?.getNormalizedBoneNode('head');
  const headY = head ? head.getWorldPosition(new THREE.Vector3()).y : 1.4;
  defaultCamPos.set(0, headY * 0.93, headY * 1.42);
  defaultTarget.set(0, headY * 0.87, 0);
  camera.position.copy(defaultCamPos);
  if (controls) {
    controls.target.copy(defaultTarget);
    controls.update();
  }
}

async function loadVrm(url, displayName) {
  if (isLoadingVrm) return;
  isLoadingVrm = true;

  const targetName = displayName || currentAvatarName;
  if (loadingEl) {
    loadingEl.style.display = 'flex';
    loadingEl.textContent = `Loading ${targetName}…`;
  }
  window.AndroidBridge?.onAvatarStatus?.('Loading…');

  try {
    const loader = new GLTFLoader();
    loader.register((parser) => new VRMLoaderPlugin(parser));
    const gltf = await loader.loadAsync(url);
    const nextVrm = gltf.userData?.vrm;

    if (!nextVrm || !nextVrm.humanoid) {
      throw new Error('Selected file is not a valid humanoid VRM avatar.');
    }

    try {
      VRMUtils.removeUnnecessaryVertices(gltf.scene);
      VRMUtils.combineSkeletons(gltf.scene);
      VRMUtils.combineMorphs(nextVrm);
    } catch {
      // Safe fallback for custom rigs with unsupported vertex attributes
    }

    VRMUtils.rotateVRM0(nextVrm);

    const arm = nextVrm.meta?.metaVersion === '0' ? -1.28 : 1.28;
    const leftArm = nextVrm.humanoid.getNormalizedBoneNode('leftUpperArm');
    const rightArm = nextVrm.humanoid.getNormalizedBoneNode('rightUpperArm');
    if (leftArm) leftArm.rotation.z = -arm;
    if (rightArm) rightArm.rotation.z = arm;

    prepareAndOptimizeVrm(nextVrm);

    // Replace existing avatar only after replacement validates and optimizes cleanly
    const previousVrm = currentVrm;
    currentVrm = nextVrm;
    currentAvatarUrl = url;
    currentAvatarName = targetName;
    if (previousVrm) {
      disposeVrmObject(previousVrm);
    }
    scene.add(nextVrm.scene);

    applyTierSettingsToSceneAndAvatar();
    frameAvatar(nextVrm);

    if (loadingEl) loadingEl.style.display = 'none';
    window.AndroidBridge?.onAvatarStatus?.('Ready');
    window.AndroidBridge?.onAvatarReady?.(targetName, url);
  } catch (err) {
    const msg = err?.message || String(err);
    if (loadingEl) {
      if (currentVrm) {
        loadingEl.style.display = 'none';
      } else {
        loadingEl.style.display = 'flex';
        loadingEl.textContent = 'Failed to load avatar: ' + msg;
      }
    }
    window.AndroidBridge?.onAvatarStatus?.('Error: ' + msg);
    window.AndroidBridge?.onAvatarError?.(msg);
    window.AndroidBridge?.onCrashReport?.('VrmLoader', msg);
  } finally {
    isLoadingVrm = false;
  }
}

function updateAvatarFrame(vrm, dt, profile) {
  const animStart = performance.now();

  loudest = Math.max(0.08, loudest * 0.994, targetMouth);
  const benchMouth = benchmark.active ? (0.45 + 0.45 * Math.sin(idleTime * 11)) : 0;
  const effectiveTarget = benchmark.active ? benchMouth : targetMouth;
  const activeSpeak = benchmark.active ? true : speakingState;

  const normalized = activeSpeak ? Math.min(1, effectiveTarget / loudest) : 0;
  smoothMouth += (normalized - smoothMouth) * 0.45;

  const em = vrm.expressionManager;
  if (em) {
    em.setValue('aa', smoothMouth);
    em.setValue('ih', smoothMouth * 0.18);

    blinkTimer -= dt;
    if (blinkTimer <= 0 && blinkProgress < 0) {
      blinkProgress = 0;
    }
    if (blinkProgress >= 0) {
      blinkProgress += dt * 7.5;
      const blinkVal = blinkProgress <= 1 ? blinkProgress : Math.max(0, 2 - blinkProgress);
      em.setValue('blink', blinkVal);
      if (blinkProgress >= 2) {
        blinkProgress = -1;
        blinkTimer = 2.6 + Math.random() * 2.8;
        em.setValue('blink', 0);
      }
    }
  }

  const chest = vrm.humanoid?.getNormalizedBoneNode('chest');
  if (chest) {
    chest.rotation.x = Math.sin(idleTime * 1.6) * 0.015;
  }
  const head = vrm.humanoid?.getNormalizedBoneNode('head');
  if (head) {
    head.rotation.z = Math.sin(idleTime * 0.9) * 0.022;
    head.rotation.y = Math.sin(idleTime * 0.55) * 0.03;
    if (activeSpeak) {
      head.rotation.x = Math.sin(idleTime * 4.5) * 0.02 * smoothMouth;
    } else {
      head.rotation.x = Math.sin(idleTime * 1.1) * 0.012;
    }
  }

  // Decoupled VRM sub-updates: keep eyes, expressions & lip-sync every frame, step hair physics cleanly
  vrm.humanoid.update();
  if (vrm.lookAt) vrm.lookAt.update(dt);
  if (vrm.expressionManager) vrm.expressionManager.update();
  if (vrm.nodeConstraintManager) vrm.nodeConstraintManager.update();

  springAccumDt += dt;
  const springMinInterval = 1 / profile.springStepHz;
  if (vrm.springBoneManager && springAccumDt >= springMinInterval - 0.001) {
    vrm.springBoneManager.update(Math.min(springAccumDt, 0.05));
    springAccumDt = 0;
  }

  if (vrm.materials) {
    for (let i = 0; i < vrm.materials.length; i += 1) {
      const m = vrm.materials[i];
      if (m && typeof m.update === 'function') m.update(dt);
    }
  }

  return performance.now() - animStart;
}

function finishBenchmark(now) {
  benchmark.active = false;
  if (benchmark.savedCamPos && camera) {
    camera.position.copy(benchmark.savedCamPos);
  }
  if (benchmark.savedTarget && controls) {
    controls.target.copy(benchmark.savedTarget);
    controls.update();
  }

  const samples = benchmark.samplesMs;
  const sum = samples.reduce((a, b) => a + b, 0);
  const avgMs = samples.length > 0 ? sum / samples.length : 0;
  const avgFps = avgMs > 0 ? Math.round(1000 / avgMs) : 0;
  const sorted = [...samples].sort((a, b) => a - b);
  const p99Ms = sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * 0.99))] || avgMs;
  const onePercentLow = p99Ms > 0 ? Math.round(1000 / p99Ms) : 0;
  const avgWork =
    benchmark.workMs.length > 0
      ? benchmark.workMs.reduce((a, b) => a + b, 0) / benchmark.workMs.length
      : 0;

  const profile = qualityController.getActiveProfile();
  const payload = {
    mode: qualityController.selectedMode,
    startTier: benchmark.startTier,
    endTier: qualityController.activeTier,
    frames: benchmark.renderedFrames,
    durationMs: Math.round(now - benchmark.startTs),
    avgFps,
    onePercentLowFps: onePercentLow,
    avgFrameMs: Number(avgMs.toFixed(1)),
    avgWorkMs: Number(avgWork.toFixed(1)),
    pixelRatio: Number(getEffectivePixelRatio(profile).toFixed(2)),
    drawCalls: renderer?.info?.render?.calls || 0,
    triangles: renderer?.info?.render?.triangles || 0,
  };
  window.AndroidBridge?.onBenchmarkComplete?.(JSON.stringify(payload));
}

function emitTelemetrySnapshot(profile) {
  const payload = {
    selectedMode: qualityController.selectedMode,
    activeTier: qualityController.activeTier,
    reason: qualityController.adaptationReason,
    liveFps: qualityController.liveFps,
    avgFps: qualityController.avgFps,
    onePercentLowFps: qualityController.onePercentLowFps,
    avgFrameMs: Number(qualityController.avgFrameMs.toFixed(1)),
    avgWorkMs: Number(qualityController.avgWorkMs.toFixed(1)),
    animMs: Number(qualityController.lastAnimMs.toFixed(2)),
    renderMs: Number(qualityController.lastRenderMs.toFixed(2)),
    pixelRatio: Number(getEffectivePixelRatio(profile).toFixed(2)),
    drawCalls: renderer?.info?.render?.calls || 0,
    triangles: renderer?.info?.render?.triangles || 0,
    geometries: renderer?.info?.memory?.geometries || 0,
    textures: renderer?.info?.memory?.textures || 0,
    avatarName: currentAvatarName,
  };
  window.AndroidBridge?.onRendererTelemetry?.(JSON.stringify(payload));
}

function renderTick(now) {
  if (!renderer || !scene || !camera || isContextLost) return;
  if (isLifecyclePaused || !isAvatarVisible) return;

  const profile = qualityController.getActiveProfile();
  const targetStepMs = 1000 / profile.targetFps;

  // Phase-accumulated frame pacing eliminates 60Hz vsync 45->30 quantization
  if (nextFrameDueTs === 0) nextFrameDueTs = now;
  if (profile.targetFps < 60 && now < nextFrameDueTs - 2.2) {
    return;
  }
  nextFrameDueTs = Math.max(nextFrameDueTs + targetStepMs, now - targetStepMs);

  const rawDtMs = lastRenderedTs > 0 ? now - lastRenderedTs : targetStepMs;
  lastRenderedTs = now;
  const dt = Math.min(0.1, Math.max(0.001, rawDtMs / 1000));
  idleTime += dt;

  if (benchmark.active && currentVrm) {
    const progress = (now - benchmark.startTs) / benchmark.durationMs;
    const angle = Math.sin(progress * Math.PI * 2) * 0.25;
    camera.position.x = Math.sin(angle) * defaultCamPos.z * 0.45;
    camera.position.z = defaultCamPos.z * Math.cos(angle * 0.5);
    camera.lookAt(defaultTarget);
  }

  let animMs = 0;
  if (currentVrm) {
    animMs = updateAvatarFrame(currentVrm, dt, profile);
  }

  const renderStart = performance.now();
  controls?.update();
  renderer.render(scene, camera);
  const renderMs = performance.now() - renderStart;

  if (benchmark.active) {
    if (benchmark.lastTickTs > 0) {
      benchmark.samplesMs.push(now - benchmark.lastTickTs);
      benchmark.workMs.push(animMs + renderMs);
      benchmark.renderedFrames += 1;
    }
    benchmark.lastTickTs = now;
    if (now - benchmark.startTs >= benchmark.durationMs) {
      finishBenchmark(now);
    }
  }

  const shouldStep = qualityController.recordFrame(rawDtMs, animMs, renderMs, now);
  if (shouldStep) {
    applyTierSettingsToSceneAndAvatar();
  }
  if (lastLoopTs === 0 || now - lastLoopTs >= 1000) {
    lastLoopTs = now;
    emitTelemetrySnapshot(qualityController.getActiveProfile());
  }
}

function stopRenderLoop() {
  renderer?.setAnimationLoop(null);
}

function syncRenderLoopState() {
  if (!renderer) return;
  if (isLifecyclePaused || !isAvatarVisible || isContextLost) {
    stopRenderLoop();
    lastRenderedTs = 0;
    nextFrameDueTs = 0;
  } else {
    lastRenderedTs = performance.now();
    nextFrameDueTs = lastRenderedTs;
    renderer.setAnimationLoop(renderTick);
  }
}

const viewerApi = {
  setMouthLevel(level) {
    const val = Number(level) || 0;
    targetMouth = val;
    speakingState = val > 0.004;
  },
  setSpeaking(isSpeaking) {
    speakingState = Boolean(isSpeaking);
    if (!speakingState) targetMouth = 0;
  },
  setPaused(paused) {
    isLifecyclePaused = Boolean(paused);
    syncRenderLoopState();
  },
  setAvatarVisible(visible) {
    isAvatarVisible = Boolean(visible);
    syncRenderLoopState();
  },
  setSystemPressure(thermalSeverity, lowMem) {
    if (qualityController.updateSystemPressure(thermalSeverity, lowMem)) {
      applyTierSettingsToSceneAndAvatar();
      emitTelemetrySnapshot(qualityController.getActiveProfile());
    }
  },
  resetCamera() {
    if (!camera || !controls) return;
    camera.position.copy(defaultCamPos);
    controls.target.copy(defaultTarget);
    controls.update();
  },
  loadAvatar(url, displayName) {
    loadVrm(url, displayName);
  },
  applyQuality(modeName) {
    qualityController.setMode(modeName);
    applyTierSettingsToSceneAndAvatar();
    emitTelemetrySnapshot(qualityController.getActiveProfile());
  },
  startBenchmark() {
    if (benchmark.active) return false;
    benchmark.active = true;
    benchmark.startTs = performance.now();
    benchmark.startTier = qualityController.activeTier;
    benchmark.samplesMs = [];
    benchmark.workMs = [];
    benchmark.renderedFrames = 0;
    benchmark.lastTickTs = 0;
    benchmark.savedCamPos = camera ? camera.position.clone() : null;
    benchmark.savedTarget = controls ? controls.target.clone() : null;
    return true;
  },
  getStats() {
    const profile = qualityController.getActiveProfile();
    return {
      selectedMode: qualityController.selectedMode,
      activeTier: qualityController.activeTier,
      fps: qualityController.liveFps,
      avgFps: qualityController.avgFps,
      onePercentLowFps: qualityController.onePercentLowFps,
      resolutionScale: getEffectivePixelRatio(profile),
      drawCalls: renderer?.info?.render?.calls || 0,
      triangles: renderer?.info?.render?.triangles || 0,
      avatarName: currentAvatarName,
    };
  },
};

window.yueViewer = viewerApi;
window.uaViewer = viewerApi;

initSceneAndRenderer();
syncRenderLoopState();
loadVrm(currentAvatarUrl, currentAvatarName);
