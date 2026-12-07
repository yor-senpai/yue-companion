import * as THREE from 'three';

const EMOTION_RECIPES = {
  neutral:   { happy: 0.00, sad: 0.00, angry: 0.00, relaxed: 0.05, surprised: 0.00 },
  calm:      { happy: 0.08, sad: 0.00, angry: 0.00, relaxed: 0.35, surprised: 0.00 },
  happy:     { happy: 0.62, sad: 0.00, angry: 0.00, relaxed: 0.18, surprised: 0.00 },
  curious:   { happy: 0.14, sad: 0.00, angry: 0.00, relaxed: 0.05, surprised: 0.24 },
  surprised: { happy: 0.06, sad: 0.00, angry: 0.00, relaxed: 0.00, surprised: 0.72 },
  thinking:  { happy: 0.00, sad: 0.08, angry: 0.10, relaxed: 0.15, surprised: 0.05 },
  sad:       { happy: 0.00, sad: 0.65, angry: 0.00, relaxed: 0.05, surprised: 0.00 },
  confident: { happy: 0.34, sad: 0.00, angry: 0.00, relaxed: 0.30, surprised: 0.00 },
  excited:   { happy: 0.78, sad: 0.00, angry: 0.00, relaxed: 0.00, surprised: 0.32 },
};

// VRM 1.0 -> VRM 0.x fallback mapping
const V0_ALIAS = {
  happy: 'joy',
  sad: 'sorrow',
  relaxed: 'fun',
  surprised: 'surprise',
};

/**
 * Manages context-driven facial expressions, natural blinking, and subtle lookAt eye saccades
 * across both VRM 1.0 and VRM 0.x avatars.
 */
export class ExpressionController {
  constructor() {
    this.emotion = 'calm';
    this.available = new Set();
    this.weights = { happy: 0, sad: 0, angry: 0, relaxed: 0, surprised: 0 };

    this.blinkTimer = 2.1;
    this.blinkProgress = -1;
    this.doubleBlinkQueued = false;

    this.saccadeTimer = 1.4;
    this.lookOffset = { x: 0, y: 0 };
    this.lookTargetOffset = { x: 0, y: 0 };
    // Three-VRM's VRMLookAt calls target.getWorldPosition(vec) every frame, so target MUST be an Object3D
    this.lookAtTargetObj = new THREE.Object3D();
    this.lookAtTargetObj.name = 'YueLookAtTarget';
  }

  inspectVrm(vrm) {
    this.available.clear();
    const em = vrm?.expressionManager;
    if (!em) return this.available;
    const map = em.expressionMap || em._expressionMap;
    if (map && typeof map === 'object') {
      if (map instanceof Map) {
        for (const k of map.keys()) this.available.add(k);
      } else {
        for (const k of Object.keys(map)) this.available.add(k);
      }
    }
    // Probe common presets safely
    for (const key of ['aa', 'ih', 'ou', 'ee', 'oh', 'blink', 'happy', 'joy', 'sad', 'sorrow', 'angry', 'relaxed', 'fun', 'surprised', 'surprise', 'neutral']) {
      if (typeof em.getExpression === 'function') {
        if (em.getExpression(key)) this.available.add(key);
      } else {
        this.available.add(key);
      }
    }
    return this.available;
  }

  setEmotion(emotionName) {
    const key = String(emotionName || 'calm').trim().toLowerCase();
    this.emotion = EMOTION_RECIPES[key] ? key : 'calm';
  }

  setExpression(exprName) {
    const key = String(exprName || 'calm').trim().toLowerCase();
    if (key === 'joy') return this.setEmotion('happy');
    if (key === 'fun') return this.setEmotion('calm');
    if (key === 'sorrow') return this.setEmotion('sad');
    this.setEmotion(key);
  }

  update(vrm, dt, sessionState, camera) {
    if (!vrm) return;
    const em = vrm.expressionManager;
    const recipe = EMOTION_RECIPES[this.emotion] || EMOTION_RECIPES.calm;
    const k = Math.min(1, dt * 6.5);

    for (const key of Object.keys(this.weights)) {
      const target = recipe[key] || 0;
      this.weights[key] += (target - this.weights[key]) * k;
      if (em) {
        const appliedName = this.available.has(key) ? key : V0_ALIAS[key];
        if (appliedName && (this.available.size === 0 || this.available.has(appliedName))) {
          try {
            em.setValue(appliedName, this.weights[key]);
          } catch {
            // Skip unsupported blendshape
          }
        }
      }
    }

    // Natural blinking with occasional realistic double-blink
    if (em) {
      this.blinkTimer -= dt;
      if (this.blinkTimer <= 0 && this.blinkProgress < 0) {
        this.blinkProgress = 0;
      }
      if (this.blinkProgress >= 0) {
        this.blinkProgress += dt * 8.2;
        const blinkVal = this.blinkProgress <= 1 ? this.blinkProgress : Math.max(0, 2 - this.blinkProgress);
        try {
          em.setValue('blink', blinkVal);
        } catch {
        }
        if (this.blinkProgress >= 2) {
          this.blinkProgress = -1;
          try {
            em.setValue('blink', 0);
          } catch {
          }
          if (!this.doubleBlinkQueued && Math.random() < 0.22) {
            this.doubleBlinkQueued = true;
            this.blinkTimer = 0.14;
          } else {
            this.doubleBlinkQueued = false;
            this.blinkTimer = 2.4 + Math.random() * 3.1;
          }
        }
      }
    }

    // Subtle natural eye gaze / saccades toward camera or thinking angle
    this.ensureLookAtTarget(vrm, camera, vrm.scene?.parent || null);
    if (vrm.lookAt && camera) {
      this.saccadeTimer -= dt;
      if (this.saccadeTimer <= 0) {
        if (sessionState === 'PROCESSING' || this.emotion === 'thinking') {
          this.lookTargetOffset.x = (Math.random() > 0.5 ? 1 : -1) * (0.24 + Math.random() * 0.14);
          this.lookTargetOffset.y = 0.18 + Math.random() * 0.10;
          this.saccadeTimer = 1.2 + Math.random() * 1.4;
        } else if (sessionState === 'LISTENING' || sessionState === 'USER_SPEAKING') {
          // Attentive eye contact toward user/camera with tiny natural micro-drift
          this.lookTargetOffset.x = (Math.random() - 0.5) * 0.05;
          this.lookTargetOffset.y = (Math.random() - 0.5) * 0.03;
          this.saccadeTimer = 1.6 + Math.random() * 1.5;
        } else if (sessionState === 'YUE_SPEAKING') {
          this.lookTargetOffset.x = (Math.random() - 0.5) * 0.10;
          this.lookTargetOffset.y = (Math.random() - 0.5) * 0.06;
          this.saccadeTimer = 1.1 + Math.random() * 1.3;
        } else {
          this.lookTargetOffset.x = (Math.random() - 0.5) * 0.22;
          this.lookTargetOffset.y = (Math.random() - 0.5) * 0.10;
          this.saccadeTimer = 2.0 + Math.random() * 2.5;
        }
      }

      const lookK = Math.min(1, dt * 5.0);
      this.lookOffset.x += (this.lookTargetOffset.x - this.lookOffset.x) * lookK;
      this.lookOffset.y += (this.lookTargetOffset.y - this.lookOffset.y) * lookK;

      const targetObj = vrm.lookAt.target;
      if (targetObj && targetObj.isObject3D && typeof targetObj.getWorldPosition === 'function') {
        targetObj.position.set(
          camera.position.x + this.lookOffset.x,
          camera.position.y + this.lookOffset.y,
          camera.position.z
        );
        targetObj.updateMatrixWorld(true);
      }
    }
  }

  ensureLookAtTarget(vrm, camera, sceneRef = null) {
    if (!vrm?.lookAt) return null;
    const current = vrm.lookAt.target;
    const valid = current && current.isObject3D && typeof current.getWorldPosition === 'function';
    if (!valid) {
      if (sceneRef && this.lookAtTargetObj.parent !== sceneRef) {
        sceneRef.add(this.lookAtTargetObj);
      }
      if (camera?.position) {
        this.lookAtTargetObj.position.copy(camera.position);
        this.lookAtTargetObj.updateMatrixWorld(true);
      }
      vrm.lookAt.target = this.lookAtTargetObj;
    } else if (sceneRef && current === this.lookAtTargetObj && current.parent !== sceneRef) {
      sceneRef.add(current);
    }
    return vrm.lookAt.target;
  }

  releaseLookAtTarget(vrm) {
    if (vrm?.lookAt) {
      vrm.lookAt.target = null;
    }
    if (this.lookAtTargetObj.parent) {
      this.lookAtTargetObj.parent.remove(this.lookAtTargetObj);
    }
  }
}
