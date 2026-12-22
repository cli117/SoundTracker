#include "melody_synth.h"

#include "loudness_maximizer.h"
#include "wav_io.h"

#define TSF_IMPLEMENTATION
#include "third_party/tsf.h"

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <sstream>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

namespace soundtracker {

namespace {

constexpr float kTwoPi = 6.28318530717958647692f;
constexpr float kPi = 3.14159265358979323846f;
constexpr int kGrandPianoPreset = 0;
constexpr int kPianoUndampedTrebleMidi = 89; // F6..C8 acoustic grand piano undamped treble register
constexpr float kDedicatedPianoVelCurveExponent = 0.14f;
constexpr float kDedicatedPianoGainOffsetDb = 4.2f;
constexpr int kCelestaPreset = 8;
constexpr int kFingeredBassPreset = 33;
constexpr int kStringsEnsemblePreset = 48;
constexpr int kChoirAahsPreset = 52;

enum class ExpressiveMode {
    NONE = 0,
    STRINGS = 1,
    CHOIR = 2
};

constexpr int kSynthFlagCrispRelease     = 1 << 0; // Staccato / Staccatissimo / Marcato
constexpr int kSynthFlagPortatoRelease   = 1 << 1; // Portato / Phrase-end singing release
constexpr int kSynthFlagLegatoOverlap    = 1 << 2; // Slur interior smooth overlap
constexpr int kSynthFlagFortepianoDuck   = 1 << 3; // `fp` strong attack -> soft sustain
constexpr int kSynthFlagContiguousNext   = 1 << 4; // Immediately followed by next note on same slot with no rest
constexpr int kSynthFlagStringsCrossfade = 1 << 5; // Internal: strings contiguous bow-change crossfade
constexpr int kSynthFlagNoVibrato        = 1 << 6; // Internal: short note (<290ms) suppresses delayed vibrato
constexpr int kSynthFlagShortBow         = 1 << 7; // Internal: <250ms short note agile bowing
constexpr int kSynthFlagMediumBow        = 1 << 8; // Internal: 250ms..440ms singing bowing
constexpr int kSynthFlagCrispBowStart    = 1 << 9; // Internal: staccato/marcato/fp/accent keeps crisp bow transient
constexpr int kSynthFlagLegatoEntry      = 1 << 10; // Internal: seamless entry from prior note via equal-power sine attack
constexpr int kSynthFlagTightOnset       = 1 << 11; // Internal: live keyboard / beat-0 / seek-catchup brisk soft bow
constexpr int kSynthFlagSuppressVelCrisp = 1 << 12; // Public: voice-volume boost lifts gain without forcing crisp attack
constexpr float kMinSynthVelocity        = 0.01f;
constexpr float kMaxSynthVelocity        = 1.80f;

inline ExpressiveMode resolveExpressiveMode(int bank, int preset) {
    if (bank == 0 && preset == kStringsEnsemblePreset) return ExpressiveMode::STRINGS;
    if (bank == 0 && preset == kChoirAahsPreset) return ExpressiveMode::CHOIR;
    return ExpressiveMode::NONE;
}

inline ExpressiveMode resolveExpressiveMode(const InstrumentFxProfile& prof) {
    return resolveExpressiveMode(prof.bank, prof.presetNumber);
}

inline bool isExpressiveSustaining(const InstrumentFxProfile& prof) {
    return resolveExpressiveMode(prof) != ExpressiveMode::NONE;
}

inline bool isFingeredBassProfile(const InstrumentFxProfile& prof) {
    return prof.presetNumber == kFingeredBassPreset;
}

inline bool isCelestaProfile(const InstrumentFxProfile& prof) {
    return prof.presetNumber == kCelestaPreset;
}

inline bool isGrandPianoProfile(const InstrumentFxProfile& prof) {
    return prof.bank == 0 && prof.presetNumber == kGrandPianoPreset;
}

inline float resolvePianoSustainReleaseSec(int midiNote, float baseSustainSec) {
    const float clamped = std::clamp(baseSustainSec, 0.020f, 15.0f);
    // tsf.h decays to -80.1 dB over `release` seconds (-20 dB audible tail ~= 0.25 * release).
    // Map musical pedal durations (>= 0.40s, default 0.85s) into true damper-pedal release time
    // clearly richer than pedal-off natural damping (~1.28s), while honoring explicit short trims.
    const float baseRelease = (clamped < 0.40f)
        ? clamped
        : std::clamp(std::max(1.65f, clamped * 2.50f), 1.65f, 15.0f);
    if (midiNote >= kPianoUndampedTrebleMidi) {
        return std::max(5.0f, baseRelease);
    }
    // Acoustic grand piano strings sustain longer in the bass and decay faster in the upper register
    const float regOffset = std::clamp((60.0f - static_cast<float>(midiNote)) / 36.0f, -0.75f, 1.0f);
    const float mult = 1.0f + (regOffset >= 0.0f ? regOffset * 0.36f : regOffset * 0.24f);
    return std::clamp(baseRelease * mult, 0.14f, 15.0f);
}

inline float resolveExpressiveReleaseSec(ExpressiveMode mode, bool sustainOn, float sustainDurationSec) {
    if (!sustainOn) {
        // tsf.h decays to -80.1 dB over `release` seconds (-20 dB audible tail ~= 0.25 * release).
        return (mode == ExpressiveMode::CHOIR) ? 1.38f : 1.45f; // ~345ms choir / ~365ms strings audible tail
    }
    const float clamped = std::clamp(sustainDurationSec, 0.020f, 15.0f);
    if (clamped < 0.60f) {
        return clamped;
    }
    return std::min(clamped + 0.55f, clamped * 1.65f);
}

inline bool isVoiceReleasable(const struct tsf_voice* v) {
    if (!v || v->playingPreset == -1 || v->ampenv.segment >= TSF_SEGMENT_RELEASE) {
        return false;
    }
    // Only treat DECAY-to-zero as "already released" for sustaining presets (e.g. Strings/Flute/Sax
    // whose SF2 region has `sustain > 0.01f` and `applySmoothVoiceRelease` rewrote sustain=0 during
    // attack/delay). Struck/plucked presets (Piano, Celesta, Harp, Guitar, Bass, EP, Music Box,
    // Marimba) naturally have `region->ampenv.sustain <= 0.0001f` from sample 0 and MUST remain
    // releasable on note-off, rests, and staccato!
    if (v->ampenv.segment == TSF_SEGMENT_DECAY &&
        v->ampenv.parameters.sustain <= 0.0001f &&
        v->region && v->region->ampenv.sustain > 0.01f) {
        return false;
    }
    return true;
}

std::mutex gSfMutex;
tsf* gBaseSoundFont = nullptr;
tsf* gPianoSoundFont = nullptr;

struct MappedPianoStorage {
    void* mapBase = MAP_FAILED;
    size_t mapLen = 0;
    AAsset* fallbackAsset = nullptr;
};
MappedPianoStorage gPianoMappedStorage;
std::string gPianoLoadStatus = "NOT_LOADED";

// Neutralizes SF2 `Fast Strings` (Preset 48) hardcoded bright modEnv filter sweep and LFO vibrato,
// establishing a clean 1.0 sustain plateau controlled smoothly in dB by StringsVoiceModTracker.
// Also compensates `Finger Bass` (Preset 33) for TinySoundFont's ignored SF2 `imod` modulators,
// restoring key-tracked warm body cutoff and velocity-reactive finger-pluck filter articulation.
void prepareLoadedSoundFontPresets(tsf* sf) {
    if (!sf || !sf->presets) return;
    for (int p = 0; p < sf->presetNum; ++p) {
        const ExpressiveMode presetMode = resolveExpressiveMode(sf->presets[p].bank, sf->presets[p].preset);
        if (presetMode != ExpressiveMode::NONE && sf->presets[p].regions) {
            const int openFc = (presetMode == ExpressiveMode::STRINGS) ? 9950 : 13500;
            for (int r = 0; r < sf->presets[p].regionNum; ++r) {
                struct tsf_region& reg = sf->presets[p].regions[r];
                reg.modEnvToFilterFc = 0;
                reg.modLfoToFilterFc = 0;
                reg.modLfoToPitch = 0;
                reg.vibLfoToPitch = 0;
                reg.modLfoToVolume = 0;
                reg.initialFilterFc = openFc;
                reg.initialFilterQ = 0;
                reg.ampenv.hold = 0.0f;
                reg.ampenv.decay = 0.0f;
                reg.ampenv.sustain = 1.0f;
            }
        } else if (sf->presets[p].preset == kFingeredBassPreset && sf->presets[p].regions) {
            for (int r = 0; r < sf->presets[p].regionNum; ++r) {
                struct tsf_region& reg = sf->presets[p].regions[r];
                // Preserve `0 Ramp` harmonic layer above key 92; apply electric bass string zone filter curve to 0..92.
                if (reg.hikey <= 92) {
                    float zoneKey = 50.0f;
                    int envCents = 6000;
                    if (reg.hikey <= 30) {
                        zoneKey = 28.0f;
                        envCents = 7800;
                    } else if (reg.hikey <= 35) {
                        zoneKey = 33.0f;
                        envCents = 7000;
                    } else if (reg.hikey <= 40) {
                        zoneKey = 38.0f;
                        envCents = 6800;
                    }
                    const int baseFc = std::clamp(
                        static_cast<int>(std::lround(7121.0f + 4000.0f * ((zoneKey - 64.0f) / 64.0f))),
                        5250,
                        6600
                    );
                    reg.initialFilterFc = baseFc;
                    reg.modEnvToFilterFc = envCents;
                    reg.initialFilterQ = 0;
                    // Fold short 32ms hold into decay so modenv begins in TSF_SEGMENT_DECAY and preserves per-voice velocity scaling.
                    if (reg.modenv.hold > 0.0f) {
                        reg.modenv.decay += reg.modenv.hold;
                        reg.modenv.hold = 0.0f;
                    }
                    reg.modenv.delay = 0.0f;
                    reg.modenv.attack = 0.0f;
                    reg.modenv.sustain = 0.0f;
                }
            }
        } else if (sf->presets[p].preset == kCelestaPreset && sf->presets[p].regions) {
            // Calibrate GeneralUser GS Celeste (Preset 8) to authentic concert celesta acoustics:
            // real steel bars decay naturally in ~2.0..3.4s while held (instead of 5..8.8s pure-sine loop),
            // and felt dampers cleanly stop the bar in ~0.26..0.38s on key release / rests when sustain is OFF
            // (instead of 2.2..3.5s ringing bleed into empty beats). Sustain pedal ON still uses `sustainDurationSec`.
            for (int r = 0; r < sf->presets[p].regionNum; ++r) {
                struct tsf_region& reg = sf->presets[p].regions[r];
                reg.ampenv.decay = std::clamp(reg.ampenv.decay * 0.38f, 1.85f, 3.35f);
                reg.ampenv.release = std::clamp(reg.ampenv.release * 0.11f, 0.25f, 0.38f);
            }
        }
    }
}

// Helper to initialize 4 MIDI channels on a tsf instance so Dual Keyboards + Score Playback
// never reallocate channel arrays on the audio thread:
//   ch 0 = Live Keyboard Slot 0,  ch 1 = Sequencer Slot 0
//   ch 2 = Live Keyboard Slot 1,  ch 3 = Sequencer Slot 1
void applySlotToChannels(
    tsf* instance,
    int slot,
    const InstrumentFxProfile& prof,
    bool isDedicatedPiano = false
) {
    if (!instance) return;
    // Grand Piano is exclusively served by the dedicated lossless piano bank; never map it onto
    // the base 11-instrument bank (which no longer contains Preset 0).
    if (!isDedicatedPiano && isGrandPianoProfile(prof)) return;
    const int baseCh = (slot == 1) ? 2 : 0;
    int presetIdx = isDedicatedPiano
        ? tsf_get_presetindex(instance, 0, 0)
        : tsf_get_presetindex(instance, prof.bank, prof.presetNumber);
    if (presetIdx < 0) {
        presetIdx = tsf_get_presetindex(instance, 0, prof.presetNumber);
    }
    if (presetIdx < 0 && tsf_get_presetcount(instance) > 0) {
        presetIdx = 0;
    }
    const float effectiveGainDb = prof.gainDb + (isDedicatedPiano ? kDedicatedPianoGainOffsetDb : 0.0f);
    const float linGain = std::pow(10.0f, std::clamp(effectiveGainDb, -24.0f, 24.0f) / 20.0f);
    for (int ch = baseCh; ch <= baseCh + 1; ++ch) {
        if (presetIdx >= 0) {
            tsf_channel_set_presetindex(instance, ch, presetIdx);
        }
        tsf_channel_set_pan(instance, ch, 0.5f);
        tsf_channel_set_volume(instance, ch, linGain);
        tsf_channel_set_pitchrange(instance, ch, 2.0f);
        tsf_channel_set_pitchwheel(instance, ch, 8192);
        tsf_channel_set_tuning(instance, ch, 0.0f);
        // Never use SF2 raw MIDI CC64 sustain (`tsf_channel_set_sustain`), because looped
        // wind/string/EP presets have SF2 `sustain > 0` and would hold indefinitely ("forever").
        // Instead we perform natural exponential damper-pedal release over `sustainDurationSec`.
        tsf_channel_set_sustain(instance, ch, 0);
    }
}

class StringsVoiceModTracker {
public:
    void resetAll() {
        slots_.clear();
    }

    void resetChannel(int channel) {
        for (auto& s : slots_) {
            if (s.active && s.channel == channel) {
                s.active = false;
            }
        }
    }

    void onStringsNoteVoicesSpawned(
        tsf* f,
        unsigned int playIndex,
        int channel,
        int key,
        float rawVelocity,
        int flags,
        float startCutoffHz,
        float peakCutoffHz,
        float attackSec,
        float initialCurveDb,
        float glideFromSemitones = 0.0f,
        ExpressiveMode mode = ExpressiveMode::STRINGS
    ) {
        if (!f || !f->voices || f->voiceNum <= 0) return;
        if (static_cast<int>(slots_.size()) < f->voiceNum) {
            slots_.resize(static_cast<size_t>(f->voiceNum));
        }

        const float reg = std::clamp(static_cast<float>(key - 40) / 36.0f, 0.0f, 1.0f);
        const float velT = std::clamp((rawVelocity - 0.15f) / 0.85f, 0.0f, 1.0f);
        const bool isCrispBow = (flags & kSynthFlagCrispBowStart) != 0;
        const bool isLegatoBow = !isCrispBow && ((flags & (kSynthFlagLegatoEntry | kSynthFlagLegatoOverlap)) != 0);
        const bool isTightOnset = !isCrispBow && ((flags & kSynthFlagTightOnset) != 0);
        const bool allowVibrato =
            (flags & kSynthFlagNoVibrato) == 0 &&
            (flags & kSynthFlagCrispRelease) == 0;
        float channelBaseShift = 0.0f;
        if (f->channels && channel >= 0 && channel < f->channels->channelNum) {
            const int pw = tsf_channel_get_pitchwheel(f, channel);
            const float pr = tsf_channel_get_pitchrange(f, channel);
            const float tuning = tsf_channel_get_tuning(f, channel);
            channelBaseShift = (pw == 8192) ? tuning : (((pw / 16383.0f) * pr * 2.0f) - pr + tuning);
        }

        // Per-note hash (shared across stereo ensemble layers) so both layers oscillate coherently
        // at the exact same vibrato rate and never drift 180 degrees out of phase.
        const unsigned int noteH =
            (static_cast<unsigned int>(key) * 2654435761u) ^
            (static_cast<unsigned int>(playIndex) * 2246822519u);
        const float noteHash01 = static_cast<float>(noteH & 0xFFu) / 255.0f;
        const float notePhase0 = (static_cast<float>((noteH >> 8) & 0xFFu) / 255.0f) * 1.20f;
        float sharedVibRateHz = std::clamp(5.08f + 0.30f * reg + 0.20f * noteHash01, 5.05f, 5.58f);
        float sharedMaxDepth = std::clamp((0.215f + 0.050f * reg) * (0.92f + 0.14f * velT), 0.205f, 0.270f);
        float vibDelaySec = 0.155f;
        float vibRampSec = 0.205f;
        float vibAmDb = 0.85f;
        float vibFilterDepth = 0.085f;
        float glideDurTight = 0.075f;
        float glideDurLegato = 0.092f;
        float wanderPitchSemis = 0.0f;
        float wanderAmpDb = 0.0f;
        float releaseMinFcHz = 1180.0f;
        float catchSecTight = 0.036f;
        float catchSecFresh = 0.042f;
        float filterRiseMinSec = 0.300f;
        if (mode == ExpressiveMode::CHOIR) {
            sharedVibRateHz = std::clamp(4.85f + 0.20f * reg + 0.26f * noteHash01, 4.80f, 5.32f);
            sharedMaxDepth = std::clamp((0.105f + 0.030f * reg) * (0.90f + 0.14f * velT), 0.095f, 0.145f);
            vibDelaySec = 0.240f;
            vibRampSec = 0.340f;
            vibAmDb = 0.42f;
            vibFilterDepth = 0.045f;
            glideDurTight = 0.088f;
            glideDurLegato = 0.108f;
            wanderPitchSemis = 0.016f;
            wanderAmpDb = 0.16f;
            releaseMinFcHz = 980.0f;
            catchSecTight = 0.034f;
            catchSecFresh = 0.040f;
            filterRiseMinSec = 0.240f;
        }

        int layerIdx = 0;
        for (int i = 0; i < f->voiceNum; ++i) {
            struct tsf_voice* v = &f->voices[i];
            if (v->playingPreset == -1 ||
                v->playIndex != playIndex ||
                v->playingChannel != channel ||
                v->playingKey != key) {
                continue;
            }

            const unsigned int h = noteH ^ (static_cast<unsigned int>(layerIdx) * 1597334677u);
            const float hashDetune01 = static_cast<float>((h >> 8) & 0xFFu) / 255.0f;
            const float baseLayerDetune = (mode == ExpressiveMode::CHOIR)
                ? ((layerIdx % 2 == 1) ? 0.020f : -0.020f)
                : ((layerIdx % 2 == 1) ? 0.019f : -0.018f);
            const float detuneJitter = (hashDetune01 - 0.5f) * 0.008f;

            VoiceModSlot& s = slots_[static_cast<size_t>(i)];
            s.active = true;
            s.playIndex = playIndex;
            s.channel = channel;
            s.key = key;
            s.allowVibrato = allowVibrato;
            s.isCrispBow = isCrispBow;
            s.isLegatoBow = isLegatoBow;
            s.isTightOnset = isTightOnset;
            s.velT = velT;
            s.elapsedSec = 0.0f;
            s.vibAgeSec = 0.0f;
            s.attackSec = std::max(0.015f, attackSec);
            s.initialCurveDb = initialCurveDb;
            s.appliedCurveDb = initialCurveDb;
            s.appliedVibDb = 0.0f;
            s.releaseFrozen = false;
            s.startCutoffHz = startCutoffHz;
            s.peakCutoffHz = peakCutoffHz;
            s.currentCutoffHz = startCutoffHz;
            s.releaseCutoffCaptured = false;
            s.releaseStartCutoffHz = startCutoffHz;
            s.glideStartSemitones = isCrispBow ? 0.0f : glideFromSemitones;
            s.detuneSemitones = baseLayerDetune + detuneJitter;
            s.vibPhase = notePhase0 + ((mode == ExpressiveMode::CHOIR)
                ? (static_cast<float>(layerIdx) * 0.55f)
                : ((layerIdx % 2 == 1) ? 0.16f : 0.0f));
            s.vibRateHz = sharedVibRateHz;
            s.maxDepthSemitones = sharedMaxDepth;
            s.vibDelaySec = vibDelaySec;
            s.vibRampSec = vibRampSec;
            s.vibAmDb = vibAmDb;
            s.vibFilterDepth = vibFilterDepth;
            s.glideDurTight = glideDurTight;
            s.glideDurLegato = glideDurLegato;
            s.wanderPitchSemis = wanderPitchSemis;
            s.wanderAmpDb = wanderAmpDb;
            s.wanderPhase1 = (static_cast<float>(h & 0x3FFu) / 1023.0f) * kTwoPi;
            s.wanderPhase2 = (static_cast<float>((h >> 10) & 0x3FFu) / 1023.0f) * kTwoPi;
            s.releaseMinFcHz = releaseMinFcHz;
            s.catchSecTight = catchSecTight;
            s.catchSecFresh = catchSecFresh;
            s.filterRiseMinSec = filterRiseMinSec;

            tsf_voice_calcpitchratio(
                v,
                channelBaseShift + s.detuneSemitones + s.glideStartSemitones,
                f->outSampleRate
            );
            ++layerIdx;
        }
    }

    void markReleaseFrozen(tsf* f, const struct tsf_voice* v) {
        if (!f || !f->voices || !v) return;
        const ptrdiff_t idx = v - f->voices;
        if (idx < 0 || idx >= static_cast<ptrdiff_t>(slots_.size())) return;
        VoiceModSlot& s = slots_[static_cast<size_t>(idx)];
        if (s.active && s.playIndex == v->playIndex && s.channel == v->playingChannel && s.key == v->playingKey) {
            s.releaseFrozen = true;
            if (!s.releaseCutoffCaptured) {
                s.releaseCutoffCaptured = true;
                s.releaseStartCutoffHz = s.currentCutoffHz;
            }
        }
    }

    void processSubChunk(tsf* f, int stepSamples) {
        if (!f || !f->voices || f->voiceNum <= 0 || stepSamples <= 0) return;
        if (static_cast<int>(slots_.size()) < f->voiceNum) {
            slots_.resize(static_cast<size_t>(f->voiceNum));
        }

        const float sr = std::max(8000.0f, f->outSampleRate);
        const float dt = static_cast<float>(stepSamples) / sr;
        constexpr float kFreshMinLin = 0.0199526f;  // 10^(-34 / 20)
        constexpr float kLegatoMinLin = 0.0398107f; // 10^(-28 / 20)
        constexpr float kCrispMinLin = 0.3981072f;  // 10^(-8 / 20)

        for (int i = 0; i < f->voiceNum; ++i) {
            VoiceModSlot& s = slots_[static_cast<size_t>(i)];
            if (!s.active) continue;

            struct tsf_voice* v = &f->voices[i];
            if (v->playingPreset == -1 ||
                v->playIndex != s.playIndex ||
                v->playingChannel != s.channel ||
                v->playingKey != s.key) {
                s.active = false;
                continue;
            }

            if (v->ampenv.segment == TSF_SEGMENT_DELAY) {
                // Waiting on chord-humanize delay: keep initial gain & filter warm and detune steady.
                continue;
            }

            const bool isReleasing =
                (v->ampenv.segment >= TSF_SEGMENT_RELEASE) ||
                (v->ampenv.segment == TSF_SEGMENT_DECAY && v->ampenv.parameters.sustain <= 0.0001f);

            // 1. Decoupled two-stage bow envelope (on-beat velvet cushion + leisurely swell) / equal-power legato
            if (isReleasing) {
                s.releaseFrozen = true;
                if (!s.releaseCutoffCaptured) {
                    s.releaseCutoffCaptured = true;
                    s.releaseStartCutoffHz = s.currentCutoffHz;
                }
            } else if (!s.releaseFrozen) {
                s.elapsedSec += dt;
                const float u = std::clamp(s.elapsedSec / s.attackSec, 0.0f, 1.0f);
                float targetDb = 0.0f;
                if (s.isCrispBow) {
                    const float linG = kCrispMinLin + (1.0f - kCrispMinLin) * std::sin(0.5f * kPi * u);
                    targetDb = 20.0f * std::log10(linG);
                } else if (s.isLegatoBow) {
                    const float uFoot = std::clamp(s.elapsedSec / 0.026f, 0.0f, 1.0f);
                    const float foot = uFoot * uFoot * (3.0f - 2.0f * uFoot);
                    const float linG = std::max(kLegatoMinLin, foot * std::sin(0.5f * kPi * u));
                    targetDb = 20.0f * std::log10(linG);
                } else {
                    // Stage 1: Smoothstep catch (~36..42ms) onto dark -8 dB velvet cushion -> locks beat P-center cleanly.
                    // Stage 2: Leisurely S-curve swell (~225..265ms) of remaining +8 dB -> lush non-harsh bloom after beat.
                    const float catchSec = s.isTightOnset ? s.catchSecTight : s.catchSecFresh;
                    const float cushionAmp = 0.36f + 0.04f * s.velT;
                    const float uCatch = std::clamp(s.elapsedSec / catchSec, 0.0f, 1.0f);
                    const float sCatch = uCatch * uCatch * (3.0f - 2.0f * uCatch);
                    const float sSwell = u * u * (3.0f - 2.0f * u);
                    const float linG = kFreshMinLin +
                                       cushionAmp * sCatch +
                                       (1.0f - kFreshMinLin - cushionAmp) * sSwell;
                    targetDb = 20.0f * std::log10(linG);
                }
                v->noteGainDB += (targetDb - s.appliedCurveDb);
                s.appliedCurveDb = targetDb;
            }

            // 2. Ensemble detune + continuous sustain & tail vibrato (Pitch FM + Bow AM) + finger micro-portamento
            s.vibAgeSec += dt;

            float vibEnv = 0.0f;
            float vibLfo = 0.0f;
            float vibShift = 0.0f;
            float targetVibDb = 0.0f;
            if (s.allowVibrato && s.vibAgeSec > s.vibDelaySec) {
                const float rampU = std::clamp((s.vibAgeSec - s.vibDelaySec) / s.vibRampSec, 0.0f, 1.0f);
                vibEnv = 0.5f * (1.0f - std::cos(kPi * rampU));
                if (isReleasing) {
                    // Keep 78%..100% singing vibrato through the entire soft release / sustain tail!
                    const float envLvl = std::clamp(v->ampenv.level, 0.0f, 1.0f);
                    vibEnv *= (0.78f + 0.22f * std::sqrt(envLvl));
                }
                s.vibPhase += kTwoPi * s.vibRateHz * dt;
                if (s.vibPhase >= kTwoPi) s.vibPhase -= kTwoPi;
                vibLfo = std::sin(s.vibPhase);
                vibShift = vibLfo * (s.maxDepthSemitones * vibEnv);
                targetVibDb = s.vibAmDb * vibEnv * vibLfo;
            }
            float wanderShift = 0.0f;
            if (s.wanderPitchSemis > 0.0f || s.wanderAmpDb > 0.0f) {
                const float wEnv = std::clamp(s.vibAgeSec / 0.14f, 0.0f, 1.0f);
                const float w1 = std::sin(kTwoPi * 1.13f * s.vibAgeSec + s.wanderPhase1);
                const float w2 = std::sin(kTwoPi * 1.87f * s.vibAgeSec + s.wanderPhase2);
                wanderShift = wEnv * s.wanderPitchSemis * (0.62f * w1 + 0.38f * w2);
                targetVibDb += wEnv * s.wanderAmpDb * (0.65f * w2 + 0.35f * w1);
            }
            if (std::fabs(targetVibDb - s.appliedVibDb) > 1e-5f) {
                v->noteGainDB += (targetVibDb - s.appliedVibDb);
                s.appliedVibDb = targetVibDb;
            }

            float glideShift = 0.0f;
            if (std::fabs(s.glideStartSemitones) > 0.001f) {
                const float glideDurSec = s.isTightOnset ? s.glideDurTight : s.glideDurLegato;
                if (s.vibAgeSec < glideDurSec) {
                    const float ug = std::clamp(s.vibAgeSec / glideDurSec, 0.0f, 1.0f);
                    glideShift = s.glideStartSemitones * (0.5f * (1.0f + std::cos(kPi * ug)));
                }
            }

            float channelBaseShift = 0.0f;
            if (f->channels && v->playingChannel >= 0 && v->playingChannel < f->channels->channelNum) {
                const int pw = tsf_channel_get_pitchwheel(f, v->playingChannel);
                const float pr = tsf_channel_get_pitchrange(f, v->playingChannel);
                const float tuning = tsf_channel_get_tuning(f, v->playingChannel);
                channelBaseShift = (pw == 8192) ? tuning : (((pw / 16383.0f) * pr * 2.0f) - pr + tuning);
            }
            tsf_voice_calcpitchratio(v, channelBaseShift + s.detuneSemitones + wanderShift + glideShift + vibShift, sr);

            // 3. Dark lagged S-curve warmth lowpass filter + vibrato resonance shimmer (sustain & release)
            float fc = s.currentCutoffHz;
            if (isReleasing) {
                const float relScale = 0.45f + 0.55f * std::sqrt(std::clamp(v->ampenv.level, 0.0f, 1.0f));
                fc = std::max(s.releaseMinFcHz, s.releaseStartCutoffHz * relScale);
            } else {
                const float filterRiseSec = s.isCrispBow
                    ? 0.048f
                    : std::max(s.filterRiseMinSec, s.attackSec * 1.28f);
                const float uFilt = std::clamp(s.elapsedSec / filterRiseSec, 0.0f, 1.0f);
                const float smFilt = uFilt * uFilt * (3.0f - 2.0f * uFilt);
                fc = s.startCutoffHz + (s.peakCutoffHz - s.startCutoffHz) * smFilt;
            }
            s.currentCutoffHz = fc;
            const float modulatedFc = (vibEnv > 0.001f)
                ? (fc * (1.0f + s.vibFilterDepth * vibLfo * vibEnv))
                : fc;
            tsf_voice_lowpass_setup(&v->lowpass, std::clamp(modulatedFc / sr, 0.02f, 0.485f));
        }
    }

private:
    struct VoiceModSlot {
        bool active = false;
        unsigned int playIndex = 0;
        int channel = -1;
        int key = -1;
        bool allowVibrato = true;
        bool isCrispBow = false;
        bool isLegatoBow = false;
        bool isTightOnset = false;
        float velT = 0.5f;
        float elapsedSec = 0.0f;
        float vibAgeSec = 0.0f;
        float attackSec = 0.24f;
        float initialCurveDb = -34.0f;
        float appliedCurveDb = -34.0f;
        float appliedVibDb = 0.0f;
        bool releaseFrozen = false;
        float startCutoffHz = 1400.0f;
        float peakCutoffHz = 3200.0f;
        float currentCutoffHz = 1400.0f;
        bool releaseCutoffCaptured = false;
        float releaseStartCutoffHz = 2600.0f;
        float glideStartSemitones = 0.0f;
        float detuneSemitones = 0.0f;
        float vibPhase = 0.0f;
        float vibRateHz = 5.2f;
        float maxDepthSemitones = 0.23f;
        float vibDelaySec = 0.155f;
        float vibRampSec = 0.205f;
        float vibAmDb = 0.85f;
        float vibFilterDepth = 0.085f;
        float glideDurTight = 0.075f;
        float glideDurLegato = 0.092f;
        float wanderPitchSemis = 0.0f;
        float wanderAmpDb = 0.0f;
        float wanderPhase1 = 0.0f;
        float wanderPhase2 = 0.0f;
        float releaseMinFcHz = 1180.0f;
        float catchSecTight = 0.036f;
        float catchSecFresh = 0.042f;
        float filterRiseMinSec = 0.300f;
    };

    std::vector<VoiceModSlot> slots_;
};

void applySmoothVoiceRelease(
    tsf* f,
    struct tsf_voice* v,
    float releaseSec,
    bool isStrings,
    StringsVoiceModTracker* modTracker = nullptr,
    bool quickDamp = false
) {
    (void)quickDamp;
    if (!f || !v) return;
    const float clampedRel = std::clamp(releaseSec, 0.020f, 15.0f);
    const int repeats = (f->maxVoiceNum ? 2 : 1);

    for (int r = 0; r < repeats; ++r) {
        if (v->ampenv.segment == TSF_SEGMENT_DELAY) {
            if (isStrings) {
                v->ampenv.parameters.delay = 0.0f;
                v->ampenv.parameters.attack = 0.015f;
                v->ampenv.parameters.hold = 0.0f;
                v->ampenv.parameters.sustain = 0.0f;
                v->ampenv.parameters.decay = clampedRel;
                v->ampenv.parameters.release = 0.045f;
                if (r == 0) {
                    tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_NONE, f->outSampleRate);
                }
            } else {
                v->ampenv.parameters.hold = 0.0f;
                v->ampenv.parameters.sustain = 0.0f;
                v->ampenv.parameters.decay = clampedRel;
                v->ampenv.parameters.release = 0.025f;
            }
        } else if (v->ampenv.segment < TSF_SEGMENT_HOLD) {
            if (isStrings && v->ampenv.level >= 0.35f) {
                v->ampenv.parameters.release = clampedRel;
                v->modenv.parameters.release = std::max(v->modenv.parameters.release, clampedRel);
                tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
                tsf_voice_envelope_nextsegment(&v->modenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
                if (v->region && v->region->loop_mode == TSF_LOOPMODE_SUSTAIN) {
                    v->loopEnd = v->loopStart;
                }
            } else {
                v->ampenv.parameters.hold = 0.0f;
                v->ampenv.parameters.sustain = 0.0f;
                v->ampenv.parameters.decay = clampedRel;
                v->ampenv.parameters.release = 0.045f;
                if (isStrings && r == 0) {
                    const int maxRem = std::max(1, static_cast<int>(0.020f * f->outSampleRate));
                    if (v->ampenv.samplesUntilNextSegment > maxRem) {
                        v->ampenv.samplesUntilNextSegment = maxRem;
                        v->ampenv.slope = (1.0f - v->ampenv.level) / static_cast<float>(maxRem);
                    }
                }
            }
        } else {
            v->ampenv.parameters.release = clampedRel;
            v->modenv.parameters.release = std::max(v->modenv.parameters.release, clampedRel);
            tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
            tsf_voice_envelope_nextsegment(&v->modenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
            if (v->region && v->region->loop_mode == TSF_LOOPMODE_SUSTAIN) {
                v->loopEnd = v->loopStart;
            }
        }
    }

    if (isStrings && modTracker) {
        modTracker->markReleaseFrozen(f, v);
    }
}

// Releases matching active voice(s) on `(channel, key)` either normally (`!sustainOn`)
// or with a smooth exponential damper-pedal decay lasting `sustainDurationSec` seconds (`sustainOn`),
// ensuring ALL instruments (both plucked/struck and looped wind/string/EP) decay naturally to silence.
// For Warm Strings (`isStrings == true`), even `!sustainOn` uses a soft release (`stringsSoftReleaseSec`)
// instead of an abrupt hard cut.
void releaseChannelKeyWithCustomSustain(
    tsf* f,
    int channel,
    int key,
    bool sustainOn,
    float sustainDurationSec,
    bool isStrings = false,
    float stringsSoftReleaseSec = 1.45f,
    StringsVoiceModTracker* modTracker = nullptr,
    bool quickDamp = false,
    ExpressiveMode expressiveMode = ExpressiveMode::STRINGS
) {
    if (!f || !f->voices) return;
    struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
    struct tsf_voice *vMatchFirst = nullptr, *vMatchLast = nullptr;
    for (; v != vEnd; ++v) {
        if (!isVoiceReleasable(v) || v->playingChannel != channel || v->playingKey != key) {
            continue;
        }
        if (!vMatchFirst || v->playIndex < vMatchFirst->playIndex) {
            vMatchFirst = vMatchLast = v;
        } else if (v->playIndex == vMatchFirst->playIndex) {
            vMatchLast = v;
        }
    }
    if (!vMatchFirst) return;

    const float clampedSustainSec = isStrings
        ? resolveExpressiveReleaseSec(expressiveMode, true, sustainDurationSec)
        : std::clamp(sustainDurationSec, 0.020f, 15.0f);
    for (v = vMatchFirst; v <= vMatchLast; ++v) {
        if (v != vMatchFirst && v != vMatchLast &&
            (v->playIndex != vMatchFirst->playIndex || !isVoiceReleasable(v) ||
             v->playingChannel != channel || v->playingKey != key)) {
            continue;
        }
        if (!sustainOn && !isStrings) {
            tsf_voice_end(f, v);
        } else {
            applySmoothVoiceRelease(
                f,
                v,
                sustainOn ? clampedSustainSec : stringsSoftReleaseSec,
                isStrings,
                modTracker,
                quickDamp
            );
        }
    }
}

// Releases exact voice(s) belonging to a specific `playIndex` so overlapping crossfades on the same
// pitch never prematurely cut a newly triggered note.
void releaseChannelPlayIndex(
    tsf* f,
    int channel,
    int key,
    unsigned int playIndex,
    bool sustainOn,
    float sustainDurationSec,
    bool isStrings,
    float stringsSoftReleaseSec = 1.45f,
    StringsVoiceModTracker* modTracker = nullptr,
    bool quickDamp = false
) {
    if (!f || !f->voices) return;
    const float clampedSustainSec = std::clamp(sustainDurationSec, 0.020f, 15.0f);
    struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
    for (; v != vEnd; ++v) {
        if (!isVoiceReleasable(v) ||
            v->playingChannel != channel ||
            v->playingKey != key ||
            v->playIndex != playIndex) {
            continue;
        }
        if (!sustainOn && !isStrings) {
            tsf_voice_end(f, v);
        } else {
            applySmoothVoiceRelease(
                f,
                v,
                sustainOn ? clampedSustainSec : stringsSoftReleaseSec,
                isStrings,
                modTracker,
                quickDamp
            );
        }
    }
}

// Reclaims any voices whose sustain-to-zero decay has reached silence (< -80 dB),
// and optionally dampens long sustain tails when the user switches sustain pedal OFF.
void sweepSilentVoices(tsf* f) {
    if (!f || !f->voices) return;
    struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
    for (; v != vEnd; ++v) {
        if (v->playingPreset != -1 &&
            v->ampenv.segment == TSF_SEGMENT_SUSTAIN &&
            v->ampenv.level <= 0.00012f &&
            v->ampenv.parameters.sustain <= 0.00012f) {
            tsf_voice_kill(v);
        }
    }
}

void dampSustainingVoicesOnChannel(
    tsf* f,
    int channel,
    bool isStrings = false,
    StringsVoiceModTracker* modTracker = nullptr,
    bool isDedicatedPiano = false
) {
    if (!f || !f->voices) return;
    const float targetRel = isStrings ? 1.15f : (isDedicatedPiano ? 0.26f : 0.16f);
    const int fastSamples = std::max(64, static_cast<int>(targetRel * f->outSampleRate));
    struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
    for (; v != vEnd; ++v) {
        if (v->playingPreset == -1 || v->playingChannel != channel) continue;
        if (isDedicatedPiano && v->playingKey >= kPianoUndampedTrebleMidi) continue;
        if (v->ampenv.segment == TSF_SEGMENT_RELEASE && v->ampenv.samplesUntilNextSegment > fastSamples) {
            v->ampenv.parameters.release = targetRel;
            tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
            if (v->region && v->region->loop_mode == TSF_LOOPMODE_SUSTAIN) {
                v->loopEnd = v->loopStart;
            }
            if (isStrings && modTracker) {
                modTracker->markReleaseFrozen(f, v);
            }
        }
    }
}

void dampChannelVoicesQuick(
    tsf* f,
    int channel,
    float releaseSec = 0.22f,
    StringsVoiceModTracker* modTracker = nullptr
) {
    if (!f || !f->voices) return;
    const float clamped = std::clamp(releaseSec, 0.020f, 1.50f);
    const int fastSamples = std::max(64, static_cast<int>(clamped * f->outSampleRate));
    struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
    for (; v != vEnd; ++v) {
        if (v->playingPreset == -1 || v->playingChannel != channel) continue;
        if (v->ampenv.segment == TSF_SEGMENT_RELEASE) {
            if (v->ampenv.samplesUntilNextSegment > fastSamples) {
                v->ampenv.parameters.release = clamped;
                tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
            }
            if (modTracker) modTracker->markReleaseFrozen(f, v);
        } else if (v->ampenv.segment == TSF_SEGMENT_DECAY && v->ampenv.parameters.sustain <= 0.0001f) {
            if (v->ampenv.samplesUntilNextSegment > fastSamples) {
                v->ampenv.parameters.release = clamped;
                tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
            }
            if (modTracker) modTracker->markReleaseFrozen(f, v);
        } else {
            applySmoothVoiceRelease(f, v, clamped, /*isStrings=*/true, modTracker, /*quickDamp=*/true);
        }
    }
}

void enforceStringsChannelPolyphonyCap(
    tsf* f,
    int channel,
    StringsVoiceModTracker* modTracker = nullptr,
    ExpressiveMode mode = ExpressiveMode::STRINGS
) {
    if (!f || !f->voices) return;
    const int kMaxStringsActiveVoices = (mode == ExpressiveMode::CHOIR) ? 44 : 24;
    const int kMaxStringsReleasingVoices = (mode == ExpressiveMode::CHOIR) ? 22 : 12;
    const float fastTailSec = 0.085f;
    const int fastTailSamples = std::max(64, static_cast<int>(fastTailSec * f->outSampleRate));

    for (int iter = 0; iter < 16; ++iter) {
        int activeCount = 0;
        int releasingCount = 0;
        struct tsf_voice* oldestSlowRelease = nullptr;
        struct tsf_voice* oldestReleasing = nullptr;
        struct tsf_voice* oldestActive = nullptr;

        struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
        for (; v != vEnd; ++v) {
            if (v->playingPreset == -1 || v->playingChannel != channel) continue;
            ++activeCount;
            const bool isRel = (v->ampenv.segment >= TSF_SEGMENT_RELEASE) ||
                               (v->ampenv.segment == TSF_SEGMENT_DECAY && v->ampenv.parameters.sustain <= 0.0001f);
            if (isRel) {
                ++releasingCount;
                if (!oldestReleasing || v->playIndex < oldestReleasing->playIndex) {
                    oldestReleasing = v;
                }
                if (v->ampenv.samplesUntilNextSegment > fastTailSamples &&
                    (!oldestSlowRelease || v->playIndex < oldestSlowRelease->playIndex)) {
                    oldestSlowRelease = v;
                }
            } else {
                if (!oldestActive || v->playIndex < oldestActive->playIndex) {
                    oldestActive = v;
                }
            }
        }

        if (releasingCount > kMaxStringsReleasingVoices && oldestSlowRelease) {
            if (modTracker) modTracker->markReleaseFrozen(f, oldestSlowRelease);
            oldestSlowRelease->ampenv.parameters.release = fastTailSec;
            if (oldestSlowRelease->ampenv.segment == TSF_SEGMENT_DECAY) {
                oldestSlowRelease->ampenv.parameters.decay = fastTailSec;
                oldestSlowRelease->ampenv.samplesUntilNextSegment = std::min(
                    oldestSlowRelease->ampenv.samplesUntilNextSegment, fastTailSamples);
            } else {
                tsf_voice_envelope_nextsegment(&oldestSlowRelease->ampenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
            }
            continue;
        }
        if (activeCount > kMaxStringsActiveVoices) {
            if (oldestSlowRelease) {
                if (modTracker) modTracker->markReleaseFrozen(f, oldestSlowRelease);
                oldestSlowRelease->ampenv.parameters.release = fastTailSec;
                tsf_voice_envelope_nextsegment(&oldestSlowRelease->ampenv, TSF_SEGMENT_SUSTAIN, f->outSampleRate);
            } else if (oldestActive) {
                applySmoothVoiceRelease(f, oldestActive, 0.065f, true, modTracker, true);
            } else if (oldestReleasing && activeCount > kMaxStringsActiveVoices + 4) {
                tsf_voice_kill(oldestReleasing);
            } else {
                break;
            }
            continue;
        }
        break;
    }
}

struct ScheduledSeqNote {
    int64_t startFrame = 0;
    int64_t nominalStartFrame = 0;
    int64_t durationFrames = 0;
    int midiNote = 60;
    float velocity = 0.85f;
    int slot = 0;
    int flags = 0;
    float glideFromSemitones = 0.0f;
};

std::vector<ScheduledSeqNote> buildShapedSynthSequence(
    const std::vector<SynthNoteSpec>& rawNotes,
    const InstrumentFxProfile& slot0Prof,
    const InstrumentFxProfile& slot1Prof,
    int sampleRate
) {
    if (rawNotes.empty()) return {};
    const int sr = std::max(8000, sampleRate);
    std::vector<ScheduledSeqNote> slotBuckets[2];
    for (const auto& n : rawNotes) {
        const int s = (n.slot == 1) ? 1 : 0;
        const int64_t startF = std::max<int64_t>(0, n.startFrame);
        slotBuckets[s].push_back(ScheduledSeqNote{
            startF,
            startF,
            std::max<int64_t>(256, n.durationFrames),
            n.midiNote,
            n.velocity,
            n.slot,
            n.flags,
            0.0f
        });
    }

    const int64_t minVibDurFrames = std::llround(0.210 * sr);
    const int64_t shortBowFrames = std::llround(0.250 * sr);
    const int64_t mediumBowFrames = std::llround(0.440 * sr);
    const int64_t kClusterWindowFrames = std::max<int64_t>(1, std::llround(0.0025 * sr));
    const int64_t bridgeOverlapFrames = std::llround(0.008 * sr);
    const int64_t maxContigGapFrames = std::llround(0.036 * sr);
    const int64_t minContigNegGapFrames = std::llround(0.050 * sr);
    const int64_t maxAnnotatedGapFrames = std::llround(0.180 * sr);
    const int64_t freshPreRollFrames = std::llround(0.028 * sr);
    const int64_t legatoPreRollFrames = std::llround(0.032 * sr);
    const int64_t minFullPreRollFrames = std::llround(0.014 * sr);

    std::vector<ScheduledSeqNote> shaped;
    shaped.reserve(rawNotes.size());

    for (int s = 0; s < 2; ++s) {
        auto& notes = slotBuckets[s];
        if (notes.empty()) continue;

        const InstrumentFxProfile& prof = (s == 1) ? slot1Prof : slot0Prof;
        const ExpressiveMode exprMode = resolveExpressiveMode(prof);
        if (exprMode == ExpressiveMode::NONE) {
            std::sort(notes.begin(), notes.end(), [](const ScheduledSeqNote& a, const ScheduledSeqNote& b) {
                if (a.startFrame != b.startFrame) return a.startFrame < b.startFrame;
                return a.midiNote < b.midiNote;
            });

            // Gentle pianist humanization for Grand Piano: subtle 3..6.5ms chord micro-roll,
            // soft inner-voice balance so melody sings on top, and gentle weak-subdivision breath
            // so repeated accompaniment figures feel warm and relaxed rather than mechanically hammered.
            if (isGrandPianoProfile(prof)) {
                size_t ci = 0;
                const int64_t shortAccompFrames = std::llround(0.55 * sr);
                for (size_t i = 0; i < notes.size();) {
                    const int64_t cStart = notes[i].nominalStartFrame;
                    size_t j = i + 1;
                    while (j < notes.size() && (notes[j].nominalStartFrame - cStart) <= kClusterWindowFrames) {
                        ++j;
                    }
                    const size_t count = j - i;
                    const float rollSpanMs = (count == 2) ? 3.2f : ((count == 3) ? 4.8f : 6.4f);

                    // Subtle musical phrasing breath on repetitive short accompaniment patterns
                    bool allShortSoft = true;
                    for (size_t k = 0; k < count; ++k) {
                        const auto& ev = notes[i + k];
                        if (ev.durationFrames > shortAccompFrames ||
                            (ev.flags & (kSynthFlagCrispRelease | kSynthFlagFortepianoDuck)) != 0 ||
                            ev.velocity > 0.92f) {
                            allShortSoft = false;
                            break;
                        }
                    }
                    const float breathScale = allShortSoft ? ((ci % 2 == 1) ? 0.915f : 0.965f) : 1.0f;

                    for (size_t k = 0; k < count; ++k) {
                        ScheduledSeqNote& ev = notes[i + k];
                        float velScale = breathScale;
                        // In a simultaneous chord, soften lower/inner accompaniment voices slightly
                        // so the upper melody sings cleanly without stacked hammer harshness.
                        if (count >= 2 && k + 1 < count && (ev.flags & kSynthFlagSuppressVelCrisp) == 0) {
                            velScale *= 0.90f;
                        }
                        ev.velocity = std::clamp(ev.velocity * velScale, kMinSynthVelocity, kMaxSynthVelocity);

                        if (count >= 2 && k > 0 && (ev.flags & kSynthFlagCrispRelease) == 0) {
                            const float offsetMs = rollSpanMs * (static_cast<float>(k) / static_cast<float>(count - 1));
                            const int64_t offFrames = std::llround((static_cast<double>(offsetMs) / 1000.0) * sr);
                            const int64_t origEnd = ev.startFrame + std::max<int64_t>(256, ev.durationFrames);
                            ev.startFrame = ev.nominalStartFrame + offFrames;
                            ev.durationFrames = std::max<int64_t>(256, origEnd - ev.startFrame);
                        }
                    }
                    i = j;
                    ++ci;
                }
            }

            shaped.insert(shaped.end(), notes.begin(), notes.end());
            continue;
        }

        std::sort(notes.begin(), notes.end(), [](const ScheduledSeqNote& a, const ScheduledSeqNote& b) {
            if (a.nominalStartFrame != b.nominalStartFrame) return a.nominalStartFrame < b.nominalStartFrame;
            return a.midiNote < b.midiNote;
        });

        // Tag bow length and crisp attack classes BEFORE duration crossfade adjustment.
        for (auto& ev : notes) {
            if (ev.durationFrames < minVibDurFrames) {
                ev.flags |= kSynthFlagNoVibrato;
            }
            if (ev.durationFrames < shortBowFrames) {
                ev.flags |= kSynthFlagShortBow;
            } else if (ev.durationFrames < mediumBowFrames) {
                ev.flags |= kSynthFlagMediumBow;
            }
            const bool velTriggeredCrisp = (ev.flags & kSynthFlagSuppressVelCrisp) == 0 && ev.velocity > 1.01f;
            if ((ev.flags & (kSynthFlagCrispRelease | kSynthFlagFortepianoDuck)) != 0 || velTriggeredCrisp) {
                ev.flags |= kSynthFlagCrispBowStart;
            }
        }

        struct Cluster {
            size_t begin = 0;
            size_t end = 0;
            int64_t nominalStart = 0;
            int64_t minDur = 0;
        };
        std::vector<Cluster> clusters;
        for (size_t i = 0; i < notes.size();) {
            const int64_t cStart = notes[i].nominalStartFrame;
            int64_t minDur = std::max<int64_t>(256, notes[i].durationFrames);
            size_t j = i + 1;
            while (j < notes.size() && (notes[j].nominalStartFrame - cStart) <= kClusterWindowFrames) {
                minDur = std::min(minDur, std::max<int64_t>(256, notes[j].durationFrames));
                ++j;
            }
            clusters.push_back(Cluster{i, j, cStart, minDur});
            i = j;
        }

        // 1. Gentle +8ms crossfade bridge & finger micro-portamento on contiguous melodic transitions:
        // Outgoing note steps warmly behind the incoming pre-rolled note without an abrupt early chop.
        for (size_t c = 0; c + 1 < clusters.size(); ++c) {
            const Cluster& curC = clusters[c];
            for (size_t idx = curC.begin; idx < curC.end; ++idx) {
                ScheduledSeqNote& ev = notes[idx];
                if ((ev.flags & kSynthFlagCrispRelease) != 0) continue;

                const int64_t evDur = std::max<int64_t>(256, ev.durationFrames);
                const int64_t evEnd = ev.nominalStartFrame + evDur;
                const bool hasAnnotatedContig = (ev.flags & kSynthFlagContiguousNext) != 0;
                const int64_t searchLimit = hasAnnotatedContig ? maxAnnotatedGapFrames : maxContigGapFrames;

                int64_t bestAbsGap = searchLimit + 1;
                size_t bestM = clusters.size();
                for (size_t m = c + 1; m < clusters.size(); ++m) {
                    const int64_t gap = clusters[m].nominalStart - evEnd;
                    if (gap > searchLimit) break;

                    const bool isAnnotatedMatch = hasAnnotatedContig && std::abs(gap) <= maxAnnotatedGapFrames;
                    const bool isFrameMatch = gap >= -minContigNegGapFrames && gap <= maxContigGapFrames;
                    if (isAnnotatedMatch || isFrameMatch) {
                        const int64_t absGap = std::abs(gap);
                        if (absGap < bestAbsGap) {
                            bestAbsGap = absGap;
                            bestM = m;
                        }
                    }
                }
                if (bestM >= clusters.size()) continue;

                const Cluster& nextC = clusters[bestM];
                const int64_t nextStart = nextC.nominalStart;
                const int64_t holdBridge = std::min<int64_t>(bridgeOverlapFrames, nextC.minDur / 6);

                ev.flags |= kSynthFlagStringsCrossfade;
                ev.flags &= ~kSynthFlagPortatoRelease;
                const int64_t targetEnd = std::max(ev.nominalStartFrame + 256, nextStart + holdBridge);
                ev.durationFrames = std::max<int64_t>(256, targetEnd - ev.startFrame);

                for (size_t nIdx = nextC.begin; nIdx < nextC.end; ++nIdx) {
                    if ((notes[nIdx].flags & (kSynthFlagCrispRelease | kSynthFlagCrispBowStart)) == 0) {
                        notes[nIdx].flags |= kSynthFlagLegatoEntry;
                    }
                }
                if ((curC.end - curC.begin) == 1 && (nextC.end - nextC.begin) == 1) {
                    ScheduledSeqNote& nextEv = notes[nextC.begin];
                    const int diff = nextEv.midiNote - ev.midiNote;
                    if ((nextEv.flags & (kSynthFlagCrispRelease | kSynthFlagCrispBowStart)) == 0 &&
                        nextEv.durationFrames >= std::llround(0.180 * sr) &&
                        std::abs(diff) >= 1 && std::abs(diff) <= 9) {
                        const float mag = (exprMode == ExpressiveMode::CHOIR)
                            ? std::clamp(0.18f + 0.025f * static_cast<float>(std::abs(diff)), 0.20f, 0.38f)
                            : std::clamp(0.26f + 0.035f * static_cast<float>(std::abs(diff)), 0.28f, 0.48f);
                        nextEv.glideFromSemitones = (diff > 0) ? -mag : mag;
                    }
                }
            }
        }

        // 2. Pre-attack bow anticipation (-32ms fresh / -36ms legato) + tight chord humanize stagger (3.5..11ms)
        for (size_t ci = 0; ci < clusters.size(); ++ci) {
            const Cluster& c = clusters[ci];
            const size_t count = c.end - c.begin;
            if (count >= 2) {
                std::sort(
                    notes.begin() + static_cast<ptrdiff_t>(c.begin),
                    notes.begin() + static_cast<ptrdiff_t>(c.end),
                    [](const ScheduledSeqNote& a, const ScheduledSeqNote& b) {
                        return a.midiNote < b.midiNote;
                    }
                );
            }

            bool hasLegato = false;
            bool allCrisp = true;
            for (size_t k = 0; k < count; ++k) {
                const int fl = notes[c.begin + k].flags;
                if ((fl & kSynthFlagCrispBowStart) == 0) {
                    allCrisp = false;
                    if ((fl & kSynthFlagLegatoEntry) != 0) hasLegato = true;
                }
            }

            const int64_t desiredPreRoll = allCrisp ? 0 : (hasLegato ? legatoPreRollFrames : freshPreRollFrames);
            int64_t maxAllowedPreRoll = c.nominalStart;
            if (ci > 0) {
                maxAllowedPreRoll = std::min(
                    maxAllowedPreRoll,
                    std::max<int64_t>(0, (c.nominalStart - clusters[ci - 1].nominalStart) / 2)
                );
            }
            const int64_t clusterPreRoll = std::min(desiredPreRoll, maxAllowedPreRoll);

            const float spanMs = (count == 2) ? 5.5f : ((count == 3) ? 8.0f : 10.5f);
            for (size_t k = 0; k < count; ++k) {
                ScheduledSeqNote& ev = notes[c.begin + k];
                if (count >= 3 && k > 0 && k + 1 < count) {
                    ev.velocity = std::clamp(ev.velocity * 0.92f, kMinSynthVelocity, kMaxSynthVelocity);
                }

                int64_t chordOffsetFrames = 0;
                if (count >= 2 && k > 0) {
                    const float baseMs = spanMs * (static_cast<float>(k) / static_cast<float>(count - 1));
                    const unsigned int h =
                        static_cast<unsigned int>(c.nominalStart & 0xFFFF) ^
                        (static_cast<unsigned int>(ev.midiNote) * 2654435761u);
                    const float jitterMs = ((static_cast<float>(h & 0xFFu) / 255.0f) - 0.5f) * 0.8f;
                    const float offsetMs = std::clamp(baseMs + jitterMs, 3.5f, 11.0f);
                    chordOffsetFrames = std::llround((static_cast<double>(offsetMs) / 1000.0) * sr);
                }

                const int64_t scheduledOff = ev.startFrame + std::max<int64_t>(256, ev.durationFrames);
                const bool isCrispNote = (ev.flags & kSynthFlagCrispBowStart) != 0;
                const int64_t notePreRoll = isCrispNote ? 0 : clusterPreRoll;
                if (!isCrispNote && notePreRoll < minFullPreRollFrames) {
                    ev.flags |= kSynthFlagTightOnset;
                }

                const int64_t newStart = std::max<int64_t>(0, ev.nominalStartFrame - notePreRoll + chordOffsetFrames);
                ev.startFrame = newStart;
                ev.durationFrames = std::max<int64_t>(256, scheduledOff - newStart);
            }
        }

        shaped.insert(shaped.end(), notes.begin(), notes.end());
    }

    std::sort(shaped.begin(), shaped.end(), [](const ScheduledSeqNote& a, const ScheduledSeqNote& b) {
        if (a.startFrame != b.startFrame) return a.startFrame < b.startFrame;
        if (a.slot != b.slot) return a.slot < b.slot;
        return a.midiNote < b.midiNote;
    });
    return shaped;
}

void configureTsfInstance(
    tsf* instance,
    int sampleRate,
    const InstrumentFxProfile& slot0Prof,
    const InstrumentFxProfile& slot1Prof,
    bool isDedicatedPiano = false
) {
    if (!instance) return;
    tsf_set_max_voices(instance, isDedicatedPiano ? 192 : 128);
    tsf_set_output(instance, TSF_STEREO_INTERLEAVED, sampleRate, 0.0f);
    applySlotToChannels(instance, 0, slot0Prof, isDedicatedPiano);
    applySlotToChannels(instance, 1, slot1Prof, isDedicatedPiano);
}

// Concert Hall Stereo Tone Shaping & Early Reflections exclusively for the Salamander C5 Grand Piano.
// Gently rounds close-mic hammer hardness (2.5 kHz) and low-mid boxiness (330 Hz), adds silky upper
// concert air (5.8 kHz), and wraps dry close-mic samples in warm wooden hall early reflections.
class PianoAcousticsStage {
public:
    explicit PianoAcousticsStage(int sampleRate) : sampleRate_(std::max(8000, sampleRate)) {
        const double sr = static_cast<double>(sampleRate_);
        tapL_[0] = std::max(8, static_cast<int>(std::llround(0.0079 * sr)));
        tapL_[1] = std::max(16, static_cast<int>(std::llround(0.0151 * sr)));
        tapL_[2] = std::max(24, static_cast<int>(std::llround(0.0233 * sr)));
        tapL_[3] = std::max(32, static_cast<int>(std::llround(0.0337 * sr)));
        tapR_[0] = std::max(10, static_cast<int>(std::llround(0.0107 * sr)));
        tapR_[1] = std::max(18, static_cast<int>(std::llround(0.0187 * sr)));
        tapR_[2] = std::max(28, static_cast<int>(std::llround(0.0277 * sr)));
        tapR_[3] = std::max(36, static_cast<int>(std::llround(0.0379 * sr)));
        maxLen_ = std::max(tapL_[3], tapR_[3]) + 16;
        bufL_.assign(static_cast<size_t>(maxLen_), 0.0f);
        bufR_.assign(static_cast<size_t>(maxLen_), 0.0f);
        writeIdx_ = 0;

        // Warm ~4.8 kHz air-absorption low-pass & ~115 Hz low-cut on early reflections
        const float dt = 1.0f / static_cast<float>(sampleRate_);
        const float rcLp = 1.0f / (kTwoPi * 4800.0f);
        lpAlpha_ = dt / (rcLp + dt);
        const float rcHp = 1.0f / (kTwoPi * 115.0f);
        hpAlpha_ = rcHp / (rcHp + dt);

        // 3-band concert piano tone shaping:
        // 1) Ease 330 Hz close-mic boxiness (-1.8 dB)
        // 2) Soften 2.5 kHz woody hammer knock (-2.6 dB) for velvety lyric touch
        // 3) Add silky 5.8 kHz air harmonic sheen (+2.8 dB) for crystal openness
        eqBox_.setPeaking(sr, 330.0, 0.85, -1.8);
        eqHammer_.setPeaking(sr, 2500.0, 0.70, -2.6);
        eqAir_.setHighShelf(sr, 5800.0, 0.75, +2.8);
    }

    void reset() {
        std::fill(bufL_.begin(), bufL_.end(), 0.0f);
        std::fill(bufR_.begin(), bufR_.end(), 0.0f);
        writeIdx_ = 0;
        lpL_ = lpR_ = 0.0f;
        hpInL_ = hpOutL_ = hpInR_ = hpOutR_ = 0.0f;
        eqBox_.reset();
        eqHammer_.reset();
        eqAir_.reset();
    }

    void processInPlace(float* interleavedLR, int numFrames, float reverbSend) {
        const float erMix = std::clamp(reverbSend * 1.15f, 0.0f, 0.44f);
        // Phase-aligned AB soundstage sits wide and natural (~90% width) with solid mono compatibility.
        constexpr float kStereoWidth = 0.90f;
        constexpr float kGain[4] = {0.145f, -0.105f, 0.078f, -0.056f};
        for (int i = 0; i < numFrames; ++i) {
            const float rawL = interleavedLR[i * 2];
            const float rawR = interleavedLR[i * 2 + 1];
            const float mid = 0.5f * (rawL + rawR);
            const float side = 0.5f * (rawL - rawR) * kStereoWidth;
            float inL = mid + side;
            float inR = mid - side;

            // Gentle velvety concert tone shaping
            eqBox_.process(inL, inR);
            eqHammer_.process(inL, inR);
            eqAir_.process(inL, inR);

            if (erMix <= 0.001f) {
                interleavedLR[i * 2] = inL;
                interleavedLR[i * 2 + 1] = inR;
                continue;
            }

            const float feedL = hpAlpha_ * (hpOutL_ + inL - hpInL_);
            hpInL_ = inL;
            hpOutL_ = feedL;
            const float feedR = hpAlpha_ * (hpOutR_ + inR - hpInR_);
            hpInR_ = inR;
            hpOutR_ = feedR;

            bufL_[writeIdx_] = feedL;
            bufR_[writeIdx_] = feedR;

            float erL = 0.0f;
            float erR = 0.0f;
            for (int t = 0; t < 4; ++t) {
                const int idxLL = (writeIdx_ - tapL_[t] + maxLen_) % maxLen_;
                const int idxRR = (writeIdx_ - tapR_[t] + maxLen_) % maxLen_;
                erL += (bufL_[idxLL] * 0.62f + bufR_[idxRR] * 0.38f) * kGain[t];
                erR += (bufR_[idxRR] * 0.62f + bufL_[idxLL] * 0.38f) * kGain[t];
            }

            lpL_ += lpAlpha_ * (erL - lpL_);
            lpR_ += lpAlpha_ * (erR - lpR_);
            if (std::fabs(lpL_) < 1e-18f) lpL_ = 0.0f;
            if (std::fabs(lpR_) < 1e-18f) lpR_ = 0.0f;

            interleavedLR[i * 2]     = inL + lpL_ * erMix;
            interleavedLR[i * 2 + 1] = inR + lpR_ * erMix;

            if (++writeIdx_ >= maxLen_) writeIdx_ = 0;
        }
    }

private:
    struct StereoBiquad {
        double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
        double z1L = 0.0, z2L = 0.0, z1R = 0.0, z2R = 0.0;

        void reset() { z1L = z2L = z1R = z2R = 0.0; }

        void setPeaking(double sr, double freqHz, double q, double gainDb) {
            const double A = std::pow(10.0, gainDb / 40.0);
            const double w0 = 2.0 * static_cast<double>(kPi) * std::clamp(freqHz / sr, 0.001, 0.45);
            const double alpha = std::sin(w0) / (2.0 * std::max(0.1, q));
            const double c = std::cos(w0);
            const double a0 = 1.0 + alpha / A;
            b0 = (1.0 + alpha * A) / a0;
            b1 = (-2.0 * c) / a0;
            b2 = (1.0 - alpha * A) / a0;
            a1 = (-2.0 * c) / a0;
            a2 = (1.0 - alpha / A) / a0;
        }

        void setHighShelf(double sr, double freqHz, double slope, double gainDb) {
            const double A = std::pow(10.0, gainDb / 40.0);
            const double w0 = 2.0 * static_cast<double>(kPi) * std::clamp(freqHz / sr, 0.001, 0.45);
            const double c = std::cos(w0);
            const double s = std::sin(w0);
            const double alpha = (s / 2.0) * std::sqrt((A + 1.0 / A) * (1.0 / std::max(0.2, slope) - 1.0) + 2.0);
            const double twoSqrtAAlpha = 2.0 * std::sqrt(A) * alpha;
            const double a0 = (A + 1.0) - (A - 1.0) * c + twoSqrtAAlpha;
            b0 = (A * ((A + 1.0) + (A - 1.0) * c + twoSqrtAAlpha)) / a0;
            b1 = (-2.0 * A * ((A - 1.0) + (A + 1.0) * c)) / a0;
            b2 = (A * ((A + 1.0) + (A - 1.0) * c - twoSqrtAAlpha)) / a0;
            a1 = (2.0 * ((A - 1.0) - (A + 1.0) * c)) / a0;
            a2 = ((A + 1.0) - (A - 1.0) * c - twoSqrtAAlpha) / a0;
        }

        inline void process(float& L, float& R) {
            const double xL = static_cast<double>(L);
            const double yL = b0 * xL + z1L;
            z1L = b1 * xL - a1 * yL + z2L;
            z2L = b2 * xL - a2 * yL;
            if (std::fabs(z1L) < 1e-24) z1L = 0.0;
            if (std::fabs(z2L) < 1e-24) z2L = 0.0;
            L = static_cast<float>(yL);

            const double xR = static_cast<double>(R);
            const double yR = b0 * xR + z1R;
            z1R = b1 * xR - a1 * yR + z2R;
            z2R = b2 * xR - a2 * yR;
            if (std::fabs(z1R) < 1e-24) z1R = 0.0;
            if (std::fabs(z2R) < 1e-24) z2R = 0.0;
            R = static_cast<float>(yR);
        }
    };

    int sampleRate_;
    int tapL_[4] = {348, 666, 1028, 1486};
    int tapR_[4] = {472, 825, 1222, 1671};
    int maxLen_ = 1700;
    std::vector<float> bufL_;
    std::vector<float> bufR_;
    int writeIdx_ = 0;
    float lpAlpha_ = 0.41f;
    float hpAlpha_ = 0.98f;
    float lpL_ = 0.0f;
    float lpR_ = 0.0f;
    float hpInL_ = 0.0f, hpOutL_ = 0.0f;
    float hpInR_ = 0.0f, hpOutR_ = 0.0f;
    StereoBiquad eqBox_;
    StereoBiquad eqHammer_;
    StereoBiquad eqAir_;
};

// ============================================================================
// Studio Stereo Concert Reverb + Quadrature Chorus + Safety Limiter
// ============================================================================

class CombFilter {
public:
    void init(int delaySamples) {
        buf_.assign(std::max(16, delaySamples), 0.0f);
        idx_ = 0;
        filterStore_ = 0.0f;
    }

    void clear() {
        std::fill(buf_.begin(), buf_.end(), 0.0f);
        filterStore_ = 0.0f;
        idx_ = 0;
    }

    inline float process(float input, float feedback, float damp) {
        float output = buf_[idx_];
        filterStore_ = output * (1.0f - damp) + filterStore_ * damp;
        // Flush denormals
        if (std::fabs(filterStore_) < 1e-18f) filterStore_ = 0.0f;
        buf_[idx_] = input + filterStore_ * feedback;
        if (++idx_ >= static_cast<int>(buf_.size())) idx_ = 0;
        return output;
    }

private:
    std::vector<float> buf_;
    int idx_ = 0;
    float filterStore_ = 0.0f;
};

class AllpassFilter {
public:
    void init(int delaySamples) {
        buf_.assign(std::max(8, delaySamples), 0.0f);
        idx_ = 0;
    }

    void clear() {
        std::fill(buf_.begin(), buf_.end(), 0.0f);
        idx_ = 0;
    }

    inline float process(float input) {
        constexpr float feedback = 0.5f;
        float bufOut = buf_[idx_];
        if (std::fabs(bufOut) < 1e-18f) bufOut = 0.0f;
        float output = -input + bufOut;
        buf_[idx_] = input + bufOut * feedback;
        if (++idx_ >= static_cast<int>(buf_.size())) idx_ = 0;
        return output;
    }

private:
    std::vector<float> buf_;
    int idx_ = 0;
};

class StudioStereoFxRack {
public:
    explicit StudioStereoFxRack(int sampleRate) : sampleRate_(sampleRate) {
        const double scale = static_cast<double>(sampleRate) / 44100.0;
        constexpr int kCombTunings[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        constexpr int kAllpassTunings[4] = {556, 441, 341, 225};
        constexpr int kStereoSpread = 23;

        for (int i = 0; i < 8; ++i) {
            combL_[i].init(static_cast<int>(std::round(kCombTunings[i] * scale)));
            combR_[i].init(static_cast<int>(std::round((kCombTunings[i] + kStereoSpread) * scale)));
        }
        for (int i = 0; i < 4; ++i) {
            allpassL_[i].init(static_cast<int>(std::round(kAllpassTunings[i] * scale)));
            allpassR_[i].init(static_cast<int>(std::round((kAllpassTunings[i] + kStereoSpread) * scale)));
        }

        // 18 ms studio pre-delay keeps note attacks crisp and upfront
        int preDelayLen = std::max(16, static_cast<int>(std::round(0.018 * sampleRate)));
        preDelayBuf_.assign(preDelayLen, 0.0f);
        preDelayIdx_ = 0;

        // 130 Hz high-pass on reverb send prevents low piano/bass mud
        float rc = 1.0f / (kTwoPi * 130.0f);
        float dt = 1.0f / static_cast<float>(sampleRate);
        hpAlpha_ = rc / (rc + dt);

        // Stereo chorus delay line (~25 ms max)
        chorusMaxLen_ = std::max(64, static_cast<int>(std::ceil(0.025 * sampleRate)));
        chorusBufL_.assign(chorusMaxLen_, 0.0f);
        chorusBufR_.assign(chorusMaxLen_, 0.0f);
        chorusWriteIdx_ = 0;
        chorusPhase_ = 0.0f;

        // Smooth limiter release (~80 ms)
        limiterReleaseCoeff_ = std::exp(-1.0f / (0.080f * static_cast<float>(sampleRate)));
    }

    void reset() {
        for (int i = 0; i < 8; ++i) {
            combL_[i].clear();
            combR_[i].clear();
        }
        for (int i = 0; i < 4; ++i) {
            allpassL_[i].clear();
            allpassR_[i].clear();
        }
        std::fill(preDelayBuf_.begin(), preDelayBuf_.end(), 0.0f);
        std::fill(chorusBufL_.begin(), chorusBufL_.end(), 0.0f);
        std::fill(chorusBufR_.begin(), chorusBufR_.end(), 0.0f);
        hpPrevIn_ = 0.0f;
        hpPrevOut_ = 0.0f;
        limiterGain_ = 1.0f;
    }

    void processInPlace(
        float* interleavedLR,
        int numFrames,
        float reverbWet,
        float chorusDepth,
        bool applySafetyLimiter
    ) {
        const float wet = std::clamp(reverbWet, 0.0f, 0.75f);
        const float chMix = std::clamp(chorusDepth, 0.0f, 0.50f);
        const float lfoInc = kTwoPi * 0.82f / static_cast<float>(sampleRate_);
        const float baseDelaySamples = 0.0075f * static_cast<float>(sampleRate_);
        const float modDepthSamples = 0.0018f * static_cast<float>(sampleRate_);

        constexpr float kRoomFeedback = 0.83f;
        constexpr float kDamp = 0.34f;
        constexpr float kInputGain = 0.018f;
        constexpr float kCeiling = 0.977f; // -0.2 dBFS

        for (int i = 0; i < numFrames; ++i) {
            float L = interleavedLR[i * 2];
            float R = interleavedLR[i * 2 + 1];

            // 1. Optional Quadrature Stereo Chorus (velvety width for EP / Strings / Synth)
            if (chMix > 0.001f) {
                chorusBufL_[chorusWriteIdx_] = L;
                chorusBufR_[chorusWriteIdx_] = R;

                float dL = baseDelaySamples + std::sin(chorusPhase_) * modDepthSamples;
                float dR = baseDelaySamples + std::cos(chorusPhase_) * modDepthSamples;

                float cL = readFractional(chorusBufL_, chorusWriteIdx_, dL);
                float cR = readFractional(chorusBufR_, chorusWriteIdx_, dR);

                L = L * (1.0f - chMix * 0.35f) + cL * chMix;
                R = R * (1.0f - chMix * 0.35f) + cR * chMix;

                if (++chorusWriteIdx_ >= chorusMaxLen_) chorusWriteIdx_ = 0;
                chorusPhase_ += lfoInc;
                if (chorusPhase_ >= kTwoPi) chorusPhase_ -= kTwoPi;
            }

            // 2. Studio Concert Hall / Warm Room Reverb with 18ms Pre-Delay & Low-Cut
            if (wet > 0.001f) {
                float monoIn = (L + R) * 0.5f;
                float hpOut = hpAlpha_ * (hpPrevOut_ + monoIn - hpPrevIn_);
                hpPrevIn_ = monoIn;
                hpPrevOut_ = hpOut;

                float delayedIn = preDelayBuf_[preDelayIdx_];
                preDelayBuf_[preDelayIdx_] = hpOut * kInputGain;
                if (++preDelayIdx_ >= static_cast<int>(preDelayBuf_.size())) preDelayIdx_ = 0;

                float revL = 0.0f;
                float revR = 0.0f;
                for (int c = 0; c < 8; ++c) {
                    revL += combL_[c].process(delayedIn, kRoomFeedback, kDamp);
                    revR += combR_[c].process(delayedIn, kRoomFeedback, kDamp);
                }
                for (int a = 0; a < 4; ++a) {
                    revL = allpassL_[a].process(revL);
                    revR = allpassR_[a].process(revR);
                }

                // Cross-blend stereo width (wet1 / wet2)
                const float wet1 = wet * 1.15f;
                const float wet2 = wet * 0.22f;
                L += revL * wet1 + revR * wet2;
                R += revR * wet1 + revL * wet2;
            }

            // 3. Zero-distortion transparent ceiling protection for realtime polyphonic chords
            if (applySafetyLimiter) {
                float peak = std::max(std::fabs(L), std::fabs(R));
                float targetG = (peak > kCeiling) ? (kCeiling / peak) : 1.0f;
                if (targetG < limiterGain_) {
                    limiterGain_ = targetG; // instant attack on chord peaks
                } else {
                    limiterGain_ = limiterReleaseCoeff_ * limiterGain_ + (1.0f - limiterReleaseCoeff_) * targetG;
                }
                L *= limiterGain_;
                R *= limiterGain_;
            }

            interleavedLR[i * 2] = L;
            interleavedLR[i * 2 + 1] = R;
        }
    }

private:
    static inline float readFractional(const std::vector<float>& buf, int writeIdx, float delaySamples) {
        const int sz = static_cast<int>(buf.size());
        float readPos = static_cast<float>(writeIdx) - delaySamples;
        while (readPos < 0.0f) readPos += static_cast<float>(sz);
        int i0 = static_cast<int>(readPos) % sz;
        int i1 = (i0 + 1) % sz;
        float frac = readPos - std::floor(readPos);
        return buf[i0] + frac * (buf[i1] - buf[i0]);
    }

    int sampleRate_;
    CombFilter combL_[8];
    CombFilter combR_[8];
    AllpassFilter allpassL_[4];
    AllpassFilter allpassR_[4];
    std::vector<float> preDelayBuf_;
    int preDelayIdx_ = 0;
    float hpAlpha_ = 0.98f;
    float hpPrevIn_ = 0.0f;
    float hpPrevOut_ = 0.0f;

    int chorusMaxLen_ = 1024;
    std::vector<float> chorusBufL_;
    std::vector<float> chorusBufR_;
    int chorusWriteIdx_ = 0;
    float chorusPhase_ = 0.0f;

    float limiterGain_ = 1.0f;
    float limiterReleaseCoeff_ = 0.999f;
};

} // namespace

// ============================================================================
// Shared SoundFont Asset Loader
// ============================================================================

bool ensureSoundFontLoadedFromAssets(
    AAssetManager* assetManager,
    const std::string& assetRelPath,
    std::string* errMsg
) {
    std::lock_guard<std::mutex> lock(gSfMutex);
    if (gBaseSoundFont != nullptr) return true;
    if (!assetManager) {
        if (errMsg) *errMsg = "AssetManager is null";
        return false;
    }

    AAsset* asset = AAssetManager_open(assetManager, assetRelPath.c_str(), AASSET_MODE_BUFFER);
    if (!asset) {
        if (errMsg) *errMsg = "Missing soundfont asset: " + assetRelPath;
        return false;
    }

    const off_t len = AAsset_getLength(asset);
    const void* buf = AAsset_getBuffer(asset);
    tsf* loaded = nullptr;
    if (buf != nullptr && len > 0) {
        loaded = tsf_load_memory(buf, static_cast<int>(len));
    } else if (len > 0) {
        std::vector<uint8_t> copyBuf(static_cast<size_t>(len));
        int readBytes = AAsset_read(asset, copyBuf.data(), copyBuf.size());
        if (readBytes == static_cast<int>(len)) {
            loaded = tsf_load_memory(copyBuf.data(), readBytes);
        }
    }
    AAsset_close(asset);

    if (!loaded) {
        if (errMsg) *errMsg = "Failed to parse SoundFont2 bank";
        return false;
    }

    prepareLoadedSoundFontPresets(loaded);
    gBaseSoundFont = loaded;
    return true;
}

bool ensureSoundFontLoadedFromFile(
    const std::string& filePath,
    std::string* errMsg
) {
    std::lock_guard<std::mutex> lock(gSfMutex);
    if (gBaseSoundFont != nullptr) return true;
    tsf* loaded = tsf_load_filename(filePath.c_str());
    if (!loaded) {
        if (errMsg) *errMsg = "Failed to load SoundFont file: " + filePath;
        return false;
    }
    prepareLoadedSoundFontPresets(loaded);
    gBaseSoundFont = loaded;
    return true;
}

bool isSoundFontReady() {
    std::lock_guard<std::mutex> lock(gSfMutex);
    return gBaseSoundFont != nullptr;
}

static tsf* cloneSharedSoundFontInstance() {
    std::lock_guard<std::mutex> lock(gSfMutex);
    if (!gBaseSoundFont) return nullptr;
    return tsf_copy(gBaseSoundFont);
}

static tsf* cloneSharedPianoSoundFontInstance() {
    std::lock_guard<std::mutex> lock(gSfMutex);
    if (!gPianoSoundFont) return nullptr;
    return tsf_copy(gPianoSoundFont);
}

bool ensureGrandPianoSoundFontLoadedFromAssets(
    AAssetManager* assetManager,
    const std::string& assetRelPath,
    std::string* errMsg
) {
    std::lock_guard<std::mutex> lock(gSfMutex);
    if (gPianoSoundFont != nullptr) return true;
    if (!assetManager) {
        gPianoLoadStatus = "FAIL:AssetManager is null";
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }

    std::string fdDiag;
    // Fast path: zero-copy mmap over uncompressed APK asset FD (near-instant load, zero heap PCM bloat)
    AAsset* asset = AAssetManager_open(assetManager, assetRelPath.c_str(), AASSET_MODE_UNKNOWN);
    if (!asset) {
        gPianoLoadStatus = "FAIL:missing asset " + assetRelPath;
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }

#ifdef __ANDROID__
    off64_t fdStart = 0;
    off64_t fdLen = 0;
    const int fd = AAsset_openFileDescriptor64(asset, &fdStart, &fdLen);
#else
    off_t fdStart = 0;
    off_t fdLen = 0;
    const int fd = AAsset_openFileDescriptor(asset, &fdStart, &fdLen);
#endif
    if (fd >= 0 && fdLen > 12) {
        AAsset_close(asset);
        long pageSize = sysconf(_SC_PAGESIZE);
        if (pageSize <= 0) pageSize = 4096;
        const int64_t alignedStart = (static_cast<int64_t>(fdStart) / pageSize) * pageSize;
        const size_t pageDelta = static_cast<size_t>(static_cast<int64_t>(fdStart) - alignedStart);
        const size_t mapLen = pageDelta + static_cast<size_t>(fdLen);
#ifdef __ANDROID__
        void* mapBase = mmap64(nullptr, mapLen, PROT_READ, MAP_PRIVATE, fd, static_cast<off64_t>(alignedStart));
#else
        void* mapBase = mmap(nullptr, mapLen, PROT_READ, MAP_PRIVATE, fd, static_cast<off_t>(alignedStart));
#endif
        const int mapErrno = errno;
        close(fd);
        if (mapBase != MAP_FAILED) {
            const uint8_t* dataPtr = static_cast<const uint8_t*>(mapBase) + pageDelta;
            tsf* loaded = tsf_load_memory_s16_nocopy(dataPtr, static_cast<size_t>(fdLen));
            if (loaded) {
                tsf_set_velocity_curve(loaded, kDedicatedPianoVelCurveExponent);
                tsf_set_cubic_interpolation(loaded, 1);
                gPianoMappedStorage.mapBase = mapBase;
                gPianoMappedStorage.mapLen = mapLen;
                gPianoSoundFont = loaded;
                std::ostringstream oss;
                oss << "OK:mmap(len=" << fdLen << ",off=" << fdStart
                    << ",pg=" << pageSize << ",ownsS16=" << loaded->ownsFontSamplesS16 << ")";
                gPianoLoadStatus = oss.str();
                return true;
            }
            munmap(mapBase, mapLen);
            gPianoLoadStatus = "FAIL:tsf_load_memory_s16_nocopy(mmap)";
            if (errMsg) *errMsg = gPianoLoadStatus;
            return false;
        }
        std::ostringstream oss;
        oss << "mmap_err=" << mapErrno << "(" << std::strerror(mapErrno) << ")";
        fdDiag = oss.str();
    } else {
        std::ostringstream oss;
        oss << "openFd=" << fd << ",len=" << fdLen;
        fdDiag = oss.str();
        if (fd >= 0) close(fd);
        AAsset_close(asset);
    }

    // Fallback path if asset could not be opened as an uncompressed FD: keep AAsset buffer alive
    AAsset* bufAsset = AAssetManager_open(assetManager, assetRelPath.c_str(), AASSET_MODE_BUFFER);
    if (!bufAsset) {
        gPianoLoadStatus = "FAIL:open_buf(" + fdDiag + ")";
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }
    const off_t len = AAsset_getLength(bufAsset);
    const void* buf = AAsset_getBuffer(bufAsset);
    tsf* loaded = (buf != nullptr && len > 12)
        ? tsf_load_memory_s16_nocopy(buf, static_cast<size_t>(len))
        : nullptr;
    if (!loaded) {
        AAsset_close(bufAsset);
        std::ostringstream oss;
        oss << "FAIL:parse_buf(" << fdDiag << ",buf=" << (buf ? "nonnull" : "null") << ",len=" << len << ")";
        gPianoLoadStatus = oss.str();
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }
    tsf_set_velocity_curve(loaded, kDedicatedPianoVelCurveExponent);
    tsf_set_cubic_interpolation(loaded, 1);
    gPianoMappedStorage.fallbackAsset = bufAsset;
    gPianoSoundFont = loaded;
    std::ostringstream oss;
    oss << "OK:asset_buf(len=" << len << ",ownsS16=" << loaded->ownsFontSamplesS16 << "," << fdDiag << ")";
    gPianoLoadStatus = oss.str();
    return true;
}

bool ensureGrandPianoSoundFontLoadedFromFile(
    const std::string& filePath,
    std::string* errMsg
) {
    std::lock_guard<std::mutex> lock(gSfMutex);
    if (gPianoSoundFont != nullptr) return true;
    const int fd = open(filePath.c_str(), O_RDONLY);
    if (fd < 0) {
        gPianoLoadStatus = "FAIL:open(" + filePath + ")";
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 12) {
        close(fd);
        gPianoLoadStatus = "FAIL:fstat(" + filePath + ")";
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }
    const size_t fileLen = static_cast<size_t>(st.st_size);
    void* mapBase = mmap(nullptr, fileLen, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (mapBase == MAP_FAILED) {
        gPianoLoadStatus = "FAIL:mmap(" + filePath + ")";
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }
    tsf* loaded = tsf_load_memory_s16_nocopy(mapBase, fileLen);
    if (!loaded) {
        munmap(mapBase, fileLen);
        gPianoLoadStatus = "FAIL:parse(" + filePath + ")";
        if (errMsg) *errMsg = gPianoLoadStatus;
        return false;
    }
    tsf_set_velocity_curve(loaded, kDedicatedPianoVelCurveExponent);
    tsf_set_cubic_interpolation(loaded, 1);
    gPianoMappedStorage.mapBase = mapBase;
    gPianoMappedStorage.mapLen = fileLen;
    gPianoSoundFont = loaded;
    std::ostringstream oss;
    oss << "OK:file_mmap(len=" << fileLen << ",ownsS16=" << loaded->ownsFontSamplesS16 << ")";
    gPianoLoadStatus = oss.str();
    return true;
}

bool isGrandPianoSoundFontReady() {
    std::lock_guard<std::mutex> lock(gSfMutex);
    return gPianoSoundFont != nullptr;
}

std::string getGrandPianoLoadStatus() {
    std::lock_guard<std::mutex> lock(gSfMutex);
    return gPianoLoadStatus;
}

// ============================================================================
// Expressive Note Flags & Voice Articulation Helpers
// ============================================================================

struct ActiveSeqNote {
    int channel = 1;
    int midiNote = 60;
    int64_t offFrame = 0;
    int flags = 0;
    int64_t fpDuckStartFrame = 0;
    float fpDuckRemainingDb = 0.0f;
    bool hasPlayIndex = false;
    unsigned int playIndex = 0;
    bool usesPianoSynth = false;
};

static bool triggerExpressiveChannelNoteOn(
    tsf* f,
    int channel,
    int key,
    float rawVelocity,
    const InstrumentFxProfile& prof,
    int flags,
    float extraDelaySec,
    StringsVoiceModTracker* modTracker,
    unsigned int* outPlayIndex,
    float glideFromSemitones = 0.0f
) {
    if (!f) return false;
    const ExpressiveMode exprMode = resolveExpressiveMode(prof);
    const bool isStrings = (exprMode != ExpressiveMode::NONE);
    if (isStrings) {
        enforceStringsChannelPolyphonyCap(f, channel, modTracker, exprMode);
    }

    const float midiVel = std::clamp(rawVelocity, kMinSynthVelocity, 1.0f);
    const bool isDedicatedPiano = !isStrings && isGrandPianoProfile(prof);
    const bool velTriggeredCrispEarly = (flags & kSynthFlagSuppressVelCrisp) == 0 && rawVelocity > 1.01f;
    const bool isCrispPiano = isDedicatedPiano &&
        ((flags & (kSynthFlagCrispRelease | kSynthFlagFortepianoDuck)) != 0 || velTriggeredCrispEarly);
    // Remap standard score/keyboard velocity (0.85) into warm felt mp/mf layers (v8..v10) rather than
    // harsh forte strikes (v14), keeping v14..v16 for genuine forte/ff/accented strikes (>= 0.94).
    const float effectiveMidiVel = isDedicatedPiano
        ? std::clamp(std::pow(midiVel, isCrispPiano ? 1.55f : 2.45f), kMinSynthVelocity, 1.0f)
        : midiVel;

    const unsigned int notePlayIdx = f->voicePlayIndex;
    const int ok = tsf_channel_note_on(f, channel, key, effectiveMidiVel);
    if (!ok) return false;

    if (outPlayIndex) *outPlayIndex = notePlayIdx;

    const float extraDb = (rawVelocity > 1.002f)
        ? 20.0f * std::log10(std::min(rawVelocity, kMaxSynthVelocity))
        : 0.0f;

    const bool isBass = !isStrings && isFingeredBassProfile(prof);
    const bool isCelesta = !isStrings && isCelestaProfile(prof);
    const bool softPianoAttack = isDedicatedPiano && !isCrispPiano && rawVelocity < 0.94f;
    if (f->voices && !isStrings && (extraDb > 0.0f || isBass || isCelesta || softPianoAttack)) {
        const bool velTriggeredCrisp = (flags & kSynthFlagSuppressVelCrisp) == 0 && rawVelocity > 1.01f;
        const bool crisp = (flags & (kSynthFlagCrispRelease | kSynthFlagFortepianoDuck)) != 0 ||
                           velTriggeredCrisp;
        const float velFilterScale = std::clamp(
            (crisp ? 0.38f : 0.26f) + (crisp ? 0.62f : 0.74f) * midiVel,
            0.26f,
            1.0f
        );
        // Restore GeneralUser GS Celeste (Preset 8) velocity-to-lowpass warmth (`imod` -3000 cents)
        // ignored by TinySoundFont, while keeping upper-octave fundamentals crystal clear.
        float celestaFcNorm = 1.0f;
        if (isCelesta && !crisp) {
            const float celestaFcCents = 13500.0f - 3000.0f * (1.0f - midiVel);
            if (celestaFcCents < 13490.0f) {
                const float rawFcHz = 8.1757989156f * std::pow(2.0f, celestaFcCents / 1200.0f);
                const float noteFreqHz = 440.0f * std::pow(2.0f, (static_cast<float>(key) - 69.0f) / 12.0f);
                const float safeFcHz = std::max(rawFcHz, noteFreqHz * 2.1f);
                celestaFcNorm = std::clamp(
                    safeFcHz / std::max(8000.0f, f->outSampleRate),
                    0.005f,
                    0.500f
                );
            }
        }
        struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
        for (; v != vEnd; ++v) {
            if (v->playingPreset != -1 &&
                v->playIndex == notePlayIdx &&
                v->playingChannel == channel &&
                v->playingKey == key) {
                if (extraDb > 0.0f) {
                    v->noteGainDB += extraDb;
                }
                if (softPianoAttack) {
                    // Subtle 2.0ms felt cushion smooths close-mic initial hammer spike without audible lag
                    v->ampenv.parameters.attack = 0.0020f;
                    tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_NONE, f->outSampleRate);
                }
                if (isBass && v->region && v->region->modEnvToFilterFc > 0 &&
                    v->modenv.segment == TSF_SEGMENT_DECAY && v->modenv.samplesUntilNextSegment > 0) {
                    v->modenv.level = velFilterScale;
                    v->modenv.slope = -velFilterScale / static_cast<float>(v->modenv.samplesUntilNextSegment);
                    const float fres = static_cast<float>(v->region->initialFilterFc) +
                        velFilterScale * static_cast<float>(v->region->modEnvToFilterFc);
                    const float fcNorm = std::clamp(
                        (fres <= 13500.0f ? (8.1757989156f * std::pow(2.0f, fres / 1200.0f) / std::max(8000.0f, f->outSampleRate)) : 1.0f),
                        0.005f,
                        0.499f
                    );
                    tsf_voice_lowpass_setup(&v->lowpass, fcNorm);
                } else if (isCelesta) {
                    v->lowpass.QInv = 1.0;
                    v->lowpass.z1 = 0.0;
                    v->lowpass.z2 = 0.0;
                    v->lowpass.active = (celestaFcNorm < 0.499f) ? TSF_TRUE : TSF_FALSE;
                    if (v->lowpass.active) {
                        tsf_voice_lowpass_setup(&v->lowpass, celestaFcNorm);
                    }
                }
            }
        }
        return true;
    }

    if (f->voices && isStrings) {
        const bool velTriggeredCrisp = (flags & kSynthFlagSuppressVelCrisp) == 0 && rawVelocity > 1.01f;
        const bool isCrispBow =
            (flags & (kSynthFlagCrispRelease | kSynthFlagFortepianoDuck | kSynthFlagCrispBowStart)) != 0 ||
            velTriggeredCrisp;
        const bool isLegatoBow =
            !isCrispBow && ((flags & (kSynthFlagLegatoEntry | kSynthFlagLegatoOverlap)) != 0);
        const bool isTightOnset = !isCrispBow && ((flags & kSynthFlagTightOnset) != 0);
        const bool isShortBow = (flags & kSynthFlagShortBow) != 0;
        const bool isMediumBow = (flags & kSynthFlagMediumBow) != 0;
        const float velT = std::clamp((rawVelocity - 0.15f) / 0.85f, 0.0f, 1.0f);

        float targetAttackSec = 0.24f;
        if (isCrispBow) {
            targetAttackSec = 0.045f;
        } else if (isLegatoBow) {
            if (isTightOnset) {
                targetAttackSec = 0.165f - 0.025f * velT;
            } else {
                targetAttackSec = isShortBow
                    ? (0.130f - 0.020f * velT)
                    : (isMediumBow ? (0.170f - 0.025f * velT) : (0.205f - 0.030f * velT));
            }
        } else if (isTightOnset) {
            targetAttackSec = isShortBow
                ? (0.150f - 0.025f * velT)
                : (isMediumBow ? (0.205f - 0.030f * velT) : (0.250f - 0.038f * velT));
        } else {
            targetAttackSec = isShortBow
                ? (0.165f - 0.025f * velT)
                : (isMediumBow ? (0.220f - 0.032f * velT) : (0.275f - 0.042f * velT));
        }
        const float initialCurveDb = isCrispBow ? -8.0f : (isLegatoBow ? -28.0f : -34.0f);

        const float noteFreqHz = 440.0f * std::pow(2.0f, (static_cast<float>(key) - 69.0f) / 12.0f);
        float rawStartHz = std::clamp(std::max(1180.0f + 340.0f * velT, noteFreqHz * 1.92f), 1180.0f, 2400.0f);
        float peakCutoffHz = std::clamp(std::max(2250.0f + 950.0f * velT, noteFreqHz * 3.20f), 2250.0f, 3850.0f);
        float modeGainOffsetDb = 1.65f;
        if (exprMode == ExpressiveMode::CHOIR) {
            if (isCrispBow) {
                targetAttackSec = 0.045f;
            } else if (isLegatoBow) {
                targetAttackSec = isShortBow
                    ? (0.125f - 0.018f * velT)
                    : (isMediumBow ? (0.158f - 0.022f * velT) : (0.190f - 0.026f * velT));
            } else if (isTightOnset) {
                targetAttackSec = isShortBow
                    ? (0.140f - 0.020f * velT)
                    : (isMediumBow ? (0.185f - 0.026f * velT) : (0.228f - 0.032f * velT));
            } else {
                targetAttackSec = isShortBow
                    ? (0.155f - 0.022f * velT)
                    : (isMediumBow ? (0.205f - 0.028f * velT) : (0.258f - 0.036f * velT));
            }
            rawStartHz = std::clamp(std::max(1220.0f + 380.0f * velT, noteFreqHz * 2.10f), 1220.0f, 2400.0f);
            peakCutoffHz = std::clamp(std::max(3600.0f + 1800.0f * velT, noteFreqHz * 4.60f), 3600.0f, 5800.0f);
            modeGainOffsetDb = 0.0f;
        }
        const float startCutoffHz = isCrispBow
            ? peakCutoffHz
            : (isLegatoBow ? (0.72f * rawStartHz + 0.28f * peakCutoffHz) : rawStartHz);
        const float normStartFc = std::clamp(startCutoffHz / std::max(8000.0f, f->outSampleRate), 0.02f, 0.485f);

        int layerIdx = 0;
        struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
        for (; v != vEnd; ++v) {
            if (v->playingPreset != -1 &&
                v->playIndex == notePlayIdx &&
                v->playingChannel == channel &&
                v->playingKey == key) {
                // Skip pre-loop marcato bow scrape on non-crisp notes and decorrelate loop phases across layers/notes
                if (!isCrispBow && v->loopEnd > v->loopStart + 4096) {
                    const uint32_t loopLen = v->loopEnd - v->loopStart;
                    const unsigned int hPos =
                        (static_cast<unsigned int>(key) * 2654435761u) ^
                        (static_cast<unsigned int>(notePlayIdx) * 2246822519u) ^
                        (static_cast<unsigned int>(layerIdx) * 1597334677u);
                    const float unitH = static_cast<float>(hPos & 0xFFFFu) / 65535.0f;
                    const float loopFrac = (layerIdx % 2 == 1)
                        ? (0.38f + 0.24f * unitH)
                        : (0.06f + 0.22f * unitH);
                    v->sourceSamplePosition = static_cast<double>(v->loopStart) +
                                              static_cast<double>(loopFrac) * static_cast<double>(loopLen);
                }

                // TSF amp envelope acts as a clean de-click 1.0 plateau; StringsVoiceModTracker drives S-curve & release
                v->ampenv.parameters.keynumToHold = 0.0f;
                v->ampenv.parameters.keynumToDecay = 0.0f;
                v->ampenv.parameters.delay = std::max(0.0f, extraDelaySec);
                v->ampenv.parameters.attack = isCrispBow ? 0.008f : 0.014f;
                v->ampenv.parameters.hold = 0.0f;
                v->ampenv.parameters.sustain = 1.0f;
                tsf_voice_envelope_nextsegment(&v->ampenv, TSF_SEGMENT_NONE, f->outSampleRate);
                if (extraDelaySec > 0.0f) {
                    v->modenv.parameters.delay += extraDelaySec;
                    tsf_voice_envelope_nextsegment(&v->modenv, TSF_SEGMENT_NONE, f->outSampleRate);
                }

                // Gentle Q (~0.595) dynamic warmth lowpass without resonant peak
                v->lowpass.QInv = 1.68;
                v->lowpass.z1 = 0.0;
                v->lowpass.z2 = 0.0;
                v->lowpass.active = TSF_TRUE;
                tsf_voice_lowpass_setup(&v->lowpass, normStartFc);
                v->noteGainDB += (extraDb + modeGainOffsetDb + initialCurveDb);
                ++layerIdx;
            }
        }

        if (modTracker) {
            modTracker->onStringsNoteVoicesSpawned(
                f,
                notePlayIdx,
                channel,
                key,
                rawVelocity,
                flags,
                startCutoffHz,
                peakCutoffHz,
                targetAttackSec,
                initialCurveDb,
                glideFromSemitones,
                exprMode
            );
        }
    }
    return true;
}

static void applyFortepianoVoiceAttenuation(
    tsf* f,
    int channel,
    int key,
    bool hasPlayIndex,
    unsigned int playIndex,
    float deltaDb
) {
    if (!f || !f->voices || deltaDb <= 0.0f) return;
    struct tsf_voice *v = f->voices, *vEnd = v + f->voiceNum;
    for (; v != vEnd; ++v) {
        if (v->playingPreset != -1 &&
            v->playingChannel == channel &&
            v->playingKey == key &&
            (!hasPlayIndex || v->playIndex == playIndex) &&
            v->ampenv.segment < TSF_SEGMENT_RELEASE) {
            v->noteGainDB -= deltaDb;
        }
    }
}

static void releaseExpressiveSeqNote(
    tsf* f,
    const ActiveSeqNote& active,
    const InstrumentFxProfile& prof,
    bool isDedicatedPiano = false,
    StringsVoiceModTracker* modTracker = nullptr
) {
    if (!f) return;
    const ExpressiveMode exprMode = resolveExpressiveMode(prof);
    const bool isStrings = (exprMode != ExpressiveMode::NONE);
    bool targetSustainOn = isStrings ? true : prof.sustainPedal;
    float targetReleaseSec = isStrings
        ? resolveExpressiveReleaseSec(exprMode, prof.sustainPedal, prof.sustainDurationSec)
        : (prof.sustainPedal
            ? (isDedicatedPiano
                ? resolvePianoSustainReleaseSec(active.midiNote, prof.sustainDurationSec)
                : prof.sustainDurationSec)
            : 0.0f);

    if ((active.flags & kSynthFlagCrispRelease) != 0) {
        // Staccato / Staccatissimo / Marcato always damp crisply even when sustain pedal is ON
        targetSustainOn = true;
        targetReleaseSec = isStrings ? 0.140f : (isDedicatedPiano ? 0.115f : 0.045f);
    } else if (isStrings && (active.flags & kSynthFlagStringsCrossfade) != 0) {
        targetSustainOn = true;
        targetReleaseSec = prof.sustainPedal
            ? resolveExpressiveReleaseSec(exprMode, true, prof.sustainDurationSec)
            : ((exprMode == ExpressiveMode::CHOIR) ? 0.92f : 0.98f);
    } else if ((active.flags & kSynthFlagPortatoRelease) != 0) {
        targetSustainOn = true;
        if (isStrings) {
            targetReleaseSec = prof.sustainPedal
                ? std::min(resolveExpressiveReleaseSec(exprMode, true, prof.sustainDurationSec), 1.45f)
                : 1.10f;
        } else if (isDedicatedPiano) {
            targetReleaseSec = prof.sustainPedal
                ? std::min(resolvePianoSustainReleaseSec(active.midiNote, prof.sustainDurationSec), 1.35f)
                : 0.85f;
        } else {
            targetReleaseSec = prof.sustainPedal
                ? std::min(prof.sustainDurationSec, 0.220f)
                : 0.120f;
        }
    }

    const float softFallback = isStrings ? resolveExpressiveReleaseSec(exprMode, false, 0.0f) : 0.0f;
    if (active.hasPlayIndex) {
        releaseChannelPlayIndex(
            f,
            active.channel,
            active.midiNote,
            active.playIndex,
            targetSustainOn,
            targetReleaseSec,
            isStrings,
            targetReleaseSec > 0.0f ? targetReleaseSec : softFallback,
            modTracker,
            /*quickDamp=*/false
        );
    } else {
        releaseChannelKeyWithCustomSustain(
            f,
            active.channel,
            active.midiNote,
            targetSustainOn,
            targetReleaseSec,
            isStrings,
            targetReleaseSec > 0.0f ? targetReleaseSec : softFallback,
            modTracker,
            /*quickDamp=*/false,
            exprMode
        );
    }
}

// ============================================================================
// RealtimeMelodySynthEngine Implementation
// ============================================================================

struct RealtimeMelodySynthEngine::Impl {
    std::mutex mutex;
    tsf* synth = nullptr;
    tsf* pianoSynth = nullptr;
    InstrumentFxProfile slotProfiles[2];
    StudioStereoFxRack fxRack;
    PianoAcousticsStage pianoAcoustics;
    StringsVoiceModTracker modTracker;
    int sampleRate = 44100;

    std::vector<SynthNoteSpec> rawSeqNotes;
    std::vector<ScheduledSeqNote> seqNotes;
    std::vector<ActiveSeqNote> activeSeqNotes;
    size_t nextSeqIndex = 0;
    bool pendingSeekCatchup = false;
    int64_t loopLengthFrames = 0;
    bool loopEnabled = false;

    int64_t renderedLiveFrames = 0;
    int64_t lastLiveChordFrame[2] = {-1000000, -1000000};
    int64_t lastLiveKeyOffFrame[2] = {-1000000, -1000000};
    int liveChordCount[2] = {0, 0};
    int lastLiveNote[2] = {-1, -1};
    std::vector<int> liveHeldKeys[2];

    // Sample-accurate synthesized woodblock metronome (supports arbitrary N/D meters & Tempo Maps!)
    bool metronomeEnabled = false;
    float bpm = 120.0f;
    int timeSigNumerator = 4;
    int timeSigDenominator = 4;
    std::vector<int64_t> metroPulseFrames;
    std::vector<int> metroPulseAccents;
    size_t nextMetroIndex = 0;
    int clickPosSamples = -1;
    int clickTotalSamples = 0;
    float clickFreqHz = 880.0f;
    float clickGain = 0.0f;

    explicit Impl(int sr) : fxRack(sr), pianoAcoustics(sr), sampleRate(sr) {
        ensureSynthInitialized(sr);
    }

    ~Impl() {
        if (synth) {
            tsf_close(synth);
            synth = nullptr;
        }
        if (pianoSynth) {
            tsf_close(pianoSynth);
            pianoSynth = nullptr;
        }
    }

    void ensureSynthInitialized(int sr) {
        sampleRate = sr;
        if (!synth) {
            synth = cloneSharedSoundFontInstance();
            if (synth) {
                configureTsfInstance(synth, sr, slotProfiles[0], slotProfiles[1], /*isDedicatedPiano=*/false);
            }
        }
        if (!pianoSynth) {
            pianoSynth = cloneSharedPianoSoundFontInstance();
            if (pianoSynth) {
                configureTsfInstance(pianoSynth, sr, slotProfiles[0], slotProfiles[1], /*isDedicatedPiano=*/true);
            }
        }
    }

    bool usesDedicatedPiano(const InstrumentFxProfile& prof) const {
        return isGrandPianoProfile(prof);
    }

    tsf* targetSynthForProfile(const InstrumentFxProfile& prof) const {
        return isGrandPianoProfile(prof) ? pianoSynth : synth;
    }

    void rebuildShapedSequence(int sr) {
        seqNotes = buildShapedSynthSequence(rawSeqNotes, slotProfiles[0], slotProfiles[1], sr);
    }

    void stopAllSequenceNotes() {
        if (synth) {
            dampChannelVoicesQuick(synth, 1, 0.22f, &modTracker);
            dampChannelVoicesQuick(synth, 3, 0.22f, &modTracker);
        }
        if (pianoSynth) {
            dampChannelVoicesQuick(pianoSynth, 1, 0.22f, nullptr);
            dampChannelVoicesQuick(pianoSynth, 3, 0.22f, nullptr);
        }
        activeSeqNotes.clear();
    }

    void reindexMetronomeForFrame(int64_t targetFrame) {
        nextMetroIndex = 0;
        while (nextMetroIndex < metroPulseFrames.size() &&
               metroPulseFrames[nextMetroIndex] < targetFrame) {
            ++nextMetroIndex;
        }
    }

    void reindexForFrame(int64_t targetFrame) {
        stopAllSequenceNotes();
        nextSeqIndex = 0;
        while (nextSeqIndex < seqNotes.size() &&
               seqNotes[nextSeqIndex].startFrame < targetFrame &&
               seqNotes[nextSeqIndex].nominalStartFrame < targetFrame) {
            ++nextSeqIndex;
        }
        pendingSeekCatchup = true;
        reindexMetronomeForFrame(targetFrame);
    }
};

RealtimeMelodySynthEngine::RealtimeMelodySynthEngine(int sampleRate)
    : sampleRate_(std::max(8000, sampleRate)),
      impl_(std::make_unique<Impl>(std::max(8000, sampleRate))) {}

RealtimeMelodySynthEngine::~RealtimeMelodySynthEngine() = default;

void RealtimeMelodySynthEngine::setInstrument(int slot, const InstrumentFxProfile& profile) {
    const int idx = (slot == 1) ? 1 : 0;
    const int baseCh = (idx == 1) ? 2 : 0;
    const int seqCh = baseCh + 1;
    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->slotProfiles[idx] = profile;
    impl_->ensureSynthInitialized(sampleRate_);
    if (impl_->synth) {
        tsf_channel_note_off_all(impl_->synth, baseCh);
        tsf_channel_note_off_all(impl_->synth, seqCh);
        impl_->modTracker.resetChannel(baseCh);
        impl_->modTracker.resetChannel(seqCh);
        applySlotToChannels(impl_->synth, idx, profile, /*isDedicatedPiano=*/false);
    }
    if (impl_->pianoSynth) {
        tsf_channel_note_off_all(impl_->pianoSynth, baseCh);
        tsf_channel_note_off_all(impl_->pianoSynth, seqCh);
        applySlotToChannels(impl_->pianoSynth, idx, profile, /*isDedicatedPiano=*/true);
    }
    impl_->liveHeldKeys[idx].clear();
    impl_->lastLiveChordFrame[idx] = -1000000;
    impl_->lastLiveKeyOffFrame[idx] = -1000000;
    impl_->liveChordCount[idx] = 0;
    impl_->lastLiveNote[idx] = -1;
    impl_->activeSeqNotes.erase(
        std::remove_if(
            impl_->activeSeqNotes.begin(),
            impl_->activeSeqNotes.end(),
            [seqCh](const ActiveSeqNote& n) { return n.channel == seqCh; }
        ),
        impl_->activeSeqNotes.end()
    );
    impl_->rebuildShapedSequence(sampleRate_);
    const int64_t curFrame = transportFrame_.load(std::memory_order_relaxed);
    impl_->nextSeqIndex = 0;
    while (impl_->nextSeqIndex < impl_->seqNotes.size() &&
           impl_->seqNotes[impl_->nextSeqIndex].startFrame < curFrame &&
           impl_->seqNotes[impl_->nextSeqIndex].nominalStartFrame < curFrame) {
        ++impl_->nextSeqIndex;
    }
    impl_->pendingSeekCatchup = true;
}

void RealtimeMelodySynthEngine::setReverbLevel(float reverbWet) {
    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->slotProfiles[0].reverbSend = std::clamp(reverbWet, 0.0f, 0.70f);
}

void RealtimeMelodySynthEngine::setSustainPedal(int slot, bool sustainOn, float sustainDurationSec) {
    const int idx = (slot == 1) ? 1 : 0;
    const int baseCh = (idx == 1) ? 2 : 0;
    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->slotProfiles[idx].sustainPedal = sustainOn;
    impl_->slotProfiles[idx].sustainDurationSec = std::clamp(sustainDurationSec, 0.020f, 15.0f);
    impl_->ensureSynthInitialized(sampleRate_);
    if (impl_->synth) {
        tsf_channel_set_sustain(impl_->synth, baseCh, 0);
        tsf_channel_set_sustain(impl_->synth, baseCh + 1, 0);
        if (!sustainOn) {
            const bool isStrings = isExpressiveSustaining(impl_->slotProfiles[idx]);
            dampSustainingVoicesOnChannel(impl_->synth, baseCh, isStrings, &impl_->modTracker, false);
            dampSustainingVoicesOnChannel(impl_->synth, baseCh + 1, isStrings, &impl_->modTracker, false);
        }
    }
    if (impl_->pianoSynth) {
        tsf_channel_set_sustain(impl_->pianoSynth, baseCh, 0);
        tsf_channel_set_sustain(impl_->pianoSynth, baseCh + 1, 0);
        if (!sustainOn) {
            dampSustainingVoicesOnChannel(impl_->pianoSynth, baseCh, false, nullptr, true);
            dampSustainingVoicesOnChannel(impl_->pianoSynth, baseCh + 1, false, nullptr, true);
        }
    }
}

void RealtimeMelodySynthEngine::liveNoteOn(int slot, int midiNote, float velocity) {
    const int idx = (slot == 1) ? 1 : 0;
    const int liveCh = (idx == 1) ? 2 : 0;
    const int key = std::clamp(midiNote, 0, 127);
    if (velocity <= 0.0005f) return;
    const float vel = std::clamp(velocity, kMinSynthVelocity, kMaxSynthVelocity);
    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->ensureSynthInitialized(sampleRate_);
    const InstrumentFxProfile& prof = impl_->slotProfiles[idx];
    const bool usePiano = impl_->usesDedicatedPiano(prof);
    tsf* targetSynth = impl_->targetSynthForProfile(prof);
    if (targetSynth) {
        const ExpressiveMode exprMode = resolveExpressiveMode(prof);
        const bool isStrings = (exprMode != ExpressiveMode::NONE);
        const float softRelSec = resolveExpressiveReleaseSec(exprMode, false, 0.0f);
        const float restrikeSustainSec = (usePiano && prof.sustainPedal)
            ? std::min(resolvePianoSustainReleaseSec(key, prof.sustainDurationSec), 1.10f)
            : prof.sustainDurationSec;
        releaseChannelKeyWithCustomSustain(
            targetSynth,
            liveCh,
            key,
            prof.sustainPedal,
            restrikeSustainSec,
            isStrings,
            isStrings ? 0.95f : softRelSec,
            usePiano ? nullptr : &impl_->modTracker,
            /*quickDamp=*/false,
            exprMode
        );

        auto& held = impl_->liveHeldKeys[idx];
        held.erase(std::remove(held.begin(), held.end(), key), held.end());

        float extraDelaySec = 0.0f;
        float liveGlideSemitones = 0.0f;
        int liveFlags = isStrings ? kSynthFlagTightOnset : 0;
        if (vel > 1.002f) {
            liveFlags |= kSynthFlagSuppressVelCrisp;
        }
        if (isStrings) {
            const int64_t nowFrame = impl_->renderedLiveFrames;
            const int64_t chordWin = std::max<int64_t>(64, static_cast<int64_t>(0.014 * sampleRate_));
            const int64_t legatoOffWin = static_cast<int64_t>(0.095 * sampleRate_);
            const bool sameChordWindow = (nowFrame - impl_->lastLiveChordFrame[idx]) <= chordWin;

            if (sameChordWindow) {
                ++impl_->liveChordCount[idx];
                extraDelaySec = std::clamp(impl_->liveChordCount[idx] * 0.0038f, 0.0038f, 0.010f);
            } else {
                const bool prevKeyHeld = !held.empty();
                const bool recentRelease = (nowFrame - impl_->lastLiveKeyOffFrame[idx]) <= legatoOffWin;
                if (prevKeyHeld || recentRelease) {
                    liveFlags |= kSynthFlagLegatoEntry;
                    const int prevKey = prevKeyHeld ? held.back() : impl_->lastLiveNote[idx];
                    const int diff = key - prevKey;
                    if (prevKey >= 0 && std::abs(diff) >= 1 && std::abs(diff) <= 9) {
                        const float mag = (exprMode == ExpressiveMode::CHOIR)
                            ? std::clamp(0.18f + 0.025f * static_cast<float>(std::abs(diff)), 0.20f, 0.36f)
                            : std::clamp(0.24f + 0.035f * static_cast<float>(std::abs(diff)), 0.26f, 0.45f);
                        liveGlideSemitones = (diff > 0) ? -mag : mag;
                    }
                }
                impl_->lastLiveChordFrame[idx] = nowFrame;
                impl_->liveChordCount[idx] = 0;
                impl_->lastLiveNote[idx] = key;
            }
        }
        held.push_back(key);

        triggerExpressiveChannelNoteOn(
            targetSynth,
            liveCh,
            key,
            vel,
            prof,
            liveFlags,
            extraDelaySec,
            usePiano ? nullptr : &impl_->modTracker,
            nullptr,
            liveGlideSemitones
        );
    }
}

void RealtimeMelodySynthEngine::liveNoteOff(int slot, int midiNote) {
    const int idx = (slot == 1) ? 1 : 0;
    const int liveCh = (idx == 1) ? 2 : 0;
    const int key = std::clamp(midiNote, 0, 127);
    std::lock_guard<std::mutex> lock(impl_->mutex);
    auto& held = impl_->liveHeldKeys[idx];
    held.erase(std::remove(held.begin(), held.end(), key), held.end());
    impl_->lastLiveKeyOffFrame[idx] = impl_->renderedLiveFrames;
    const InstrumentFxProfile& prof = impl_->slotProfiles[idx];
    const bool usePiano = impl_->usesDedicatedPiano(prof);
    tsf* targetSynth = impl_->targetSynthForProfile(prof);
    if (targetSynth) {
        const ExpressiveMode exprMode = resolveExpressiveMode(prof);
        const bool isStrings = (exprMode != ExpressiveMode::NONE);
        const float sustainSec = (usePiano && prof.sustainPedal)
            ? resolvePianoSustainReleaseSec(key, prof.sustainDurationSec)
            : prof.sustainDurationSec;
        releaseChannelKeyWithCustomSustain(
            targetSynth,
            liveCh,
            key,
            prof.sustainPedal,
            sustainSec,
            isStrings,
            resolveExpressiveReleaseSec(exprMode, false, 0.0f),
            usePiano ? nullptr : &impl_->modTracker,
            /*quickDamp=*/false,
            exprMode
        );
    }
}

void RealtimeMelodySynthEngine::allNotesOff() {
    std::lock_guard<std::mutex> lock(impl_->mutex);
    if (impl_->synth) {
        for (int ch = 0; ch < 4; ++ch) {
            const int slotIdx = (ch >= 2) ? 1 : 0;
            if (isExpressiveSustaining(impl_->slotProfiles[slotIdx])) {
                dampChannelVoicesQuick(impl_->synth, ch, 0.48f, &impl_->modTracker);
            } else {
                tsf_channel_note_off_all(impl_->synth, ch);
                impl_->modTracker.resetChannel(ch);
            }
        }
    }
    if (impl_->pianoSynth) {
        for (int ch = 0; ch < 4; ++ch) {
            dampChannelVoicesQuick(impl_->pianoSynth, ch, 0.24f, nullptr);
        }
    }
    impl_->activeSeqNotes.clear();
    impl_->liveHeldKeys[0].clear();
    impl_->liveHeldKeys[1].clear();
    impl_->lastLiveChordFrame[0] = -1000000;
    impl_->lastLiveChordFrame[1] = -1000000;
    impl_->lastLiveKeyOffFrame[0] = -1000000;
    impl_->lastLiveKeyOffFrame[1] = -1000000;
    impl_->liveChordCount[0] = 0;
    impl_->liveChordCount[1] = 0;
}

void RealtimeMelodySynthEngine::setSequence(
    const std::vector<SynthNoteSpec>& notes,
    int64_t totalLengthFrames,
    bool loopEnabled
) {
    std::vector<SynthNoteSpec> sorted = notes;
    std::sort(sorted.begin(), sorted.end(), [](const SynthNoteSpec& a, const SynthNoteSpec& b) {
        if (a.startFrame != b.startFrame) return a.startFrame < b.startFrame;
        return a.midiNote < b.midiNote;
    });

    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->rawSeqNotes = std::move(sorted);
    impl_->rebuildShapedSequence(sampleRate_);
    impl_->loopLengthFrames = std::max<int64_t>(0, totalLengthFrames);
    impl_->loopEnabled = loopEnabled;

    const int64_t curFrame = transportFrame_.load(std::memory_order_relaxed);
    const bool isCurrentlyPlaying = transportPlaying_.load(std::memory_order_relaxed);
    impl_->nextSeqIndex = 0;
    while (impl_->nextSeqIndex < impl_->seqNotes.size() &&
           impl_->seqNotes[impl_->nextSeqIndex].startFrame < curFrame &&
           (isCurrentlyPlaying || impl_->seqNotes[impl_->nextSeqIndex].nominalStartFrame < curFrame)) {
        ++impl_->nextSeqIndex;
    }
    if (!isCurrentlyPlaying) {
        impl_->pendingSeekCatchup = true;
    }
}

void RealtimeMelodySynthEngine::setMetronome(
    bool enabled,
    float bpm,
    int numerator,
    int denominator,
    const std::vector<int64_t>& pulseFrames,
    const std::vector<int>& pulseAccents
) {
    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->metronomeEnabled = enabled;
    impl_->bpm = std::clamp(bpm, 30.0f, 260.0f);
    impl_->timeSigNumerator = std::clamp(numerator, 1, 16);
    impl_->timeSigDenominator = (denominator == 2 || denominator == 8 || denominator == 16) ? denominator : 4;
    impl_->metroPulseFrames = pulseFrames;
    impl_->metroPulseAccents = pulseAccents;
    const int64_t curFrame = transportFrame_.load(std::memory_order_relaxed);
    impl_->reindexMetronomeForFrame(curFrame);
    if (!enabled) {
        impl_->clickPosSamples = -1;
    }
}

void RealtimeMelodySynthEngine::setTransportPlaying(bool playing, int64_t startFrame) {
    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->ensureSynthInitialized(sampleRate_);
    const int64_t clampedStart = std::max<int64_t>(0, startFrame);
    transportFrame_.store(clampedStart, std::memory_order_relaxed);
    transportPlaying_.store(playing, std::memory_order_relaxed);
    impl_->clickPosSamples = -1;
    impl_->reindexForFrame(clampedStart);
}

void RealtimeMelodySynthEngine::seekTransport(int64_t frame) {
    std::lock_guard<std::mutex> lock(impl_->mutex);
    const int64_t clamped = std::max<int64_t>(0, frame);
    transportFrame_.store(clamped, std::memory_order_relaxed);
    impl_->clickPosSamples = -1;
    impl_->reindexForFrame(clamped);
}

void RealtimeMelodySynthEngine::renderInterleavedStereo(float* outInterleavedLR, int numFrames) {
    if (!outInterleavedLR || numFrames <= 0) return;

    std::lock_guard<std::mutex> lock(impl_->mutex);
    impl_->ensureSynthInitialized(sampleRate_);
    if (!impl_->synth && !impl_->pianoSynth) {
        std::memset(outInterleavedLR, 0, sizeof(float) * static_cast<size_t>(numFrames) * 2);
        return;
    }

    constexpr int kSubChunk = 64;
    float pianoChunk[kSubChunk * 2];
    int offset = 0;
    const int clickDuration = std::max(64, static_cast<int>(0.022f * sampleRate_)); // 22ms woodblock

    while (offset < numFrames) {
        const int step = std::min(kSubChunk, numFrames - offset);
        float* chunkPtr = outInterleavedLR + offset * 2;

        if (transportPlaying_.load(std::memory_order_relaxed)) {
            int64_t curFrame = transportFrame_.load(std::memory_order_relaxed);
            const int64_t endFrame = curFrame + step;

            // 1. Trigger note-offs & `fp` (fortepiano) post-attack ducking inside [curFrame, endFrame)
            for (auto it = impl_->activeSeqNotes.begin(); it != impl_->activeSeqNotes.end();) {
                if (it->offFrame <= endFrame) {
                    const int slotIdx = (it->channel == 3) ? 1 : 0;
                    tsf* noteSynth = it->usesPianoSynth ? impl_->pianoSynth : impl_->synth;
                    releaseExpressiveSeqNote(
                        noteSynth,
                        *it,
                        impl_->slotProfiles[slotIdx],
                        it->usesPianoSynth,
                        it->usesPianoSynth ? nullptr : &impl_->modTracker
                    );
                    it = impl_->activeSeqNotes.erase(it);
                } else {
                    if (it->fpDuckRemainingDb > 0.01f && endFrame > it->fpDuckStartFrame) {
                        const float stepDb = std::min(
                            it->fpDuckRemainingDb,
                            160.0f * (static_cast<float>(step) / static_cast<float>(sampleRate_))
                        );
                        tsf* noteSynth = it->usesPianoSynth ? impl_->pianoSynth : impl_->synth;
                        applyFortepianoVoiceAttenuation(
                            noteSynth,
                            it->channel,
                            it->midiNote,
                            it->hasPlayIndex,
                            it->playIndex,
                            stepDb
                        );
                        it->fpDuckRemainingDb -= stepDb;
                    }
                    ++it;
                }
            }

            // 2. Trigger note-ons starting inside [curFrame, endFrame)
            while (impl_->nextSeqIndex < impl_->seqNotes.size()) {
                const ScheduledSeqNote& ev = impl_->seqNotes[impl_->nextSeqIndex];
                if (ev.startFrame >= endFrame) break;
                const bool canTriggerPreRolledCatchup =
                    impl_->pendingSeekCatchup && ev.startFrame < curFrame && ev.nominalStartFrame >= curFrame;
                if (ev.startFrame >= curFrame || canTriggerPreRolledCatchup) {
                    const int slotIdx = (ev.slot == 1) ? 1 : 0;
                    const int seqCh = (slotIdx == 1) ? 3 : 1;
                    const int key = std::clamp(ev.midiNote, 0, 127);
                    const float vel = std::clamp(ev.velocity, kMinSynthVelocity, kMaxSynthVelocity);
                    const InstrumentFxProfile& prof = impl_->slotProfiles[slotIdx];
                    const bool isStrings = isExpressiveSustaining(prof);
                    const bool usePiano = impl_->usesDedicatedPiano(prof);
                    tsf* targetSynth = impl_->targetSynthForProfile(prof);
                    const int triggerFlags = canTriggerPreRolledCatchup
                        ? (ev.flags | kSynthFlagTightOnset)
                        : ev.flags;
                    if (targetSynth) {
                        if (!isStrings) {
                            const float restrikeSustainSec = (usePiano && prof.sustainPedal)
                                ? std::min(resolvePianoSustainReleaseSec(key, prof.sustainDurationSec), 1.10f)
                                : prof.sustainDurationSec;
                            releaseChannelKeyWithCustomSustain(
                                targetSynth,
                                seqCh,
                                key,
                                prof.sustainPedal,
                                restrikeSustainSec,
                                /*isStrings=*/false,
                                0.0f
                            );
                        }
                        unsigned int spawnedPlayIdx = 0;
                        const bool spawnedOk = triggerExpressiveChannelNoteOn(
                            targetSynth,
                            seqCh,
                            key,
                            vel,
                            prof,
                            triggerFlags,
                            0.0f,
                            usePiano ? nullptr : &impl_->modTracker,
                            &spawnedPlayIdx,
                            ev.glideFromSemitones
                        );
                        const bool isFp = (triggerFlags & kSynthFlagFortepianoDuck) != 0;
                        const int64_t scheduledOff = ev.startFrame + std::max<int64_t>(256, ev.durationFrames);
                        impl_->activeSeqNotes.push_back(ActiveSeqNote{
                            seqCh,
                            key,
                            std::max<int64_t>(curFrame + 256, scheduledOff),
                            triggerFlags,
                            std::max<int64_t>(curFrame, ev.startFrame) + static_cast<int64_t>(0.065 * sampleRate_),
                            isFp ? 9.5f : 0.0f,
                            spawnedOk,
                            spawnedPlayIdx,
                            usePiano
                        });
                    }
                }
                ++impl_->nextSeqIndex;
            }
            impl_->pendingSeekCatchup = false;

            // 3. Check sample-accurate metronome beat boundary (follows full Tempo Map: rit., accel., Fermata, N/D!)
            if (impl_->metronomeEnabled) {
                if (!impl_->metroPulseFrames.empty()) {
                    bool triggeredFromSchedule = false;
                    while (impl_->nextMetroIndex < impl_->metroPulseFrames.size()) {
                        const int64_t pf = impl_->metroPulseFrames[impl_->nextMetroIndex];
                        if (pf >= endFrame) break;
                        if (pf >= curFrame) {
                            const int accent = (impl_->nextMetroIndex < impl_->metroPulseAccents.size())
                                ? impl_->metroPulseAccents[impl_->nextMetroIndex]
                                : 0;
                            impl_->clickPosSamples = 0;
                            impl_->clickTotalSamples = clickDuration;
                            impl_->clickFreqHz = (accent >= 2) ? 1240.0f : ((accent == 1) ? 1020.0f : 860.0f);
                            impl_->clickGain = (accent >= 2) ? 0.34f : ((accent == 1) ? 0.26f : 0.19f);
                            triggeredFromSchedule = true;
                        }
                        ++impl_->nextMetroIndex;
                    }
                    // Fallback beyond pre-allocated bars when live-recording continuously
                    const int64_t lastScheduledFrame = impl_->metroPulseFrames.back();
                    if (!triggeredFromSchedule && curFrame > lastScheduledFrame) {
                        const double quarterFrames = (60.0 / static_cast<double>(impl_->bpm)) * sampleRate_;
                        const double framesPerPulse =
                            quarterFrames * (4.0 / static_cast<double>(impl_->timeSigDenominator));
                        if (framesPerPulse > 80.0) {
                            const double rel0 = static_cast<double>(curFrame - lastScheduledFrame);
                            const double rel1 = static_cast<double>(endFrame - 1 - lastScheduledFrame);
                            const int64_t pBefore = static_cast<int64_t>(std::floor(rel0 / framesPerPulse));
                            const int64_t pAfter = static_cast<int64_t>(std::floor(rel1 / framesPerPulse));
                            if (pAfter > pBefore) {
                                const size_t basePulses = impl_->metroPulseFrames.size() - 1;
                                const int pulseInBar =
                                    static_cast<int>((basePulses + static_cast<size_t>(pAfter)) % impl_->timeSigNumerator);
                                const bool isDownbeat = (pulseInBar == 0);
                                const bool isCompoundSubAccent = !isDownbeat &&
                                    impl_->timeSigDenominator == 8 &&
                                    impl_->timeSigNumerator >= 6 &&
                                    (impl_->timeSigNumerator % 3 == 0) &&
                                    (pulseInBar % 3 == 0);
                                impl_->clickPosSamples = 0;
                                impl_->clickTotalSamples = clickDuration;
                                impl_->clickFreqHz = isDownbeat ? 1240.0f : (isCompoundSubAccent ? 1020.0f : 860.0f);
                                impl_->clickGain = isDownbeat ? 0.34f : (isCompoundSubAccent ? 0.26f : 0.19f);
                            }
                        }
                    }
                } else {
                    const double quarterFrames = (60.0 / static_cast<double>(impl_->bpm)) * sampleRate_;
                    const double framesPerPulse =
                        quarterFrames * (4.0 / static_cast<double>(impl_->timeSigDenominator));
                    if (framesPerPulse > 80.0) {
                        const int64_t pulseBefore = static_cast<int64_t>(std::floor(curFrame / framesPerPulse));
                        const int64_t pulseAfter = static_cast<int64_t>(std::floor((endFrame - 1) / framesPerPulse));
                        if (curFrame == 0 || pulseAfter > pulseBefore) {
                            const int64_t pulseNum = (curFrame == 0) ? 0 : pulseAfter;
                            const int pulseInBar = static_cast<int>(pulseNum % impl_->timeSigNumerator);
                            const bool isDownbeat = (pulseInBar == 0);
                            const bool isCompoundSubAccent = !isDownbeat &&
                                impl_->timeSigDenominator == 8 &&
                                impl_->timeSigNumerator >= 6 &&
                                (impl_->timeSigNumerator % 3 == 0) &&
                                (pulseInBar % 3 == 0);
                            impl_->clickPosSamples = 0;
                            impl_->clickTotalSamples = clickDuration;
                            impl_->clickFreqHz = isDownbeat ? 1240.0f : (isCompoundSubAccent ? 1020.0f : 860.0f);
                            impl_->clickGain = isDownbeat ? 0.34f : (isCompoundSubAccent ? 0.26f : 0.19f);
                        }
                    }
                }
            }

            // Advance transport & loop/end handling
            int64_t nextTransport = endFrame;
            if (impl_->loopLengthFrames > 0 && nextTransport >= impl_->loopLengthFrames) {
                if (impl_->loopEnabled) {
                    nextTransport = 0;
                    impl_->reindexForFrame(0);
                } else if (!impl_->metronomeEnabled) {
                    // Stop cleanly at end of score when not live-recording with metronome,
                    // letting Strings & sustained voices bloom through their natural soft release.
                    transportPlaying_.store(false, std::memory_order_relaxed);
                    nextTransport = 0;
                    for (const auto& active : impl_->activeSeqNotes) {
                        const int slotIdx = (active.channel == 3) ? 1 : 0;
                        tsf* noteSynth = active.usesPianoSynth ? impl_->pianoSynth : impl_->synth;
                        releaseExpressiveSeqNote(
                            noteSynth,
                            active,
                            impl_->slotProfiles[slotIdx],
                            active.usesPianoSynth,
                            active.usesPianoSynth ? nullptr : &impl_->modTracker
                        );
                    }
                    impl_->activeSeqNotes.clear();
                    impl_->nextSeqIndex = 0;
                    impl_->clickPosSamples = -1;
                    impl_->reindexMetronomeForFrame(0);
                }
            }
            transportFrame_.store(nextTransport, std::memory_order_relaxed);
        }

        // Render polyphonic SoundFont voices for this sub-chunk (base bank + dedicated Grand Piano)
        if (impl_->synth) {
            impl_->modTracker.processSubChunk(impl_->synth, step);
            tsf_render_float(impl_->synth, chunkPtr, step, 0);
            sweepSilentVoices(impl_->synth);
        } else {
            std::memset(chunkPtr, 0, sizeof(float) * static_cast<size_t>(step) * 2);
        }
        if (impl_->pianoSynth) {
            tsf_render_float(impl_->pianoSynth, pianoChunk, step, 0);
            sweepSilentVoices(impl_->pianoSynth);
            impl_->pianoAcoustics.processInPlace(pianoChunk, step, impl_->slotProfiles[0].reverbSend);
            for (int i = 0; i < step * 2; ++i) {
                chunkPtr[i] += pianoChunk[i];
            }
        }
        impl_->renderedLiveFrames += step;

        // Mix crisp woodblock metronome click if active (post-dry, pre-limiter)
        if (impl_->clickPosSamples >= 0 && impl_->clickPosSamples < impl_->clickTotalSamples) {
            for (int i = 0; i < step && impl_->clickPosSamples < impl_->clickTotalSamples; ++i) {
                const float t = static_cast<float>(impl_->clickPosSamples) / static_cast<float>(sampleRate_);
                const float env = std::exp(-t * 175.0f);
                const float clickSample = std::sin(kTwoPi * impl_->clickFreqHz * t) * env * impl_->clickGain;
                chunkPtr[i * 2] += clickSample;
                chunkPtr[i * 2 + 1] += clickSample;
                ++impl_->clickPosSamples;
            }
            if (impl_->clickPosSamples >= impl_->clickTotalSamples) {
                impl_->clickPosSamples = -1;
            }
        }

        offset += step;
    }

    // Apply Studio Stereo Chorus + Concert Reverb + Polyphonic Ceiling Protection
    const float maxChorus = std::max(impl_->slotProfiles[0].chorusDepth, impl_->slotProfiles[1].chorusDepth);
    impl_->fxRack.processInPlace(
        outInterleavedLR,
        numFrames,
        impl_->slotProfiles[0].reverbSend,
        maxChorus,
        /*applySafetyLimiter=*/true
    );
}

// ============================================================================
// Offline Studio WAV Renderer
// ============================================================================

bool renderMelodySequenceToWav(
    const InstrumentFxProfile& primaryProfile,
    const InstrumentFxProfile& secondaryProfile,
    const std::vector<SynthNoteSpec>& notes,
    int64_t sequenceDurationFrames,
    int outputSampleRate,
    const std::string& outWavPath,
    const ProgressCallback& onProgress,
    std::string* errMsg
) {
    if (notes.empty()) {
        if (errMsg) *errMsg = "乐谱为空，请先输入音符";
        return false;
    }

    tsf* synth = cloneSharedSoundFontInstance();
    tsf* pianoSynth = cloneSharedPianoSoundFontInstance();
    if (!synth && !pianoSynth) {
        if (errMsg) *errMsg = "乐器音源尚未加载完成";
        return false;
    }

    const int sr = std::max(22050, outputSampleRate);
    if (synth) {
        configureTsfInstance(synth, sr, primaryProfile, secondaryProfile, /*isDedicatedPiano=*/false);
    }
    if (pianoSynth) {
        configureTsfInstance(pianoSynth, sr, primaryProfile, secondaryProfile, /*isDedicatedPiano=*/true);
    }
    StudioStereoFxRack fxRack(sr);
    PianoAcousticsStage pianoAcoustics(sr);
    StringsVoiceModTracker modTracker;
    bool hasSlot1Notes = false;
    for (const auto& n : notes) {
        if (n.slot == 1) {
            hasSlot1Notes = true;
            break;
        }
    }
    const bool primaryUsesPiano = isGrandPianoProfile(primaryProfile);
    const bool secondaryUsesPiano = hasSlot1Notes && isGrandPianoProfile(secondaryProfile);
    if ((primaryUsesPiano || secondaryUsesPiano) && !pianoSynth) {
        if (synth) tsf_close(synth);
        if (errMsg) *errMsg = "三角钢琴音源未就绪: " + getGrandPianoLoadStatus();
        return false;
    }
    const float chorusMix = hasSlot1Notes
        ? std::max(primaryProfile.chorusDepth, secondaryProfile.chorusDepth)
        : primaryProfile.chorusDepth;

    std::vector<ScheduledSeqNote> sorted = buildShapedSynthSequence(
        notes,
        primaryProfile,
        secondaryProfile,
        sr
    );

    int64_t maxNoteEnd = sequenceDurationFrames;
    for (const auto& n : sorted) {
        maxNoteEnd = std::max(maxNoteEnd, n.startFrame + std::max<int64_t>(256, n.durationFrames));
    }

    // Add natural studio release + custom sustain + reverb tail so final chord blooms naturally
    float maxSustainTailSec = (primaryUsesPiano || secondaryUsesPiano) ? 3.8f : 1.6f;
    if (primaryProfile.sustainPedal) {
        const float pTail = primaryUsesPiano
            ? resolvePianoSustainReleaseSec(36, primaryProfile.sustainDurationSec) + 0.90f
            : primaryProfile.sustainDurationSec + 0.65f;
        maxSustainTailSec = std::max(maxSustainTailSec, pTail);
    }
    if (hasSlot1Notes && secondaryProfile.sustainPedal) {
        const float sTail = secondaryUsesPiano
            ? resolvePianoSustainReleaseSec(36, secondaryProfile.sustainDurationSec) + 0.90f
            : secondaryProfile.sustainDurationSec + 0.65f;
        maxSustainTailSec = std::max(maxSustainTailSec, sTail);
    }
    maxSustainTailSec = std::clamp(maxSustainTailSec, 1.6f, 12.0f);
    const int64_t tailFrames = static_cast<int64_t>(sr * maxSustainTailSec);
    const int64_t totalFrames = std::max<int64_t>(sr / 2, maxNoteEnd + tailFrames);

    PlanarAudioBuffer outBuf;
    outBuf.sampleRate = sr;
    outBuf.channels.resize(2);
    outBuf.channels[0].assign(static_cast<size_t>(totalFrames), 0.0f);
    outBuf.channels[1].assign(static_cast<size_t>(totalFrames), 0.0f);

    std::vector<ActiveSeqNote> activeNotes;
    size_t nextIdx = 0;

    constexpr int kBlock = 64;
    std::vector<float> interleaved(kBlock * 2, 0.0f);
    std::vector<float> pianoInterleaved(kBlock * 2, 0.0f);

    int64_t cursor = 0;
    int progressTick = 0;
    while (cursor < totalFrames) {
        if (++progressTick % 256 == 0 && onProgress) {
            float p = 0.05f + 0.75f * (static_cast<float>(cursor) / static_cast<float>(totalFrames));
            if (!onProgress(p)) {
                if (synth) tsf_close(synth);
                if (pianoSynth) tsf_close(pianoSynth);
                if (errMsg) *errMsg = "Cancelled";
                return false;
            }
        }

        const int step = static_cast<int>(std::min<int64_t>(kBlock, totalFrames - cursor));
        const int64_t endFrame = cursor + step;

        for (auto it = activeNotes.begin(); it != activeNotes.end();) {
            if (it->offFrame <= endFrame) {
                const InstrumentFxProfile& prof = (it->channel == 3) ? secondaryProfile : primaryProfile;
                tsf* noteSynth = it->usesPianoSynth ? pianoSynth : synth;
                releaseExpressiveSeqNote(
                    noteSynth,
                    *it,
                    prof,
                    it->usesPianoSynth,
                    it->usesPianoSynth ? nullptr : &modTracker
                );
                it = activeNotes.erase(it);
            } else {
                if (it->fpDuckRemainingDb > 0.01f && endFrame > it->fpDuckStartFrame) {
                    const float stepDb = std::min(
                        it->fpDuckRemainingDb,
                        160.0f * (static_cast<float>(step) / static_cast<float>(sr))
                    );
                    tsf* noteSynth = it->usesPianoSynth ? pianoSynth : synth;
                    applyFortepianoVoiceAttenuation(
                        noteSynth,
                        it->channel,
                        it->midiNote,
                        it->hasPlayIndex,
                        it->playIndex,
                        stepDb
                    );
                    it->fpDuckRemainingDb -= stepDb;
                }
                ++it;
            }
        }

        while (nextIdx < sorted.size()) {
            const ScheduledSeqNote& ev = sorted[nextIdx];
            if (ev.startFrame >= endFrame) break;
            if (ev.startFrame >= cursor) {
                const bool isSlot1 = (ev.slot == 1);
                const int seqCh = isSlot1 ? 3 : 1;
                const InstrumentFxProfile& prof = isSlot1 ? secondaryProfile : primaryProfile;
                const int key = std::clamp(ev.midiNote, 0, 127);
                const float vel = std::clamp(ev.velocity, kMinSynthVelocity, kMaxSynthVelocity);
                const bool isStrings = isExpressiveSustaining(prof);
                const bool usePiano = isGrandPianoProfile(prof);
                tsf* targetSynth = usePiano ? pianoSynth : synth;
                if (targetSynth) {
                    if (!isStrings) {
                        const float restrikeSustainSec = (usePiano && prof.sustainPedal)
                            ? std::min(resolvePianoSustainReleaseSec(key, prof.sustainDurationSec), 1.10f)
                            : prof.sustainDurationSec;
                        releaseChannelKeyWithCustomSustain(
                            targetSynth,
                            seqCh,
                            key,
                            prof.sustainPedal,
                            restrikeSustainSec,
                            /*isStrings=*/false,
                            0.0f
                        );
                    }
                    unsigned int spawnedPlayIdx = 0;
                    const bool spawnedOk = triggerExpressiveChannelNoteOn(
                        targetSynth,
                        seqCh,
                        key,
                        vel,
                        prof,
                        ev.flags,
                        0.0f,
                        usePiano ? nullptr : &modTracker,
                        &spawnedPlayIdx,
                        ev.glideFromSemitones
                    );
                    const bool isFp = (ev.flags & kSynthFlagFortepianoDuck) != 0;
                    activeNotes.push_back(ActiveSeqNote{
                        seqCh,
                        key,
                        ev.startFrame + std::max<int64_t>(256, ev.durationFrames),
                        ev.flags,
                        ev.startFrame + static_cast<int64_t>(0.065 * sr),
                        isFp ? 9.5f : 0.0f,
                        spawnedOk,
                        spawnedPlayIdx,
                        usePiano
                    });
                }
            }
            ++nextIdx;
        }

        if (synth) {
            modTracker.processSubChunk(synth, step);
            tsf_render_float(synth, interleaved.data(), step, 0);
            sweepSilentVoices(synth);
        } else {
            std::fill(interleaved.begin(), interleaved.begin() + step * 2, 0.0f);
        }
        if (pianoSynth) {
            tsf_render_float(pianoSynth, pianoInterleaved.data(), step, 0);
            sweepSilentVoices(pianoSynth);
            pianoAcoustics.processInPlace(pianoInterleaved.data(), step, primaryProfile.reverbSend);
            for (int i = 0; i < step * 2; ++i) {
                interleaved[i] += pianoInterleaved[i];
            }
        }
        fxRack.processInPlace(
            interleaved.data(),
            step,
            primaryProfile.reverbSend,
            chorusMix,
            /*applySafetyLimiter=*/false
        );

        float* dstL = outBuf.channels[0].data() + cursor;
        float* dstR = outBuf.channels[1].data() + cursor;
        for (int i = 0; i < step; ++i) {
            dstL[i] = interleaved[i * 2];
            dstR[i] = interleaved[i * 2 + 1];
        }

        cursor += step;
    }

    if (synth) tsf_close(synth);
    if (pianoSynth) tsf_close(pianoSynth);

    // Trim excess trailing near-silence (< -68 dBFS) at the very end while keeping natural decay
    int64_t trimEnd = totalFrames;
    constexpr float kSilenceThresh = 0.0004f; // ~ -68 dBFS
    while (trimEnd > maxNoteEnd + sr / 8) {
        float aL = std::fabs(outBuf.channels[0][static_cast<size_t>(trimEnd - 1)]);
        float aR = std::fabs(outBuf.channels[1][static_cast<size_t>(trimEnd - 1)]);
        if (std::max(aL, aR) > kSilenceThresh) break;
        --trimEnd;
    }
    if (trimEnd < totalFrames) {
        // Apply 20ms smooth micro fade-out on tail end
        const int64_t fadeLen = std::min<int64_t>(sr / 50, trimEnd);
        for (int64_t i = 0; i < fadeLen; ++i) {
            float g = static_cast<float>(fadeLen - 1 - i) / static_cast<float>(fadeLen);
            size_t idx = static_cast<size_t>(trimEnd - fadeLen + i);
            outBuf.channels[0][idx] *= g;
            outBuf.channels[1][idx] *= g;
        }
        outBuf.channels[0].resize(static_cast<size_t>(trimEnd));
        outBuf.channels[1].resize(static_cast<size_t>(trimEnd));
    }

    // Studio true-peak ceiling protection (-0.2 dBTP)
    BoostResult limRes = boostVolumeTransparent(
        outBuf,
        0.0f,
        -0.2f,
        [&](float p) -> bool {
            return onProgress ? onProgress(0.80f + p * 0.14f) : true;
        }
    );
    if (!limRes.ok) {
        if (errMsg) *errMsg = "Cancelled";
        return false;
    }

    if (!writeWavFile(outWavPath, outBuf, false, errMsg)) {
        return false;
    }
    if (onProgress) onProgress(1.0f);
    return true;
}

} // namespace soundtracker
