package com.teamcarol.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.res.ResourcesCompat
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The song card that goes onto the stream: jacket, difficulty, ST/DX, title and level. Same card as the
 * "간단" song card of the web's shorts (web/src/lib/shorts/card.ts, from the Figma mai-log card); the numbers
 * below are that card's, in its 1048-wide units, and are scaled to the width asked for.
 *
 * The colours are those of a picture laid over video, not of the app's UI, so they live here like the web
 * card's do in card.ts (difficulty colours are the design system's game tokens).
 */
object SongCard {

  enum class Difficulty(val key: String, val label: String, val color: Int) {
    BASIC("basic", "BASIC", 0xFF16A34A.toInt()),
    ADVANCED("advanced", "ADVANCED", 0xFFEA580C.toInt()),
    EXPERT("expert", "EXPERT", 0xFFDC2626.toInt()),
    MASTER("master", "MASTER", 0xFF9333EA.toInt()),
    REMASTER("remaster", "Re:MASTER", 0xFFC084FC.toInt()),
  }

  enum class Kind(val label: String) { ST("ST"), DX("DX") }

  /** what the card shows; anything not known is left off the card */
  data class Info(val title: String, val difficulty: Difficulty?, val kind: Kind?, val level: String?)

  private const val WIDTH = 1048f
  private const val PAD = 20.8f
  /** the jacket is a square as tall as the rows beside it: difficulty (50) + gap + title bar (78) */
  private const val INNER = 50f + 15.6f + 78f
  private const val HEIGHT = INNER + PAD * 2
  private const val SHADOW = 5.2f
  private const val LEVEL_W = 195f
  /** cap height of Pretendard, to centre capitals and digits on a line */
  private const val CAP = 0.72f

  private val INK = 0xFF2B2B2B.toInt()
  private val TITLE_BAR = 0xFF4D4D4D.toInt()
  private val MASTER_EDGE = 0xFF934ADA.toInt()
  private val MASTER_BG = 0xFFCB9FF4.toInt()

  /** height of the bitmap [render] makes for a card [widthPx] wide */
  fun heightFor(widthPx: Int): Int = ceil((HEIGHT + SHADOW) * widthPx / WIDTH).toInt().coerceAtLeast(1)

  fun render(app: Context, info: Info, jacket: Bitmap?, widthPx: Int): Bitmap {
    val width = widthPx.coerceAtLeast(64)
    val bitmap = Bitmap.createBitmap(width, heightFor(width), Bitmap.Config.ARGB_8888)
    val c = Canvas(bitmap)
    c.scale(width / WIDTH, width / WIDTH)

    val bold = runCatching { ResourcesCompat.getFont(app, R.font.pretendard_bold) }.getOrNull() ?: Typeface.DEFAULT_BOLD
    val regular = runCatching { ResourcesCompat.getFont(app, R.font.pretendard_regular) }.getOrNull() ?: Typeface.DEFAULT

    // MASTER keeps the exact Figma pair; the other difficulties get the same tint of their game colour
    val master = info.difficulty == null || info.difficulty == Difficulty.MASTER
    val edge = if (master) MASTER_EDGE else info.difficulty!!.color
    val bg = if (master) MASTER_BG else mix(info.difficulty!!.color, Color.WHITE, 0.55f)
    val shade = mix(bg, Color.BLACK, 0.6f)
    val detailX = PAD + INNER + PAD
    // without a level the title takes the room of the level column
    val detailW = if (info.level != null) WIDTH - detailX - 5.2f - PAD - LEVEL_W - PAD else WIDTH - detailX - PAD
    val levelX = detailX + detailW + 5.2f + PAD

    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // card: hard shadow, fill, border inside
    paint.style = Paint.Style.FILL
    paint.color = Color.argb(153, 0, 0, 0)
    c.drawRoundRect(RectF(0f, SHADOW, WIDTH, SHADOW + HEIGHT), 10.4f, 10.4f, paint)
    paint.color = bg
    c.drawRoundRect(RectF(0f, 0f, WIDTH, HEIGHT), 10.4f, 10.4f, paint)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 2.6f
    paint.color = INK
    c.drawRoundRect(RectF(1.3f, 1.3f, WIDTH - 1.3f, HEIGHT - 1.3f), 9.1f, 9.1f, paint)
    paint.style = Paint.Style.FILL

    // jacket
    val box = RectF(PAD, PAD, PAD + INNER, PAD + INNER)
    c.save()
    c.clipPath(Path().apply { addRoundRect(box, 10.4f, 10.4f, Path.Direction.CW) })
    if (jacket != null && !jacket.isRecycled) {
      c.drawBitmap(jacket, null, box, paint)
    } else {
      paint.color = mix(edge, Color.WHITE, 0.4f)
      c.drawRect(box, paint)
    }
    c.restore()

    // difficulty + ST/DX
    info.difficulty?.let { outlined(c, bold, it.label, detailX, PAD + 25f, 41.6f, edge, 5.2f, shade, 3.9f, center = false) }
    info.kind?.let { kind ->
      paint.color = Color.WHITE
      c.drawRoundRect(RectF(detailX + detailW - 96f, PAD + 3f, detailX + detailW, PAD + 47f), 22f, 22f, paint)
      val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = bold
        textSize = 28f
        color = INK
        textAlign = Paint.Align.CENTER
      }
      c.drawText(kind.label, detailX + detailW - 48f, PAD + 25f + 28f * CAP / 2f, text)
    }

    // title: as large as fits, down to 26, then cut with an ellipsis
    val titleY = PAD + 65.6f
    paint.color = TITLE_BAR
    c.drawRoundRect(RectF(detailX, titleY, detailX + detailW, titleY + 78f), 15.6f, 15.6f, paint)
    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      typeface = regular
      color = Color.WHITE
      textSize = 36.4f
    }
    val room = detailW - PAD * 2
    val wide = titlePaint.measureText(info.title)
    if (wide > room) titlePaint.textSize = (36.4f * room / wide).coerceAtLeast(26f)
    val shown = TextUtils.ellipsize(info.title, titlePaint, room, TextUtils.TruncateAt.END).toString()
    val m = titlePaint.fontMetrics
    c.drawText(shown, detailX + PAD, titleY + 39f + 1f - (m.ascent + m.descent) / 2f, titlePaint)

    // level behind a dashed divider
    info.level?.let { level ->
      val dashes = 4
      val dashH = (INNER - 14f * (dashes - 1)) / dashes
      paint.color = Color.argb(102, 43, 43, 43)
      for (i in 0 until dashes) {
        val top = PAD + i * (dashH + 14f)
        c.drawRoundRect(RectF(levelX, top, levelX + 10.4f, top + dashH), 5.2f, 5.2f, paint)
      }
      val levelRoom = LEVEL_W - 10.4f - 26f
      val measure = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = bold
        textSize = 72.8f
      }
      val full = measure.measureText(level) + 6.2f * 2
      val size = min(72.8f, 72.8f * (levelRoom - 12f) / full.coerceAtLeast(1f))
      outlined(c, bold, level, levelX + 10.4f + 26f + levelRoom / 2f, PAD + INNER / 2f, size, edge, 6.2f * size / 72.8f, shade, 3.9f, center = true)
    }
    return bitmap
  }

  /** white capitals with a coloured outline and a hard shadow below; [cy] is the middle of the capitals */
  private fun outlined(
    c: Canvas,
    face: Typeface,
    text: String,
    x: Float,
    cy: Float,
    size: Float,
    stroke: Int,
    width: Float,
    shadow: Int,
    drop: Float,
    center: Boolean,
  ) {
    val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      typeface = face
      textSize = size
      strokeJoin = Paint.Join.ROUND
      strokeWidth = width * 2
    }
    val left = if (center) x - p.measureText(text) / 2f else x
    val y = cy + size * CAP / 2f
    p.style = Paint.Style.FILL_AND_STROKE
    p.color = shadow
    c.drawText(text, left, y + drop, p)
    p.color = stroke
    c.drawText(text, left, y, p)
    p.style = Paint.Style.FILL
    p.color = Color.WHITE
    c.drawText(text, left, y, p)
  }

  private fun mix(a: Int, b: Int, t: Float): Int {
    fun part(x: Int, y: Int) = (x + (y - x) * t).roundToInt().coerceIn(0, 255)
    return Color.rgb(part(Color.red(a), Color.red(b)), part(Color.green(a), Color.green(b)), part(Color.blue(a), Color.blue(b)))
  }

  // ------------------------------------------------------------------ what is known about each song

  /** jacket file and levels of every song, from assets/song_cards.tsv (tools/build-song-data.mjs) */
  class Table(lines: List<String>) {
    private class Row(val image: String?, val st: List<String?>, val dx: List<String?>)

    private val rows = HashMap<String, Row>()
    private val byKey = HashMap<String, Row>()

    init {
      for (line in lines) {
        val f = line.split('\t')
        if (f.size < 4 || f[0].isEmpty()) continue
        val row = Row(f[1].ifEmpty { null }, levels(f[2]), levels(f[3]))
        rows[f[0]] = row
        val key = SongSpotter.TitleIndex.normalize(f[0])
        if (key.isNotEmpty() && key !in byKey) byKey[key] = row
      }
    }

    val size: Int get() = rows.size

    private fun levels(field: String): List<String?> {
      val parts = field.split(',')
      return List(Difficulty.entries.size) { i -> parts.getOrNull(i)?.ifEmpty { null } }
    }

    private fun row(title: String): Row? = rows[title] ?: byKey[SongSpotter.TitleIndex.normalize(title)]

    /** file name (without .png) of the jacket, when the song is known */
    fun image(title: String): String? = row(title)?.image

    /**
     * Chart type and level for [title] at [difficulty]. A song with both a standard and a DX chart is told
     * apart by the level read off the screen ([seenLevel], like "14" or "13+"); when that does not settle it,
     * only what both charts agree on is given.
     */
    fun info(title: String, difficulty: Difficulty?, seenLevel: String?): Info {
      val row = row(title) ?: return Info(title, difficulty, null, null)
      val onlySt = row.dx.all { it == null } && row.st.any { it != null }
      val onlyDx = row.st.all { it == null } && row.dx.any { it != null }
      val only = if (onlySt) Kind.ST else if (onlyDx) Kind.DX else null
      if (difficulty == null) return Info(title, null, only, null)
      val st = row.st[difficulty.ordinal]
      val dx = row.dx[difficulty.ordinal]
      return when {
        st != null && dx == null -> Info(title, difficulty, only ?: Kind.ST, st)
        dx != null && st == null -> Info(title, difficulty, only ?: Kind.DX, dx)
        st == null -> Info(title, difficulty, only, null)
        st == dx -> Info(title, difficulty, null, st)
        seenLevel != null && same(seenLevel, st) && !same(seenLevel, dx) -> Info(title, difficulty, Kind.ST, st)
        seenLevel != null && same(seenLevel, dx) && !same(seenLevel, st) -> Info(title, difficulty, Kind.DX, dx)
        else -> Info(title, difficulty, null, null)
      }
    }

    /** the small "+" is easily missed by the reader, so a read without it also fits a level with it */
    private fun same(seen: String, level: String?): Boolean =
      level != null && (seen == level || (!seen.endsWith("+") && seen == level.removeSuffix("+")))
  }
}
