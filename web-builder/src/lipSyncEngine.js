const VISEMES = ['aa', 'ih', 'ou', 'ee', 'oh'];

/**
 * Real-time VRM viseme & jaw lip-sync engine synchronized strictly with Gemini Live
 * playback audio telemetry. Smoothly closes mouth to neutral when silent.
 */
export class LipSyncEngine {
  constructor() {
    this.target = { aa: 0, ih: 0, ou: 0, ee: 0, oh: 0, jaw: 0 };
    this.current = { aa: 0, ih: 0, ou: 0, ee: 0, oh: 0, jaw: 0 };
    this.speaking = false;
    this.loudest = 0.08;
    this.phase = 0;
  }

  setLipSyncData(data) {
    if (!data || typeof data !== 'object') return;
    const isSpeaking = Boolean(data.isSpeaking ?? data.speaking ?? (Number(data.rms || 0) > 0.02));
    this.speaking = isSpeaking;
    if (!isSpeaking) {
      this.clearTargets();
      return;
    }

    const rms = Math.max(0, Math.min(1, Number(data.rms) || 0));
    this.loudest = Math.max(0.10, this.loudest * 0.992, rms);
    const norm = Math.min(1, rms / this.loudest);

    const hasExplicitVisemes =
      data.aa !== undefined ||
      data.ih !== undefined ||
      data.ou !== undefined ||
      data.ee !== undefined ||
      data.oh !== undefined;

    if (hasExplicitVisemes) {
      this.target.aa = this.clamp((Number(data.aa) || 0) * (0.75 + 0.35 * norm));
      this.target.ih = this.clamp((Number(data.ih) || 0) * 0.85);
      this.target.ou = this.clamp((Number(data.ou) || 0) * 0.82);
      this.target.ee = this.clamp((Number(data.ee) || 0) * 0.80);
      this.target.oh = this.clamp((Number(data.oh) || 0) * 0.88);
      this.target.jaw = this.clamp(Number(data.jaw) || norm * 0.7);
    } else {
      this.setMouthLevel(rms);
    }
  }

  setMouthLevel(level) {
    const val = Math.max(0, Math.min(1, Number(level) || 0));
    this.speaking = val > 0.008;
    if (!this.speaking) {
      this.clearTargets();
      return;
    }
    this.loudest = Math.max(0.08, this.loudest * 0.994, val);
    const norm = Math.min(1, val / this.loudest);
    this.target.aa = norm * 0.92;
    this.target.ih = norm * 0.20;
    this.target.oh = norm * 0.24;
    this.target.ee = norm * 0.14;
    this.target.ou = norm * 0.12;
    this.target.jaw = norm * 0.72;
  }

  setSpeaking(isSpeaking) {
    this.speaking = Boolean(isSpeaking);
    if (!this.speaking) {
      this.clearTargets();
    }
  }

  clearTargets() {
    for (const k of VISEMES) this.target[k] = 0;
    this.target.jaw = 0;
  }

  clamp(v) {
    return Math.max(0, Math.min(1, v));
  }

  update(vrm, dt, availableExpressions = null) {
    if (!vrm) return 0;
    const attackRate = Math.min(1, dt * 24);
    const releaseRate = Math.min(1, dt * 13);

    if (this.speaking) {
      this.phase += dt * 10.5;
    } else {
      this.clearTargets();
    }

    for (const key of VISEMES) {
      const tgt = this.speaking ? this.target[key] : 0;
      const rate = tgt > this.current[key] ? attackRate : releaseRate;
      this.current[key] += (tgt - this.current[key]) * rate;
      if (this.current[key] < 0.004 && tgt === 0) this.current[key] = 0;
    }

    const jawTgt = this.speaking ? this.target.jaw : 0;
    const jawRate = jawTgt > this.current.jaw ? attackRate : releaseRate;
    this.current.jaw += (jawTgt - this.current.jaw) * jawRate;
    if (this.current.jaw < 0.004 && jawTgt === 0) this.current.jaw = 0;

    const em = vrm.expressionManager;
    if (em) {
      for (const key of VISEMES) {
        if (!availableExpressions || availableExpressions.has(key)) {
          try {
            em.setValue(key, this.current[key]);
          } catch {
            // Optional blendshape
          }
        }
      }
    }

    // Subtle jaw bone rotation if rig provides a jaw bone
    const jawBone = vrm.humanoid?.getNormalizedBoneNode('jaw');
    if (jawBone) {
      jawBone.rotation.x = this.current.jaw * 0.19;
    }

    return this.current.aa;
  }
}
