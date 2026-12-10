import * as THREE from 'three';
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js';
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js';
import { VRMLoaderPlugin, VRMUtils } from '@pixiv/three-vrm';

import {
  AdaptiveQualityController,
  normalizeDeviceTier,
  normalizeMode,
} from './qualityController.js';
import { LipSyncEngine } from './lipSyncEngine.js';
import { ExpressionController } from './expressionController.js';
import { MotionSystem } from './motionSystem.js';

const params = new URLSearchParams(window.location.search);
const initialMode = normalizeMode(params.get('quality') || 'AUTO');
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

let sessionState = 'IDLE';
let cameraMode = 'upper';
let springAccumDt = 0;
let lastLoopTs = 0;
let lastRenderedTs = 0;
let nextFrameDueTs = 0;

let defaultCamPos = new THREE.Vector3(0, 1.36, 1.82);
let defaultTarget = new THREE.Vector3(0, 1.24, 0);
let headRefY = 1.4;

let isLifecyclePaused = false;
let isAvatarVisible = true;
let isContextLost = false;

const qualityController = new AdaptiveQualityController(
  initialMode,
  initialDeviceTier,
  initialLowMem,
  initialThermal
);
const lipSync = new LipSyncEngine();
const expressionCtrl = new ExpressionController();
const motionSystem = new MotionSystem();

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

function createYuePurpleBackdropTexture() {
  const canvas = document.createElement('canvas');
  canvas.width = 2;
  canvas.height = 128;
  const ctx = canvas.getContext('2d');
  if (ctx) {
    const grad = ctx.createLinearGradient(0, 0, 0, 128);
    grad.addColorStop(0.0, '#251044');
    grad.addColorStop(0.55, '#100B20');
    grad.addColorStop(1.0, '#080611');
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
    grad.addColorStop(0.0, 'rgba(18, 8, 36, 0.56)');
    grad.addColorStop(0.55, 'rgba(18, 8, 36, 0.22)');
    grad.addColorStop(1.0, 'rgba(8, 6, 17, 0.0)');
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
  return Math.max(0.75, Math.min(nativeDpr, profile.maxDpr) * profile.resolutionScale);
}

function getInitialLoadTextureCap() {
  if (initialDeviceTier === 'LOW' || initialLowMem) {
    return Math.min(1024, webGlMaxTex);
  }
  if (initialDeviceTier === 'MEDIUM') {
    return Math.min(1536, webGlMaxTex);
  }
  return Math.min(2048, webGlMaxTex);
}

function initSceneAndRenderer() {
  scene = new THREE.Scene();
  scene.background = createYuePurpleBackdropTexture();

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
    precision: profile.precision || 'mediump',
    preserveDrawingBuffer: false,
  });

  renderer.setClearColor(0x080611, 1);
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
    window.AndroidBridge?.onGpuCapabilities?.(webGlMaxTex, String(gpuName || 'WebGL'));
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

  hemiLight = new THREE.HemisphereLight(0xf5f0ff, 0x251044, 1.38);
  scene.add(hemiLight);

  keyLight = new THREE.DirectionalLight(0xffffff, 1.75);
  keyLight.position.set(1.1, 1.8, 1.4);
  scene.add(keyLight);

  rimLight = new THREE.DirectionalLight(0xc4a5ff, 0.88);
  rimLight.position.set(-1.3, 1.5, -1.4);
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
    keyLight.intensity = 1.82;
    rimLight.visible = true;
    rimLight.intensity = 0.90;
  } else if (profile.lighting === 'balanced') {
    hemiLight.intensity = 1.40;
    keyLight.intensity = 1.72;
    rimLight.visible = true;
    rimLight.intensity = 0.55;
  } else {
    hemiLight.intensity = 1.48;
    keyLight.intensity = 1.62;
    rimLight.visible = false;
  }

  if (contactShadowMesh) {
    contactShadowMesh.visible = true;
  }

  if (currentVrm) {
    currentVrm.scene.traverse((obj) => {
      if (!obj.isMesh) return;
      if (obj.userData.isPureOutlineMesh) {
        obj.visible = Boolean(profile.enableOutlines);
        obj.castShadow = false;
        return;
      }

      obj.visible = true;
      obj.castShadow = Boolean(profile.enableShadows && obj.userData.castShadowEligible);
      obj.receiveShadow = false;

      const mats = Array.isArray(obj.material) ? obj.material : [obj.material];
      for (const mat of mats) {
        if (!mat) continue;
        mat.visible = mat.isOutline === true ? Boolean(profile.enableOutlines) : true;
      }
    });
  }
}

function disposeVrmObject(vrm) {
  if (!vrm) return;
  expressionCtrl.releaseLookAtTarget(vrm);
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
            if (val && typeof val === 'object' && val.isTexture) val.dispose();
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
      }
    }
    tex.image = canvas;
    tex.needsUpdate = true;
  } catch {
  }
}

function prepareAndOptimizeVrm(vrm) {
  const safeCap = getInitialLoadTextureCap();
  const useMipmaps = initialDeviceTier !== 'LOW' && !initialLowMem;
  const seenTex = new Set();

  if (vrm.meta?.thumbnailImage && typeof vrm.meta.thumbnailImage.close === 'function') {
    try {
      vrm.meta.thumbnailImage.close();
    } catch {
    }
    vrm.meta.thumbnailImage = undefined;
  }

  vrm.scene.traverse((obj) => {
    if (!obj.isMesh) return;
    obj.frustumCulled = false;

    const isArr = Array.isArray(obj.material);
    const mats = isArr ? obj.material : [obj.material];
    const isPureOutline = !isArr && mats[0] && mats[0].isOutline === true;
    obj.userData.isPureOutlineMesh = isPureOutline;

    const meshName = String(obj.name || '');
    const hasTransparentMat = mats.some((m) => m && m.transparent === true);
    obj.userData.castShadowEligible =
      !isPureOutline && !hasTransparentMat && !meshName.toLowerCase().includes('hair');

    for (const mat of mats) {
      if (!mat) continue;
      for (const key of Object.keys(mat)) {
        const val = mat[key];
        if (val && typeof val === 'object' && val.isTexture && !seenTex.has(val)) {
          seenTex.add(val);
          optimizeTextureOnLoad(val, safeCap, useMipmaps);
        }
      }
    }
  });
}

function frameAvatar(vrm, mode = cameraMode) {
  if (!vrm) return;
  vrm.humanoid?.update?.();
  vrm.scene.updateMatrixWorld(true);
  const head =
    vrm.humanoid?.getNormalizedBoneNode('head') || vrm.humanoid?.getRawBoneNode('head');
  const rawHeadY =
    head && typeof head.getWorldPosition === 'function'
      ? head.getWorldPosition(new THREE.Vector3()).y
      : 1.4;
  headRefY = Number.isFinite(rawHeadY) && rawHeadY > 0.35 ? Math.min(2.4, rawHeadY) : 1.4;
  applyCameraFraming(mode);
}

function applyCameraFraming(mode = cameraMode) {
  cameraMode = mode;
  if (mode === 'full') {
    defaultCamPos.set(0, headRefY * 0.56, headRefY * 2.25);
    defaultTarget.set(0, headRefY * 0.52, 0);
  } else if (mode === 'face') {
    defaultCamPos.set(0, headRefY * 0.99, headRefY * 0.72);
    defaultTarget.set(0, headRefY * 0.96, 0);
  } else {
    defaultCamPos.set(0, headRefY * 0.94, headRefY * 1.32);
    defaultTarget.set(0, headRefY * 0.89, 0);
  }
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
    }

    VRMUtils.rotateVRM0(nextVrm);
    prepareAndOptimizeVrm(nextVrm);

    const previousVrm = currentVrm;
    currentVrm = nextVrm;
    currentAvatarUrl = url;
    currentAvatarName = targetName;
    if (previousVrm) {
      disposeVrmObject(previousVrm);
    }
    scene.add(nextVrm.scene);
    nextVrm.scene.updateMatrixWorld(true);

    expressionCtrl.inspectVrm(nextVrm);
    expressionCtrl.ensureLookAtTarget(nextVrm, camera, scene);
    motionSystem.setSessionState(sessionState);
    applyTierSettingsToSceneAndAvatar();
    frameAvatar(nextVrm, cameraMode);
    expressionCtrl.ensureLookAtTarget(nextVrm, camera, scene);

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

  let effectiveMouth = 0;
  if (benchmark.active) {
    const benchVal = 0.45 + 0.45 * Math.sin(performance.now() * 0.011);
    lipSync.setMouthLevel(benchVal);
    effectiveMouth = lipSync.update(vrm, dt, expressionCtrl.available);
  } else {
    effectiveMouth = lipSync.update(vrm, dt, expressionCtrl.available);
  }

  expressionCtrl.update(vrm, dt, sessionState, camera);
  motionSystem.update(vrm, dt, effectiveMouth, sessionState, profile.enableFineBones);

  vrm.humanoid.update();
  if (vrm.lookAt) {
    expressionCtrl.ensureLookAtTarget(vrm, camera, scene);
    if (!vrm.lookAt.target || typeof vrm.lookAt.target.getWorldPosition === 'function') {
      vrm.lookAt.update(dt);
    }
  }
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
  lipSync.setSpeaking(false);
  if (benchmark.savedCamPos && camera) camera.position.copy(benchmark.savedCamPos);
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
    activeProfileLabel: profile.label || qualityController.activeTier,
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
    activeClip: motionSystem.currentClipId,
    emotion: expressionCtrl.emotion,
  };
  const json = JSON.stringify(payload);
  window.AndroidBridge?.onRendererTelemetry?.(json);
  window.AndroidBridge?.onTelemetry?.(json);
}

function renderTick(now) {
  if (!renderer || !scene || !camera || isContextLost) return;
  if (isLifecyclePaused || !isAvatarVisible) return;

  const profile = qualityController.getActiveProfile();
  const targetStepMs = 1000 / profile.targetFps;

  if (nextFrameDueTs === 0) nextFrameDueTs = now;
  if (profile.targetFps < 60 && now < nextFrameDueTs - 2.2) {
    return;
  }
  nextFrameDueTs = Math.max(nextFrameDueTs + targetStepMs, now - targetStepMs);

  const rawDtMs = lastRenderedTs > 0 ? now - lastRenderedTs : targetStepMs;
  lastRenderedTs = now;
  const dt = Math.min(0.1, Math.max(0.001, rawDtMs / 1000));

  if (benchmark.active && currentVrm) {
    const progress = (now - benchmark.startTs) / benchmark.durationMs;
    const angle = Math.sin(progress * Math.PI * 2) * 0.25;
    camera.position.x = Math.sin(angle) * defaultCamPos.z * 0.45;
    camera.position.z = defaultCamPos.z * Math.cos(angle * 0.5);
    camera.lookAt(defaultTarget);
  }

  let animMs = 0;
  if (currentVrm) {
    try {
      animMs = updateAvatarFrame(currentVrm, dt, profile);
    } catch (err) {
      window.AndroidBridge?.onAvatarError?.(err?.message || 'Animation loop error');
      return;
    }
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
  setSessionState(stateName) {
    sessionState = String(stateName || 'IDLE').toUpperCase();
    motionSystem.clearManualLock();
    motionSystem.setSessionState(sessionState);
    if (sessionState !== 'YUE_SPEAKING') {
      lipSync.setSpeaking(false);
    }
  },
  setEmotion(emotionName) {
    expressionCtrl.setEmotion(emotionName);
  },
  setExpression(exprName) {
    expressionCtrl.setExpression(exprName);
  },
  setLipSyncData(data) {
    const parsed = typeof data === 'string' ? JSON.parse(data) : data;
    lipSync.setLipSyncData(parsed);
  },
  setMouthLevel(level) {
    lipSync.setMouthLevel(level);
  },
  setSpeaking(isSpeaking) {
    lipSync.setSpeaking(isSpeaking);
  },
  playMotionClip(clipId, lockManual = false) {
    return motionSystem.playClip(clipId, lockManual);
  },
  registerMotionClip(clipJson) {
    return motionSystem.registry.registerClip(clipJson);
  },
  triggerGesture(gestureName) {
    motionSystem.triggerGesture(gestureName);
  },
  setCameraMode(mode) {
    applyCameraFraming(mode);
  },
  resetCamera() {
    applyCameraFraming(cameraMode);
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
      activeProfileLabel: profile.label,
      fps: qualityController.liveFps,
      avgFps: qualityController.avgFps,
      onePercentLowFps: qualityController.onePercentLowFps,
      resolutionScale: getEffectivePixelRatio(profile),
      drawCalls: renderer?.info?.render?.calls || 0,
      triangles: renderer?.info?.render?.triangles || 0,
      avatarName: currentAvatarName,
      activeClip: motionSystem.currentClipId,
      emotion: expressionCtrl.emotion,
      availableClips: motionSystem.registry.listIds(),
    };
  },
};

window.yueViewer = viewerApi;
window.uaViewer = viewerApi;

initSceneAndRenderer();
syncRenderLoopState();
loadVrm(currentAvatarUrl, currentAvatarName);
