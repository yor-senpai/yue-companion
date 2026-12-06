import * as THREE from 'three';

function smooth01(x) {
  const c = Math.max(0, Math.min(1, x));
  return c * c * (3 - 2 * c);
}

/**
 * Timeline-based Motion Clip & Blending Architecture (Part 4 & Part 6).
 * Supports keyframe motion clips (compatible with motion-reference video retargeting),
 * state-driven procedural conversational body language, and smooth crossfades.
 */
export const BUILTIN_CLIPS = {
  idle_breathing: {
    id: 'idle_breathing',
    name: 'Idle Breathing',
    duration: 6.4,
    loop: true,
    tracks: {
      bones: {
        spine: [
          { t: 0.0, euler: [0.00, 0.00, 0.00] },
          { t: 3.2, euler: [0.02, 0.02, 0.015] },
          { t: 6.4, euler: [0.00, 0.00, 0.00] },
        ],
        chest: [
          { t: 0.0, euler: [0.00, 0.00, 0.00] },
          { t: 2.8, euler: [0.028, 0.015, -0.01] },
          { t: 6.4, euler: [0.00, 0.00, 0.00] },
        ],
        head: [
          { t: 0.0, euler: [0.00, 0.02, 0.015] },
          { t: 2.2, euler: [0.025, -0.04, -0.02] },
          { t: 4.5, euler: [-0.01, 0.03, 0.025] },
          { t: 6.4, euler: [0.00, 0.02, 0.015] },
        ],
        leftUpperArm: [
          { t: 0.0, euler: [0.06, 0.04, -1.24] },
          { t: 3.2, euler: [0.08, 0.06, -1.20] },
          { t: 6.4, euler: [0.06, 0.04, -1.24] },
        ],
        rightUpperArm: [
          { t: 0.0, euler: [0.06, -0.04, 1.24] },
          { t: 3.2, euler: [0.08, -0.06, 1.20] },
          { t: 6.4, euler: [0.06, -0.04, 1.24] },
        ],
        leftLowerArm: [
          { t: 0.0, euler: [0.00, 0.00, -0.18] },
          { t: 3.2, euler: [0.00, 0.00, -0.24] },
          { t: 6.4, euler: [0.00, 0.00, -0.18] },
        ],
        rightLowerArm: [
          { t: 0.0, euler: [0.00, 0.00, 0.18] },
          { t: 3.2, euler: [0.00, 0.00, 0.24] },
          { t: 6.4, euler: [0.00, 0.00, 0.18] },
        ],
      },
    },
  },

  listening_attentive: {
    id: 'listening_attentive',
    name: 'Listening Attentive',
    duration: 3.6,
    loop: true,
    tracks: {
      bones: {
        spine: [
          { t: 0.0, euler: [0.045, 0.00, 0.00] },
          { t: 1.8, euler: [0.055, 0.02, 0.01] },
          { t: 3.6, euler: [0.045, 0.00, 0.00] },
        ],
        neck: [
          { t: 0.0, euler: [0.02, 0.00, 0.03] },
          { t: 1.8, euler: [0.03, 0.01, 0.05] },
          { t: 3.6, euler: [0.02, 0.00, 0.03] },
        ],
        head: [
          { t: 0.0, euler: [0.02, 0.00, 0.04] },
          { t: 1.0, euler: [0.07, 0.015, 0.05] },
          { t: 2.0, euler: [0.01, -0.015, 0.03] },
          { t: 3.6, euler: [0.02, 0.00, 0.04] },
        ],
        leftUpperArm: [
          { t: 0.0, euler: [0.12, 0.08, -1.18] },
          { t: 1.8, euler: [0.15, 0.10, -1.14] },
          { t: 3.6, euler: [0.12, 0.08, -1.18] },
        ],
        rightUpperArm: [
          { t: 0.0, euler: [0.12, -0.08, 1.18] },
          { t: 1.8, euler: [0.15, -0.10, 1.14] },
          { t: 3.6, euler: [0.12, -0.08, 1.18] },
        ],
        leftLowerArm: [
          { t: 0.0, euler: [0.00, 0.18, -0.34] },
          { t: 3.6, euler: [0.00, 0.18, -0.34] },
        ],
        rightLowerArm: [
          { t: 0.0, euler: [0.00, -0.18, 0.34] },
          { t: 3.6, euler: [0.00, -0.18, 0.34] },
        ],
      },
    },
  },

  thinking_ponder: {
    id: 'thinking_ponder',
    name: 'Thinking Ponder',
    duration: 4.2,
    loop: true,
    tracks: {
      bones: {
        spine: [
          { t: 0.0, euler: [-0.02, -0.04, -0.02] },
          { t: 2.1, euler: [-0.01, -0.06, -0.03] },
          { t: 4.2, euler: [-0.02, -0.04, -0.02] },
        ],
        neck: [
          { t: 0.0, euler: [-0.03, -0.05, 0.06] },
          { t: 2.1, euler: [-0.05, -0.07, 0.09] },
          { t: 4.2, euler: [-0.03, -0.05, 0.06] },
        ],
        head: [
          { t: 0.0, euler: [-0.04, -0.06, 0.09] },
          { t: 2.1, euler: [-0.06, -0.09, 0.12] },
          { t: 4.2, euler: [-0.04, -0.06, 0.09] },
        ],
        leftUpperArm: [
          { t: 0.0, euler: [0.08, 0.05, -1.20] },
          { t: 4.2, euler: [0.08, 0.05, -1.20] },
        ],
        rightUpperArm: [
          { t: 0.0, euler: [0.46, -0.28, 0.96] },
          { t: 2.1, euler: [0.50, -0.30, 0.92] },
          { t: 4.2, euler: [0.46, -0.28, 0.96] },
        ],
        rightLowerArm: [
          { t: 0.0, euler: [0.18, -0.95, 1.32] },
          { t: 2.1, euler: [0.22, -0.98, 1.36] },
          { t: 4.2, euler: [0.18, -0.95, 1.32] },
        ],
        leftLowerArm: [
          { t: 0.0, euler: [0.00, 0.10, -0.24] },
          { t: 4.2, euler: [0.00, 0.10, -0.24] },
        ],
      },
    },
  },

  speaking_expressive: {
    id: 'speaking_expressive',
    name: 'Speaking Expressive',
    duration: 4.8,
    loop: true,
    tracks: {
      bones: {
        spine: [
          { t: 0.0, euler: [0.02, 0.03, 0.02] },
          { t: 1.6, euler: [0.04, -0.03, -0.015] },
          { t: 3.2, euler: [0.025, 0.04, 0.02] },
          { t: 4.8, euler: [0.02, 0.03, 0.02] },
        ],
        chest: [
          { t: 0.0, euler: [0.02, 0.02, 0.00] },
          { t: 2.4, euler: [0.04, -0.02, 0.015] },
          { t: 4.8, euler: [0.02, 0.02, 0.00] },
        ],
        head: [
          { t: 0.0, euler: [0.02, 0.04, 0.03] },
          { t: 1.2, euler: [0.06, -0.05, -0.04] },
          { t: 2.4, euler: [-0.01, 0.06, 0.04] },
          { t: 3.6, euler: [0.05, -0.03, -0.02] },
          { t: 4.8, euler: [0.02, 0.04, 0.03] },
        ],
        leftUpperArm: [
          { t: 0.0, euler: [0.24, 0.16, -1.04] },
          { t: 1.6, euler: [0.34, 0.24, -0.92] },
          { t: 3.2, euler: [0.18, 0.12, -1.10] },
          { t: 4.8, euler: [0.24, 0.16, -1.04] },
        ],
        rightUpperArm: [
          { t: 0.0, euler: [0.18, -0.12, 1.10] },
          { t: 1.6, euler: [0.28, -0.20, 0.96] },
          { t: 3.2, euler: [0.36, -0.26, 0.90] },
          { t: 4.8, euler: [0.18, -0.12, 1.10] },
        ],
        leftLowerArm: [
          { t: 0.0, euler: [0.05, 0.48, -0.62] },
          { t: 1.6, euler: [0.08, 0.58, -0.78] },
          { t: 3.2, euler: [0.03, 0.40, -0.50] },
          { t: 4.8, euler: [0.05, 0.48, -0.62] },
        ],
        rightLowerArm: [
          { t: 0.0, euler: [0.04, -0.42, 0.54] },
          { t: 1.6, euler: [0.06, -0.52, 0.68] },
          { t: 3.2, euler: [0.10, -0.60, 0.80] },
          { t: 4.8, euler: [0.04, -0.42, 0.54] },
        ],
      },
    },
  },

  friendly_wave: {
    id: 'friendly_wave',
    name: 'Friendly Wave',
    duration: 2.6,
    loop: false,
    tracks: {
      bones: {
        head: [
          { t: 0.0, euler: [0.00, 0.00, 0.00] },
          { t: 0.6, euler: [0.03, -0.05, -0.08] },
          { t: 2.0, euler: [0.03, -0.04, -0.06] },
          { t: 2.6, euler: [0.00, 0.00, 0.00] },
        ],
        rightUpperArm: [
          { t: 0.0, euler: [0.06, -0.04, 1.24] },
          { t: 0.45, euler: [0.15, -0.15, 0.25] },
          { t: 2.0, euler: [0.15, -0.15, 0.25] },
          { t: 2.6, euler: [0.06, -0.04, 1.24] },
        ],
        rightLowerArm: [
          { t: 0.0, euler: [0.00, -0.05, 0.20] },
          { t: 0.5, euler: [0.00, -0.25, 1.38] },
          { t: 0.9, euler: [0.00, -0.25, 1.08] },
          { t: 1.3, euler: [0.00, -0.25, 1.42] },
          { t: 1.7, euler: [0.00, -0.25, 1.08] },
          { t: 2.6, euler: [0.00, -0.05, 0.20] },
        ],
      },
    },
  },

  head_nod: {
    id: 'head_nod',
    name: 'Head Nod',
    duration: 1.2,
    loop: false,
    tracks: {
      bones: {
        head: [
          { t: 0.0, euler: [0.00, 0.00, 0.00] },
          { t: 0.28, euler: [0.14, 0.00, 0.02] },
          { t: 0.56, euler: [-0.01, 0.00, 0.01] },
          { t: 0.84, euler: [0.11, 0.00, 0.01] },
          { t: 1.2, euler: [0.00, 0.00, 0.00] },
        ],
      },
    },
  },

  confident_pose: {
    id: 'confident_pose',
    name: 'Confident Pose',
    duration: 3.4,
    loop: true,
    tracks: {
      bones: {
        spine: [
          { t: 0.0, euler: [-0.03, 0.04, 0.00] },
          { t: 1.7, euler: [-0.02, 0.06, 0.01] },
          { t: 3.4, euler: [-0.03, 0.04, 0.00] },
        ],
        head: [
          { t: 0.0, euler: [-0.02, -0.03, -0.03] },
          { t: 1.7, euler: [-0.01, -0.05, -0.04] },
          { t: 3.4, euler: [-0.02, -0.03, -0.03] },
        ],
        leftUpperArm: [
          { t: 0.0, euler: [0.08, 0.14, -1.06] },
          { t: 3.4, euler: [0.08, 0.14, -1.06] },
        ],
        rightUpperArm: [
          { t: 0.0, euler: [0.10, -0.16, 1.04] },
          { t: 3.4, euler: [0.10, -0.16, 1.04] },
        ],
        leftLowerArm: [
          { t: 0.0, euler: [0.00, 0.40, -0.82] },
          { t: 3.4, euler: [0.00, 0.40, -0.82] },
        ],
        rightLowerArm: [
          { t: 0.0, euler: [0.00, -0.40, 0.82] },
          { t: 3.4, euler: [0.00, -0.40, 0.82] },
        ],
      },
    },
  },

  lonely_dance: {
    id: 'lonely_dance',
    name: 'Lonely Dance',
    duration: 8.6,
    loop: true,
    tracks: {
      bones: {
        hips: [
          { t: 0.0, euler: [0, 0, -0.05] },
          { t: 2.15, euler: [0, 0, 0.05] },
          { t: 4.3, euler: [0, 0, -0.05] },
          { t: 6.45, euler: [0, 0, 0.05] },
          { t: 8.6, euler: [0, 0, -0.05] },
        ],
        spine: [
          { t: 0.0, euler: [0.02, -0.03, -0.08] },
          { t: 2.15, euler: [0.03, 0.03, 0.08] },
          { t: 4.3, euler: [0.02, -0.03, -0.08] },
          { t: 6.45, euler: [0.03, 0.03, 0.08] },
          { t: 8.6, euler: [0.02, -0.03, -0.08] },
        ],
        head: [
          { t: 0.0, euler: [0.04, -0.06, 0.09] },
          { t: 2.15, euler: [0.04, 0.06, -0.09] },
          { t: 4.3, euler: [0.04, -0.06, 0.09] },
          { t: 6.45, euler: [0.04, 0.06, -0.09] },
          { t: 8.6, euler: [0.04, -0.06, 0.09] },
        ],
        leftUpperArm: [
          { t: 0.0, euler: [0.12, 0.04, -0.42] },
          { t: 2.15, euler: [0.14, 0.06, -0.58] },
          { t: 4.3, euler: [0.12, 0.04, -0.42] },
          { t: 6.45, euler: [0.14, 0.06, -0.58] },
          { t: 8.6, euler: [0.12, 0.04, -0.42] },
        ],
        rightUpperArm: [
          { t: 0.0, euler: [0.14, -0.06, 0.58] },
          { t: 2.15, euler: [0.12, -0.04, 0.42] },
          { t: 4.3, euler: [0.14, -0.06, 0.58] },
          { t: 6.45, euler: [0.12, -0.04, 0.42] },
          { t: 8.6, euler: [0.14, -0.06, 0.58] },
        ],
        leftLowerArm: [
          { t: 0.0, euler: [0.14, 0.0, -0.82] },
          { t: 2.15, euler: [0.18, 0.0, -0.96] },
          { t: 4.3, euler: [0.14, 0.0, -0.82] },
          { t: 6.45, euler: [0.18, 0.0, -0.96] },
          { t: 8.6, euler: [0.14, 0.0, -0.82] },
        ],
        rightLowerArm: [
          { t: 0.0, euler: [0.18, 0.0, 0.96] },
          { t: 2.15, euler: [0.14, 0.0, 0.82] },
          { t: 4.3, euler: [0.18, 0.0, 0.96] },
          { t: 6.45, euler: [0.14, 0.0, 0.82] },
          { t: 8.6, euler: [0.18, 0.0, 0.96] },
        ],
      },
    },
  },
};

export class MotionClipRegistry {
  constructor() {
    this.clips = { ...BUILTIN_CLIPS };
  }

  registerClip(clipJson) {
    const clip = typeof clipJson === 'string' ? JSON.parse(clipJson) : clipJson;
    if (!clip || !clip.id || !clip.tracks) {
      throw new Error('Invalid MotionClip JSON: requires id and tracks');
    }
    this.clips[clip.id] = clip;
    return clip.id;
  }

  getClip(id) {
    return this.clips[id] || this.clips.idle_breathing;
  }

  listIds() {
    return Object.keys(this.clips);
  }
}

export class MotionSystem {
  constructor() {
    this.registry = new MotionClipRegistry();
    this.currentClipId = 'idle_breathing';
    this.previousClipId = null;
    this.clipTime = 0;
    this.prevClipTime = 0;
    this.blendWeight = 1;
    this.blendDuration = 0.42;
    this.manualClipLock = false;

    this.overlayClipId = null;
    this.overlayTime = 0;

    this.globalTime = 0;
    this.poseScratch = {};
  }

  setSessionState(sessionState) {
    if (this.manualClipLock) return;
    const map = {
      IDLE: 'idle_breathing',
      CONNECTED: 'idle_breathing',
      STOPPING: 'idle_breathing',
      ERROR: 'idle_breathing',
      CONNECTING: 'thinking_ponder',
      RECONNECTING: 'thinking_ponder',
      LISTENING: 'listening_attentive',
      USER_SPEAKING: 'listening_attentive',
      PROCESSING: 'thinking_ponder',
      YUE_SPEAKING: 'speaking_expressive',
    };
    const nextClip = map[sessionState] || 'idle_breathing';
    if (nextClip !== this.currentClipId) {
      this.transitionTo(nextClip, 0.38);
    }
  }

  playClip(clipId, lockManual = false) {
    const resolved = this.resolveClipId(clipId);
    const clip = this.registry.getClip(resolved);
    if (!clip.loop) {
      this.overlayClipId = clip.id;
      this.overlayTime = 0;
      return clip.name || clip.id;
    }
    this.manualClipLock = Boolean(lockManual);
    if (resolved !== this.currentClipId) {
      this.transitionTo(resolved, 0.35);
    }
    return clip.name || clip.id;
  }

  clearManualLock() {
    this.manualClipLock = false;
  }

  triggerGesture(gestureName) {
    const resolved = this.resolveClipId(gestureName);
    const clip = this.registry.getClip(resolved);
    if (!clip.loop) {
      this.overlayClipId = clip.id;
      this.overlayTime = 0;
    } else {
      this.transitionTo(clip.id, 0.32);
    }
  }

  resolveClipId(raw) {
    const s = String(raw || '').trim().toLowerCase();
    if (this.registry.clips[s]) return s;
    if (s.includes('listen') || s.includes('nod')) return s.includes('nod') ? 'head_nod' : 'listening_attentive';
    if (s.includes('think')) return 'thinking_ponder';
    if (s.includes('speak')) return 'speaking_expressive';
    if (s.includes('wave')) return 'friendly_wave';
    if (s.includes('confid')) return 'confident_pose';
    if (s.includes('dance')) return 'lonely_dance';
    return 'idle_breathing';
  }

  transitionTo(nextClipId, blendSec = 0.4) {
    if (!this.registry.clips[nextClipId]) return;
    this.previousClipId = this.currentClipId;
    this.prevClipTime = this.clipTime;
    this.currentClipId = nextClipId;
    this.clipTime = 0;
    this.blendWeight = 0;
    this.blendDuration = Math.max(0.1, blendSec);
  }

  sampleTrackEuler(keyframes, time, duration, loop) {
    if (!keyframes || keyframes.length === 0) return [0, 0, 0];
    if (keyframes.length === 1) return keyframes[0].euler;

    const t = loop && duration > 0 ? ((time % duration) + duration) % duration : Math.min(duration, Math.max(0, time));
    let k0 = keyframes[0];
    let k1 = keyframes[keyframes.length - 1];
    for (let i = 0; i < keyframes.length - 1; i++) {
      if (t >= keyframes[i].t && t <= keyframes[i + 1].t) {
        k0 = keyframes[i];
        k1 = keyframes[i + 1];
        break;
      }
    }
    const span = Math.max(0.0001, k1.t - k0.t);
    const alpha = smooth01((t - k0.t) / span);
    return [
      k0.euler[0] + (k1.euler[0] - k0.euler[0]) * alpha,
      k0.euler[1] + (k1.euler[1] - k0.euler[1]) * alpha,
      k0.euler[2] + (k1.euler[2] - k0.euler[2]) * alpha,
    ];
  }

  sampleClipPose(clip, time) {
    const out = {};
    const bones = clip?.tracks?.bones || {};
    for (const boneName of Object.keys(bones)) {
      out[boneName] = this.sampleTrackEuler(bones[boneName], time, clip.duration || 1, clip.loop !== false);
    }
    return out;
  }

  update(vrm, dt, mouthLevel, sessionState, enableFineBones = true) {
    if (!vrm?.humanoid) return;
    this.globalTime += dt;
    this.clipTime += dt;

    if (this.previousClipId && this.blendWeight < 1) {
      this.prevClipTime += dt;
      this.blendWeight = Math.min(1, this.blendWeight + dt / this.blendDuration);
      if (this.blendWeight >= 1) {
        this.previousClipId = null;
      }
    }

    const curClip = this.registry.getClip(this.currentClipId);
    const curPose = this.sampleClipPose(curClip, this.clipTime);
    const prevPose = this.previousClipId
      ? this.sampleClipPose(this.registry.getClip(this.previousClipId), this.prevClipTime)
      : null;

    const armSign = vrm.meta?.metaVersion === '0' ? -1 : 1;
    const boneNames = new Set([
      'hips', 'spine', 'chest', 'upperChest', 'neck', 'head',
      'leftShoulder', 'rightShoulder',
      'leftUpperArm', 'rightUpperArm', 'leftLowerArm', 'rightLowerArm',
      'leftHand', 'rightHand',
    ]);
    for (const k of Object.keys(curPose)) boneNames.add(k);
    if (prevPose) for (const k of Object.keys(prevPose)) boneNames.add(k);

    let overlayPose = null;
    let overlayAlpha = 0;
    if (this.overlayClipId) {
      const ovClip = this.registry.getClip(this.overlayClipId);
      this.overlayTime += dt;
      if (this.overlayTime >= (ovClip.duration || 1.2)) {
        this.overlayClipId = null;
      } else {
        overlayPose = this.sampleClipPose(ovClip, this.overlayTime);
        const fadeIn = smooth01(this.overlayTime / 0.22);
        const fadeOut = smooth01(((ovClip.duration || 1.2) - this.overlayTime) / 0.28);
        overlayAlpha = Math.min(fadeIn, fadeOut);
      }
    }

    // Subtle procedural micro-life breathing + speaking energy modulation
    const breath = Math.sin(this.globalTime * 1.75);
    const speakMod = sessionState === 'YUE_SPEAKING' ? Math.min(1, mouthLevel * 1.3) : 0;

    for (const boneName of boneNames) {
      if (!enableFineBones && (boneName === 'leftHand' || boneName === 'rightHand' || boneName === 'leftShoulder' || boneName === 'rightShoulder')) {
        continue;
      }
      const node = vrm.humanoid.getNormalizedBoneNode(boneName);
      if (!node) continue;

      const a = prevPose?.[boneName] || [0, 0, 0];
      const b = curPose[boneName] || [0, 0, 0];
      const w = prevPose ? smooth01(this.blendWeight) : 1;

      let rx = a[0] + (b[0] - a[0]) * w;
      let ry = a[1] + (b[1] - a[1]) * w;
      let rz = a[2] + (b[2] - a[2]) * w;

      if (overlayPose && overlayPose[boneName]) {
        const ov = overlayPose[boneName];
        rx = rx * (1 - overlayAlpha) + ov[0] * overlayAlpha;
        ry = ry * (1 - overlayAlpha) + ov[1] * overlayAlpha;
        rz = rz * (1 - overlayAlpha) + ov[2] * overlayAlpha;
      }

      // Add organic micro-life without exaggerating or snapping
      if (boneName === 'chest') {
        rx += breath * 0.012;
      } else if (boneName === 'head') {
        rx += speakMod * Math.sin(this.globalTime * 4.8) * 0.028;
        ry += Math.sin(this.globalTime * 0.65) * 0.015;
      } else if (boneName === 'leftUpperArm' || boneName === 'rightUpperArm' || boneName === 'leftLowerArm' || boneName === 'rightLowerArm') {
        rx *= armSign;
        ry *= armSign;
        rz *= armSign;
      }

      node.rotation.set(rx, ry, rz);
    }
  }
}
