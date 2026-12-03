import * as THREE from 'three';
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js';
import { OrbitControls } from 'three/examples/jsm/controls/OrbitControls.js';
import { VRMLoaderPlugin, VRMUtils } from '@pixiv/three-vrm';

const params = new URLSearchParams(window.location.search);
let lowRamMode = params.get('lowRam') !== '0';

const canvasContainer = document.getElementById('canvas-wrap');
const loadingEl = document.getElementById('loading');

let renderer;
let scene;
let camera;
let controls;
let currentVrm = null;

let targetMouth = 0;
let smoothMouth = 0;
let loudest = 0.08;
let speakingState = false;
let blinkTimer = 2.5;
let blinkProgress = -1;
let idleTime = 0;
let defaultCamPos = new THREE.Vector3(0, 1.35, 1.9);
let defaultTarget = new THREE.Vector3(0, 1.25, 0);

function createRenderer() {
  if (renderer) {
    renderer.dispose();
    if (renderer.domElement && renderer.domElement.parentNode) {
      renderer.domElement.parentNode.removeChild(renderer.domElement);
    }
  }

  renderer = new THREE.WebGLRenderer({
    antialias: !lowRamMode,
    alpha: true,
    powerPreference: lowRamMode ? 'low-power' : 'default',
    stencil: false,
    precision: lowRamMode ? 'mediump' : 'highp',
    preserveDrawingBuffer: false,
  });

  const maxDpr = lowRamMode ? 1.0 : 1.5;
  renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, maxDpr));
  renderer.setSize(window.innerWidth, window.innerHeight);
  renderer.outputColorSpace = THREE.SRGBColorSpace;
  canvasContainer.appendChild(renderer.domElement);

  renderer.domElement.addEventListener('webglcontextlost', (e) => {
    e.preventDefault();
    if (loadingEl) {
      loadingEl.style.display = 'flex';
      loadingEl.textContent = 'WebGL paused to save memory…';
    }
  });

  renderer.domElement.addEventListener('webglcontextrestored', () => {
    if (loadingEl) loadingEl.style.display = 'none';
  });
}

function initScene() {
  scene = new THREE.Scene();
  camera = new THREE.PerspectiveCamera(
    30,
    window.innerWidth / window.innerHeight,
    0.1,
    20
  );

  const hemiLight = new THREE.HemisphereLight(0xffffff, 0x99aabb, 1.4);
  scene.add(hemiLight);

  const dirLight = new THREE.DirectionalLight(0xffffff, 1.8);
  dirLight.position.set(1.0, 1.4, 1.2);
  scene.add(dirLight);

  createRenderer();

  controls = new OrbitControls(camera, renderer.domElement);
  controls.enableDamping = true;
  controls.dampingFactor = 0.08;
  controls.minDistance = 0.5;
  controls.maxDistance = 4.5;
  controls.maxPolarAngle = Math.PI * 0.85;

  window.addEventListener('resize', () => {
    if (!camera || !renderer) return;
    camera.aspect = window.innerWidth / window.innerHeight;
    camera.updateProjectionMatrix();
    renderer.setSize(window.innerWidth, window.innerHeight);
  });
}

function disposeCurrentVrm() {
  if (!currentVrm) return;
  scene.remove(currentVrm.scene);
  try {
    VRMUtils.deepDispose(currentVrm.scene);
  } catch {
    currentVrm.scene.traverse((obj) => {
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
  currentVrm = null;
}

function frameAvatar(vrm) {
  const head = vrm.humanoid?.getNormalizedBoneNode('head');
  const headY = head
    ? head.getWorldPosition(new THREE.Vector3()).y
    : 1.4;
  defaultCamPos.set(0, headY * 0.93, headY * 1.42);
  defaultTarget.set(0, headY * 0.87, 0);
  camera.position.copy(defaultCamPos);
  controls.target.copy(defaultTarget);
  controls.update();
}

async function loadVrm(url) {
  if (loadingEl) {
    loadingEl.style.display = 'flex';
    loadingEl.textContent = 'Loading Riko 3D…';
  }

  try {
    disposeCurrentVrm();
    const loader = new GLTFLoader();
    loader.register((parser) => new VRMLoaderPlugin(parser));
    const gltf = await loader.loadAsync(url);
    const vrm = gltf.userData.vrm;

    try {
      VRMUtils.removeUnnecessaryVertices(gltf.scene);
      VRMUtils.combineSkeletons(gltf.scene);
    } catch {
      // Optional optimization; safe to skip on non-standard VRMs
    }

    VRMUtils.rotateVRM0(vrm);

    const arm = vrm.meta?.metaVersion === '0' ? -1.28 : 1.28;
    const leftArm = vrm.humanoid?.getNormalizedBoneNode('leftUpperArm');
    const rightArm = vrm.humanoid?.getNormalizedBoneNode('rightUpperArm');
    if (leftArm) leftArm.rotation.z = -arm;
    if (rightArm) rightArm.rotation.z = arm;

    scene.add(vrm.scene);
    currentVrm = vrm;
    frameAvatar(vrm);

    if (loadingEl) loadingEl.style.display = 'none';
    window.AndroidBridge?.onAvatarReady?.();
  } catch (err) {
    const msg = err?.message || String(err);
    if (loadingEl) {
      loadingEl.style.display = 'flex';
      loadingEl.textContent = 'Failed to load avatar: ' + msg;
    }
    window.AndroidBridge?.onAvatarError?.(msg);
  }
}

let lastRenderTime = 0;
const clock = new THREE.Clock();

function animate(now) {
  requestAnimationFrame(animate);

  const minFrameMs = lowRamMode ? 33 : 16; // 30fps on 2GB RAM devices
  if (now - lastRenderTime < minFrameMs) return;
  lastRenderTime = now;

  const dt = Math.min(clock.getDelta(), 0.1);
  idleTime += dt;

  if (currentVrm) {
    // Smooth lip-sync driven by Gemini audio PCM RMS
    loudest = Math.max(0.08, loudest * 0.994, targetMouth);
    const normalized = speakingState ? Math.min(1, targetMouth / loudest) : 0;
    smoothMouth += (normalized - smoothMouth) * 0.45;

    const em = currentVrm.expressionManager;
    if (em) {
      em.setValue('aa', smoothMouth);
      em.setValue('ih', smoothMouth * 0.18);

      // Natural blinking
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

    // Subtle idle breathing & head motion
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

  controls.update();
  renderer.render(scene, camera);
}

window.rikoViewer = {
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
  loadAvatar(url) {
    loadVrm(url);
  },
  setLowRamMode(enabled) {
    const next = Boolean(enabled);
    if (next === lowRamMode) return;
    lowRamMode = next;
    const maxDpr = lowRamMode ? 1.0 : 1.5;
    renderer?.setPixelRatio(Math.min(window.devicePixelRatio || 1, maxDpr));
  },
};

initScene();
const initialAvatar = params.get('avatar') || './sample_avatar.vrm';
loadVrm(initialAvatar);
requestAnimationFrame(animate);
