package com.teamcarol.live

import com.pedro.encoder.input.audio.CustomAudioEffect
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Tames the arcade button clicks picked up by the lapel mic.
 *
 * Clicks share frequencies with the game music, so an EQ can't separate them. What sets them apart
 * is that they are short peaks far above the surrounding sound. This pulls down only peaks that
 * rise more than [Params.marginDb] over the *median* loudness of the last second (a median ignores
 * click trains and follows song changes), then [Params.makeupDb] lifts everything so the game sound
 * ends up louder next to the clicks.
 *
 *  - lookahead: the detector sees samples [LOOKAHEAD_MS] before they are played and holds the peak
 *    for that long, so the gain is already down when a click reaches the output
 *  - stereo-linked, soft knee, brickwall [Params.ceilingDb] so the makeup never clips
 *  - [Params.floorDb]: nothing below floor + margin is touched (room noise, talking between songs)
 *
 * Runs on RootEncoder's microphone thread for every buffer, so it allocates nothing per call.
 * tools/click-limiter.mjs is a line-by-line port of the processing at one fixed level, used to tune the
 * [Level] presets on real recordings; change both together. Changing the level while it runs ([setLevel])
 * is only here: the numbers of each level are the same as when it is fixed.
 */
class ClickLimiter(private val sampleRate: Int, private val channels: Int, level: Level) : CustomAudioEffect() {

  data class Params(
    /** how far above the 1 s median a peak may go before it is pressed */
    val marginDb: Float,
    val ratio: Float,
    val makeupDb: Float,
    val kneeDb: Float = 6f,
    val floorDb: Float = -36f,
    val releaseMs: Float = 15f,
    val ceilingDb: Float = -1f,
  )

  /**
   * Tuned on a 58 min maimai stream (DJI Mic Mini on the collar): game sound peaks ~8 dB over the
   * 1 s median, clicks ~24 dB over it, nearly nothing in between. 약 leaves clicks ~16 dB over,
   * 강 ~12 dB, while the game sound comes up by the makeup.
   */
  enum class Level(val label: String, val params: Params?) {
    OFF("끔", null),
    LIGHT("약", Params(marginDb = 12f, ratio = 3f, makeupDb = 5f)),
    STRONG("강", Params(marginDb = 10f, ratio = 8f, makeupDb = 9f)),
    ;

    companion object {
      fun of(name: String?) = entries.firstOrNull { it.name == name } ?: OFF
    }
  }

  /** everything that follows from the level, swapped as a whole so the mic thread never sees half a change */
  private class Tuning(sampleRate: Int, p: Params) {
    val marginDb = p.marginDb
    val kneeDb = p.kneeDb
    val floorDb = p.floorDb
    val release = exp(-1.0 / (sampleRate * p.releaseMs / 1000.0)).toFloat()
    val makeup = 10f.pow(p.makeupDb / 20f)
    val ceiling = 10f.pow(p.ceilingDb / 20f)
    val slope = 1f / p.ratio - 1f
  }

  @Volatile private var tuning = Tuning(sampleRate, level.params ?: BYPASS)

  /**
   * False until a level other than 끔 is asked for: until then buffers pass untouched, exactly as without a
   * limiter. Once on it stays in the path (끔 then means "press nothing"), so later changes do not shift the
   * sound by the lookahead again.
   */
  @Volatile private var engaged = level.params != null

  /** Changes the strength while the microphone runs (the live screen's 조정). Safe from any thread. */
  fun setLevel(level: Level) {
    tuning = Tuning(sampleRate, level.params ?: BYPASS)
    if (level.params != null) engaged = true
  }

  private val look = max(1, sampleRate * LOOKAHEAD_MS / 1000)
  private val delay = FloatArray(look * channels)
  private val frame = FloatArray(channels)
  private var pos = 0

  private val attack = exp(-1.0 / (sampleRate * ATTACK_MS / 1000.0)).toFloat()
  /** per-sample step of the makeup towards a new level (about 30 ms), so a change does not click */
  private val makeupStep = 1f - exp(-1.0 / (sampleRate * MAKEUP_RAMP_MS / 1000.0)).toFloat()
  private var makeup = tuning.makeup

  // median loudness of the last second, from 10 ms RMS blocks
  private val blockFrames = max(1, sampleRate * BLOCK_MS / 1000)
  private val history = FloatArray(HISTORY_BLOCKS) { tuning.floorDb }
  private val sorted = FloatArray(HISTORY_BLOCKS)
  private var historyPos = 0
  private var blockSum = 0.0
  private var blockCount = 0
  private var reference = tuning.floorDb

  /** detector envelope (linear peak), held for the lookahead then released */
  private var env = 0f
  private var hold = 0
  /** smoothed gain, without makeup */
  private var gain = 1f

  override fun process(pcmBuffer: ByteArray): ByteArray {
    if (!engaged) return pcmBuffer
    val t = tuning
    val release = t.release
    val ceiling = t.ceiling
    val frames = pcmBuffer.size / (2 * channels)
    for (f in 0 until frames) {
      val base = f * channels * 2
      var peak = 0f
      for (c in 0 until channels) {
        val i = base + c * 2
        val s = ((pcmBuffer[i + 1].toInt() shl 8) or (pcmBuffer[i].toInt() and 0xff)).toShort() / 32768f
        frame[c] = s
        peak = max(peak, abs(s))
        blockSum += (s * s).toDouble()
      }
      if (++blockCount == blockFrames) endBlock(t)
      if (makeup != t.makeup) {
        makeup += (t.makeup - makeup) * makeupStep
        if (abs(makeup - t.makeup) < 1e-4f) makeup = t.makeup
      }

      if (peak >= env) {
        env = peak
        hold = look
      } else if (hold > 0) {
        hold--
      } else {
        env = peak + release * (env - peak)
      }

      val target = min(curve(t, env), if (env * makeup > ceiling) ceiling / (env * makeup) else 1f)
      gain = if (target < gain) target + attack * (gain - target) else target

      val g = gain * makeup
      for (c in 0 until channels) {
        val d = pos * channels + c
        val y = (delay[d] * g).coerceIn(-ceiling, ceiling)
        delay[d] = frame[c]
        val v = (y * 32767f).toInt()
        val i = base + c * 2
        pcmBuffer[i] = v.toByte()
        pcmBuffer[i + 1] = (v shr 8).toByte()
      }
      pos = if (pos + 1 == look) 0 else pos + 1
    }
    return pcmBuffer
  }

  private fun endBlock(t: Tuning) {
    val rms = sqrt(blockSum / (blockCount * channels))
    history[historyPos] = if (rms > 1e-6) (20.0 * log10(rms)).toFloat() else -120f
    historyPos = if (historyPos + 1 == HISTORY_BLOCKS) 0 else historyPos + 1
    history.copyInto(sorted)
    sorted.sort()
    reference = max(sorted[HISTORY_BLOCKS / 2], t.floorDb)
    blockSum = 0.0
    blockCount = 0
  }

  /** compressor gain (linear) for a detector level, soft knee around reference + margin */
  private fun curve(t: Tuning, level: Float): Float {
    if (level <= 1e-6f || t.slope == 0f) return 1f
    val over = 20f * log10(level) - (reference + t.marginDb)
    val knee = t.kneeDb
    val slope = t.slope
    val grDb = when {
      2f * over < -knee -> return 1f
      2f * abs(over) <= knee -> slope * (over + knee / 2f).pow(2) / (2f * knee)
      else -> slope * over
    }
    return dbToLin(grDb)
  }

  private fun dbToLin(db: Float) = 10f.pow(db / 20f)

  private companion object {
    /** 끔 after the limiter has been in use: nothing pressed, nothing lifted, full scale allowed */
    val BYPASS = Params(marginDb = 0f, ratio = 1f, makeupDb = 0f, ceilingDb = 0f)
    const val MAKEUP_RAMP_MS = 30
    const val LOOKAHEAD_MS = 2
    const val ATTACK_MS = 0.4
    const val BLOCK_MS = 10
    const val HISTORY_BLOCKS = 100
  }
}
