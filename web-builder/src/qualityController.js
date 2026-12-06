export const TIER_ORDER = ['ULTRALOW', 'LOW', 'MEDIUM', 'HIGH'];

export const TIER_PROFILES = {
  ULTRALOW: {
    name: 'ULTRALOW',
    label: 'LOW',
    targetFps: 30,
    resolutionScale: 0.52,
    maxDpr: 1.0,
    enableOutlines: false,
    enableShadows: false,
    shadowMapSize: 0,
    enableNormalMaps: false,
    lighting: 'simple',
    toneMapping: 'none',
    springStepHz: 20,
    maxTextureCap: 512,
    mipmaps: false,
    precision: 'mediump',
    enableFineBones: false,
  },
  LOW: {
    name: 'LOW',
    label: 'LOW',
    targetFps: 30,
    resolutionScale: 0.62,
    maxDpr: 1.05,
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
    enableFineBones: false,
  },
  MEDIUM: {
    name: 'MEDIUM',
    label: 'BALANCED',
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
    enableFineBones: true,
  },
  HIGH: {
    name: 'HIGH',
    label: 'HIGH',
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
    enableFineBones: true,
  },
};

export function normalizeMode(name) {
  const key = String(name || 'AUTO').trim().toUpperCase();
  if (key === 'AUTO' || key === 'AUTOMATIC') return 'AUTOMATIC';
  if (key === 'BALANCED' || key === 'MEDIUM') return 'MEDIUM';
  if (key === 'HIGH' || key === 'LOW') return key;
  return 'AUTOMATIC';
}

export function normalizeDeviceTier(name) {
  const key = String(name || 'MEDIUM').trim().toUpperCase();
  if (key === 'HIGH' || key === 'MEDIUM' || key === 'LOW') return key;
  return 'MEDIUM';
}

export class AdaptiveQualityController {
  constructor(mode, deviceTier, lowMem, thermal) {
    this.selectedMode = normalizeMode(mode);
    this.deviceTier = normalizeDeviceTier(deviceTier);
    this.lowMemPressure = Boolean(lowMem);
    this.thermalSeverity = Math.max(0, Number(thermal) || 0);
    this.adaptationReason = 'Steady';

    this.activeTier = this.computeInitialTier(
      this.selectedMode,
      this.deviceTier,
      this.lowMemPressure,
      this.thermalSeverity
    );

    this.frameIntervalsMs = [];
    this.frameWorkMs = [];
    this.windowFrames = 0;
    this.windowStartTs = typeof performance !== 'undefined' ? performance.now() : Date.now();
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
    this.windowStartTs = typeof performance !== 'undefined' ? performance.now() : Date.now();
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
        this.downgradeCooldownUntil = (typeof performance !== 'undefined' ? performance.now() : Date.now()) + 9000;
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
