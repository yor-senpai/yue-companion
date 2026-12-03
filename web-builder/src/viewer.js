import * as THREE from 'three';
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js';
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js';
import { VRMLoaderPlugin, VRMUtils } from '@pixiv/three-vrm';

const QUALITY_PROFILES = {
  HIGH: {
    name: 'HIGH',
    resolutionScale: 1.0,
    maxDpr: 2.0,
    antialias: true,
    powerPreference: 'high-performance',
    precision: 'highp',
    maxFps: 60,
    shadowQuality: 'high',
    shadowMapSize: 1024,
    textureQuality: 'high',
    maxTextureSize: 2048,
    lightingQuality: 'high',
    postProcessing: 'enabled',
  },
  MEDIUM: {
    name: 'MEDIUM',
    resolutionScale: 0.8,
    maxDpr: 1.5,
    antialias: true,
    powerPreference: 'default',
    precision: 'mediump',
    maxFps: 45,
    shadowQuality: 'medium',
    shadowMapSize: 512,
    textureQuality: 'medium',
    maxTextureSize: 1024,
    lightingQuality: 'balanced',
    postProcessing: 'limited',
  },
  LOW: {
    name: 'LOW',
    resolutionScale: 0.6,
    maxDpr: 1.0,
    antialias: false,
    powerPreference: 'low-power',
    precision: 'mediump',
    maxFps: 30,
    shadowQuality: 'disabled',
    shadowMapSize: 0,
    textureQuality: 'low',
    maxTextureSize: 512,
    lightingQuality: 'simple',
    postProcessing: 'disabled',
  },
};

function normalizeQuality(name) {
  const key = String(name || 'MEDIUM').toUpperCase();
  return QUALITY_PROFILES[key] ? key : 'MEDIUM';
}

const params = new URLSearchParams(window.location.search);
let currentQuality = normalizeQuality(params.get('quality') || 'MEDIUM');
let currentAvatarUrl = params.get('avatar') || './sample_avatar.vrm';
let currentAvatarName = params.get('avatarName') || 'UA Default (sample_avatar.vrm)';

const canvasContainer = document.getElementById('canvas-wrap');
const loadingEl = document.getElementById('loading');

let renderer = null;
let scene = null;
let camera = null;
let controls = null;
let hemiLight = null;
let keyLight = null;
let rimLight = null;
let shadowFloor = null;
let currentVrm = null;
let loadedMaxTextureCap = 2048;

let targetMouth = 0;
let smoothMouth = 0;
let loudest = 0.08;
let speakingState = false;
let blinkTimer = 2.5;
let blinkProgress = -1;
let idleTime = 0;
let defaultCamPos = new THREE.Vector3(0, 1.35, 1.9);
let defaultTarget = new THREE.Vector3(0, 1.25, 0);

let animationLoopStarted = false;
let lastRenderTime = 0;
let fpsFrameCount = 0;
let fpsWindowStart = performance.now();
let currentFps = 0;
const clock = new THREE.Clock();

function getProfile() {
  return QUALITY_PROFILES[currentQuality] || QUALITY_PROFILES.MEDIUM;
}

function getEffectivePixelRatio(profile) {
  const dpr = window.devicePixelRatio || 1;
  return Math.max(0.5, Math.min(dpr, profile.maxDpr) * profile.resolutionScale);
}

function disposeControls() {
  if (controls) {
    controls.dispose();
    controls = null;
  }
}

function createRenderer() {
  const profile = getProfile();

  disposeControls();
  if (renderer) {
    renderer.dispose();
    if (renderer.domElement && renderer.domElement.parentNode) {
      renderer.domElement.parentNode.removeChild(renderer.domElement);
    }
    renderer = null;
  }

  renderer = new THREE.WebGLRenderer({
    antialias: profile.antialias,
    alpha: true,
    powerPreference: profile.powerPreference,
    stencil: false,
    precision: profile.precision,
    preserveDrawingBuffer: false,
  });

  const effectiveScale = getEffectivePixelRatio(profile);
  renderer.setPixelRatio(effectiveScale);
  renderer.setSize(window.innerWidth, window.innerHeight);
  renderer.outputColorSpace = THREE.SRGBColorSpace;

  if (profile.postProcessing === 'enabled') {
    renderer.toneMapping = THREE.ACESFilmicToneMapping;
    renderer.toneMappingExposure = 1.05;
  } else if (profile.postProcessing === 'limited') {
    renderer.toneMapping = THREE.NeutralToneMapping;
    renderer.toneMappingExposure = 1.0;
  } else {
    renderer.toneMapping = THREE.NoToneMapping;
  }

  if (profile.shadowQuality === 'disabled') {
    renderer.shadowMap.enabled = false;
  } else {
    renderer.shadowMap.enabled = true;
    renderer.shadowMap.type =
      profile.shadowQuality === 'high' ? THREE.PCFSoftShadowMap : THREE.PCFShadowMap;
  }

  canvasContainer.appendChild(renderer.domElement);

  renderer.domElement.addEventListener('webglcontextlost', (e) => {
    e.preventDefault();
    if (loadingEl) {
      loadingEl.style.display = 'flex';
      loadingEl.textContent = 'WebGL paused to save memory…';
    }
    window.AndroidBridge?.onAvatarStatus?.('WebGL Context Lost');
  });

  renderer.domElement.addEventListener('webglcontextrestored', () => {
    if (loadingEl) loadingEl.style.display = 'none';
    window.AndroidBridge?.onAvatarStatus?.('Ready');
  });

  try {
    const gl = renderer.getContext();
    const maxTexSize = gl.getParameter(gl.MAX_TEXTURE_SIZE) || 2048;
    const dbg = gl.getExtension('WEBGL_debug_renderer_info');
    const gpuName = dbg ? gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) : 'Android WebGL';
    window.AndroidBridge?.onWebGlCapabilities?.(Number(maxTexSize), String(gpuName || 'WebGL'));
  } catch {
    // Optional capability probe
  }

  controls = new OrbitControls(camera, renderer.domElement);
  controls.enableDamping = true;
  controls.dampingFactor = 0.08;
  controls.minDistance = 0.5;
  controls.maxDistance = 4.5;
  controls.maxPolarAngle = Math.PI * 0.85;
  controls.target.copy(defaultTarget);
  controls.update();

  applyLightingAndShadows();
}

function applyLightingAndShadows() {
  if (!scene) return;
  const profile = getProfile();

  if (!hemiLight) {
    hemiLight = new THREE.HemisphereLight(0xffffff, 0x8899aa, 1.3);
    scene.add(hemiLight);
  }
  if (!keyLight) {
    keyLight = new THREE.DirectionalLight(0xffffff, 1.75);
    keyLight.position.set(1.1, 1.8, 1.4);
    scene.add(keyLight);
  }
  if (!rimLight) {
    rimLight = new THREE.DirectionalLight(0xc4b5fd, 0.75);
    rimLight.position.set(-1.2, 1.4, -1.3);
    scene.add(rimLight);
  }
  if (!shadowFloor) {
    const floorGeo = new THREE.PlaneGeometry(4, 4);
    const floorMat = new THREE.ShadowMaterial({ opacity: 0.22 });
    shadowFloor = new THREE.Mesh(floorGeo, floorMat);
    shadowFloor.rotation.x = -Math.PI / 2;
    shadowFloor.position.y = 0;
    shadowFloor.receiveShadow = true;
    scene.add(shadowFloor);
  }

  if (profile.lightingQuality === 'high') {
    hemiLight.intensity = 1.35;
    keyLight.intensity = 1.85;
    rimLight.visible = true;
    rimLight.intensity = 0.85;
  } else if (profile.lightingQuality === 'balanced') {
    hemiLight.intensity = 1.4;
    keyLight.intensity = 1.7;
    rimLight.visible = true;
    rimLight.intensity = 0.45;
  } else {
    hemiLight.intensity = 1.5;
    keyLight.intensity = 1.6;
    rimLight.visible = false;
  }

  const shadowsOn = profile.shadowQuality !== 'disabled';
  keyLight.castShadow = shadowsOn;
  shadowFloor.visible = shadowsOn;

  if (shadowsOn && profile.shadowMapSize > 0) {
    keyLight.shadow.mapSize.set(profile.shadowMapSize, profile.shadowMapSize);
    keyLight.shadow.camera.near = 0.2;
    keyLight.shadow.camera.far = 6;
    const d = 1.4;
    keyLight.shadow.camera.left = -d;
    keyLight.shadow.camera.right = d;
    keyLight.shadow.camera.top = d;
    keyLight.shadow.camera.bottom = -d;
    keyLight.shadow.bias = -0.0005;
    if (keyLight.shadow.map) {
      keyLight.shadow.map.dispose();
      keyLight.shadow.map = null;
    }
  }

  if (currentVrm) {
    currentVrm.scene.traverse((obj) => {
      if (obj.isMesh) {
        obj.castShadow = shadowsOn;
        obj.receiveShadow = false;
      }
    });
  }
}

function initScene() {
  scene = new THREE.Scene();
  camera = new THREE.PerspectiveCamera(
    30,
    window.innerWidth / window.innerHeight,
    0.1,
    20
  );
  camera.position.copy(defaultCamPos);

  createRenderer();

  window.addEventListener('resize', () => {
    if (!camera || !renderer) return;
    camera.aspect = window.innerWidth / window.innerHeight;
    camera.updateProjectionMatrix();
    renderer.setSize(window.innerWidth, window.innerHeight);
  });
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
}

function downscaleTextureIfNeeded(tex, maxDim, anisotropy) {
  if (!tex || !tex.isTexture) return;
  tex.anisotropy = anisotropy;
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
        // Ignore if not an ImageBitmap
      }
    }
    tex.image = canvas;
    tex.needsUpdate = true;
  } catch {
    // Keep original texture if canvas draw is blocked
  }
}

function applyTextureQualityToVrm(vrm, profile) {
  if (!vrm) return;
  const maxDim = profile.maxTextureSize;
  const maxAniso = renderer?.capabilities?.getMaxAnisotropy?.() || 1;
  const targetAniso = profile.textureQuality === 'high' ? Math.min(4, maxAniso) : 1;
  const seen = new Set();

  vrm.scene.traverse((obj) => {
    if (!obj.material) return;
    const mats = Array.isArray(obj.material) ? obj.material : [obj.material];
    for (const mat of mats) {
      for (const key of Object.keys(mat)) {
        const val = mat[key];
        if (val && typeof val === 'object' && val.isTexture && !seen.has(val)) {
          seen.add(val);
          downscaleTextureIfNeeded(val, maxDim, targetAniso);
        }
      }
    }
  });
  loadedMaxTextureCap = maxDim;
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
    } catch {
      // Optional optimization; safe to skip on custom VRM rigs
    }

    VRMUtils.rotateVRM0(nextVrm);

    const arm = nextVrm.meta?.metaVersion === '0' ? -1.28 : 1.28;
    const leftArm = nextVrm.humanoid.getNormalizedBoneNode('leftUpperArm');
    const rightArm = nextVrm.humanoid.getNormalizedBoneNode('rightUpperArm');
    if (leftArm) leftArm.rotation.z = -arm;
    if (rightArm) rightArm.rotation.z = arm;

    const profile = getProfile();
    applyTextureQualityToVrm(nextVrm, profile);

    const shadowsOn = profile.shadowQuality !== 'disabled';
    nextVrm.scene.traverse((obj) => {
      if (obj.isMesh) {
        obj.castShadow = shadowsOn;
        obj.receiveShadow = false;
      }
    });

    // Replace active avatar only AFTER replacement has fully loaded and validated
    const previousVrm = currentVrm;
    currentVrm = nextVrm;
    currentAvatarUrl = url;
    currentAvatarName = targetName;
    scene.add(nextVrm.scene);
    if (previousVrm) {
      disposeVrmObject(previousVrm);
    }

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
  }
}

function animate(now) {
  requestAnimationFrame(animate);
  if (!renderer || !scene || !camera) return;

  const profile = getProfile();
  const minFrameMs = 1000 / profile.maxFps;
  if (now - lastRenderTime < minFrameMs) return;
  lastRenderTime = now;

  fpsFrameCount += 1;
  const elapsed = now - fpsWindowStart;
  if (elapsed >= 1000) {
    currentFps = Math.round((fpsFrameCount * 1000) / elapsed);
    fpsFrameCount = 0;
    fpsWindowStart = now;
    const scale = getEffectivePixelRatio(profile);
    window.AndroidBridge?.onRendererStats?.(currentFps, scale, currentQuality);
  }

  const dt = Math.min(clock.getDelta(), 0.1);
  idleTime += dt;

  if (currentVrm) {
    loudest = Math.max(0.08, loudest * 0.994, targetMouth);
    const normalized = speakingState ? Math.min(1, targetMouth / loudest) : 0;
    smoothMouth += (normalized - smoothMouth) * 0.45;

    const em = currentVrm.expressionManager;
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

    const chest = currentVrm.humanoid?.getNormalizedBoneNode('chest');
    if (chest) {
      chest.rotation.x = Math.sin(idleTime * 1.6) * 0.015;
    }
    const head = currentVrm.humanoid?.getNormalizedBoneNode('head');
    if (head) {
      head.rotation.z = Math.sin(idleTime * 0.9) * 0.022;
      head.rotation.y = Math.sin(idleTime * 0.55) * 0.03;
      if (speakingState) {
        head.rotation.x = Math.sin(idleTime * 4.5) * 0.02 * smoothMouth;
      } else {
        head.rotation.x = Math.sin(idleTime * 1.1) * 0.012;
      }
    }

    currentVrm.update(dt);
  }

  controls?.update();
  renderer.render(scene, camera);
}

window.uaViewer = {
  setMouthLevel(level) {
    const val = Number(level) || 0;
    targetMouth = val;
    speakingState = val > 0.004;
  },
  setSpeaking(isSpeaking) {
    speakingState = Boolean(isSpeaking);
    if (!speakingState) targetMouth = 0;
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
  applyQuality(qualityName) {
    const next = normalizeQuality(qualityName);
    currentQuality = next;
    const nextProfile = getProfile();

    createRenderer();

    if (currentVrm) {
      if (nextProfile.maxTextureSize > loadedMaxTextureCap) {
        // Upgrading texture cap: reload active VRM so full-resolution textures are restored
        loadVrm(currentAvatarUrl, currentAvatarName);
      } else {
        applyTextureQualityToVrm(currentVrm, nextProfile);
        applyLightingAndShadows();
      }
    }

    const scale = getEffectivePixelRatio(nextProfile);
    window.AndroidBridge?.onRendererStats?.(currentFps, scale, currentQuality);
  },
  getStats() {
    const profile = getProfile();
    return {
      quality: currentQuality,
      fps: currentFps,
      resolutionScale: getEffectivePixelRatio(profile),
      avatarName: currentAvatarName,
    };
  },
};

initScene();
loadVrm(currentAvatarUrl, currentAvatarName);
if (!animationLoopStarted) {
  animationLoopStarted = true;
  requestAnimationFrame(animate);
}
