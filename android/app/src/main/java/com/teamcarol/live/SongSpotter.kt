package com.teamcarol.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Experimental: finds out which song is being played while a session runs, by reading the title off the
 * cabinet's upper monitor in the picture that is being streamed.
 *
 * Every few seconds one frame is taken from the stream ([LiveSession.grabFrame]) and the text in its upper
 * part is recognized on this phone (ML Kit, Japanese model: kana, kanji and Latin). While a song is played
 * the upper monitor shows a panel: the difficulty, under it the title in a bar, under that "ACHIEVEMENT" and
 * the percentage. Only a read that has that panel counts, and only the lines inside it are compared with the
 * list of song titles ([TitleIndex.read]); the song select screen and the player's own title plate (which is
 * often a song title) are left out that way. A title counts once two reads in a row agree. Reading is rare
 * and off the main thread, so it costs little next to encoding; taking the frame copies it out of the GPU
 * once per read.
 *
 * Everything here is wrapped so that a failure only turns the readout off: the stream must not care.
 * Driven from the main thread by [LiveSession] once a second ([tick]).
 */
object SongSpotter {

  enum class Status { OFF, LOADING_TITLES, NO_TITLES, FAILED, WATCHING }

  /** a song that was recognized, with how far into the session */
  data class Found(val atMs: Long, val title: String)

  private const val TAG = "CarolSong"
  /**
   * Song titles come from two places and are used together:
   * - a list that ships with the app (assets): every title of SEGA's public song data for the Japanese and
   *   the international version, as collected by OTOGE DB (github.com/zvuc/otoge-db). Always there.
   * - the titles in the aliases of team carol's maimai bot ({ count, aliases: [{ title, alias, … }] }),
   *   fetched once a day, which brings songs added after the app was built.
   */
  private const val TITLES_ASSET = "song_titles.txt"
  /** jacket file and levels per title, for the card on the stream (same source as the titles) */
  private const val CARDS_ASSET = "song_cards.tsv"
  private const val JACKET_DIR = "jackets"
  private const val JACKET_MAX_BYTES = 2 * 1024 * 1024
  private const val TITLES_URL = "https://maimai.team-carol.com/api/aliases"
  private const val TITLES_FILE = "song_titles_online.txt"
  private const val TITLES_MAX_AGE_MS = 24 * 60 * 60 * 1000L

  /** between reads while looking for a song / once one is known */
  private const val SEARCH_INTERVAL_MS = 3_000L
  private const val KNOWN_INTERVAL_MS = 6_000L
  /** a read that never comes back (no frames) is given up after this long */
  private const val READ_TIMEOUT_MS = 10_000L
  /** how much the part of the picture that is read is enlarged first */
  private const val ENLARGE = 2
  /** this many reads in a row without the title and the song is over */
  private const val MISSES_TO_CLEAR = 3

  private val ui = Handler(Looper.getMainLooper())
  private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "song-spotter").apply { isDaemon = true } }
  /** jackets come over the network, which must not hold up the reading */
  private val fetcher = Executors.newSingleThreadExecutor { r -> Thread(r, "song-jacket").apply { isDaemon = true } }
  private var recognizer: TextRecognizer? = null

  var status = Status.OFF
    private set

  /** the song on screen now */
  var title: String? = null
    private set

  /** difficulty of the song on screen, and the level as it was read next to it ("14", "13+"), when they were seen */
  var difficulty: SongCard.Difficulty? = null
    private set
  private var seenLevel: String? = null

  /**
   * While true (the live screen's 조정 is open) an example card is shown when there is no song, so that the
   * position and size can be seen while they are changed.
   */
  var sample = false

  /** what the last read made of the picture, shown on the phone while this is an experiment */
  var lastRead: String? = null
    private set

  /** why the readout is not working ([Status.FAILED]), or what went wrong fetching newer titles */
  var problem: String? = null
    private set

  /** how many titles there are to compare with */
  var titleCount = 0
    private set

  private val found = ArrayList<Found>()
  /** songs of the running session, or of the last one once it has ended */
  val history: List<Found> get() = found

  @Volatile private var titles: TitleIndex? = null
  @Volatile private var cards: SongCard.Table? = null
  private var loading = false
  private var startedAt = 0L
  private var nextReadAt = 0L
  private var readSince = 0L
  private var pending: String? = null
  private var misses = 0
  private var overlayFor: String? = null
  /** where our own card sits in the picture (pixels of the frame), so that it is not read as part of the screen */
  @Volatile private var cardRect: Rect? = null
  /** where the play panel was last seen, to warn when the card is put over it */
  private var panelBox: Rect? = null
  private var jacket: Bitmap? = null
  /** jacket file the [jacket] is of, or the one being fetched */
  private var jacketOf: String? = null
  private val jacketFailed = HashSet<String>()

  // ------------------------------------------------------------------ lifecycle (main thread)

  /** [active]: a stream or recording is running. Turns itself on and off with the setting and the session. */
  fun tick(context: Context, settings: StreamSettings, active: Boolean) {
    val app = context.applicationContext
    if (!settings.songSpotting || !active) {
      if (status != Status.OFF) stop()
      // idle: only the example card of the live screen's 조정 may be up
      runCatching { syncOverlay(app, settings) }
      return
    }
    try {
      if (status == Status.OFF) start(app)
      if (status == Status.FAILED) return
      val index = titles
      if (index == null) {
        if (!loading) status = Status.NO_TITLES
        return
      }
      status = Status.WATCHING
      wantJacket(app)
      syncOverlay(app, settings)
      val now = SystemClock.elapsedRealtime()
      if (readSince != 0L) {
        if (now - readSince < READ_TIMEOUT_MS) return
        readSince = 0L
      }
      if (now < nextReadAt) return
      nextReadAt = now + if (title == null) SEARCH_INTERVAL_MS else KNOWN_INTERVAL_MS
      readSince = now
      val asked = LiveSession.grabFrame { frame -> worker.execute { read(frame, index) } }
      if (!asked) readSince = 0L
    } catch (e: Exception) {
      Log.w(TAG, "tick failed", e)
    }
  }

  private fun start(app: Context) {
    found.clear()
    setSong(null)
    pending = null
    lastRead = null
    panelBox = null
    jacketFailed.clear()
    misses = 0
    readSince = 0L
    nextReadAt = 0L
    startedAt = SystemClock.elapsedRealtime()
    status = Status.LOADING_TITLES
    problem = null
    if (recognizer == null) {
      try {
        recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
      } catch (e: Exception) {
        Log.w(TAG, "no recognizer", e)
        status = Status.FAILED
        problem = "글자 인식기를 준비하지 못했습니다: ${reason(e)}"
        return
      }
    }
    // every session: the bundled list is instant, and a failed fetch gets another try
    if (!loading) {
      loading = true
      worker.execute {
        var note: String? = null
        // without the card data the card still shows the title and the difficulty
        cards = runCatching { SongCard.Table(app.assets.open(CARDS_ASSET).bufferedReader().use { it.readLines() }) }
          .onFailure { Log.w(TAG, "no card data", it) }
          .getOrNull()
        val loaded = runCatching { loadTitles(app) { note = it } }
          .onFailure {
            Log.w(TAG, "titles failed", it)
            note = "곡 목록을 읽지 못했습니다: ${reason(it)}"
          }
          .getOrNull()
        ui.post {
          loading = false
          if (loaded != null && loaded.size > 0) {
            titles = loaded
            titleCount = loaded.size
          }
          problem = note
        }
      }
    }
  }

  /** short and readable: this is shown on the phone so the cause can be told from a screenshot */
  private fun reason(e: Throwable): String = (e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName).take(80)

  private fun stop() {
    status = Status.OFF
    setSong(null)
    pending = null
    lastRead = null
    readSince = 0L
  }

  /** [LiveSession] built a new pipeline: the card that was in the old one's picture is gone with it */
  fun pipelineReplaced() {
    overlayFor = null
    cardRect = null
  }

  /** a new song on screen (or none): what was read about the last one goes with it */
  private fun setSong(next: String?) {
    if (next == title) return
    title = next
    difficulty = null
    seenLevel = null
    jacket = null
    jacketOf = null
  }

  // ------------------------------------------------------------------ one read (worker thread)

  private fun read(frame: Bitmap, index: TitleIndex) {
    var reading = Reading(0, false, null)
    var region: Bitmap? = null
    var enlarged: Bitmap? = null
    try {
      // the upper monitor is in the upper part of the picture; the lower part is also where our own overlay goes
      val part = if (frame.height > frame.width) 0.45f else 0.75f
      region = Bitmap.createBitmap(frame, 0, 0, frame.width, (frame.height * part).toInt())
      // the title is only 10–12 px tall in a 1080 px wide picture; the recognizer wants characters about twice that
      enlarged = Bitmap.createScaledBitmap(region, region.width * ENLARGE, region.height * ENLARGE, true)
      val client = recognizer ?: return
      val text = Tasks.await(client.process(InputImage.fromBitmap(enlarged, 0)), 6, TimeUnit.SECONDS)
      // our own card is in the picture too: its title and difficulty are not the screen's
      val own = cardRect
      val seen = text.textBlocks.flatMap { block ->
        block.lines.mapNotNull { line ->
          val box = line.boundingBox ?: return@mapNotNull null
          if (own != null && own.contains(box.centerX() / ENLARGE, box.centerY() / ENLARGE)) return@mapNotNull null
          SeenLine(line.text, box.left, box.top, box.right, box.bottom)
        }
      }
      reading = index.read(seen)
    } catch (e: Exception) {
      Log.w(TAG, "read failed", e)
    } finally {
      enlarged?.recycle()
      region?.recycle()
      frame.recycle()
      val result = reading
      ui.post { onRead(result) }
    }
  }

  private fun onRead(reading: Reading) {
    readSince = 0L
    if (status == Status.OFF) return
    val match = reading.match
    lastRead = "글자 ${reading.lines}줄 · " + when {
      !reading.playScreen -> "플레이 화면 아님"
      match == null -> "곡명 줄을 찾지 못함"
      else -> "\"${match.line.take(24)}\" → ${match.title.take(24)} ${(match.score * 100).toInt()}%" +
        if (match.accepted) "" else " (불확실)"
    }
    reading.panel?.let { panelBox = Rect(it.left / ENLARGE, it.top / ENLARGE, it.right / ENLARGE, it.bottom / ENLARGE) }
    val hit = match?.takeIf { it.accepted }?.title
    if (hit == null) {
      pending = null
      if (++misses >= MISSES_TO_CLEAR) setSong(null)
      return
    }
    misses = 0
    if (hit == title) {
      pending = null
      noteChart(reading)
      return
    }
    if (hit != pending) {
      // wait for a second read to agree, and ask for it soon
      pending = hit
      nextReadAt = SystemClock.elapsedRealtime() + 1_500L
      return
    }
    pending = null
    setSong(hit)
    noteChart(reading)
    if (found.lastOrNull()?.title != hit) found.add(Found(SystemClock.elapsedRealtime() - startedAt, hit))
  }

  /** difficulty and level of the song on screen, kept once seen (a later read may miss them) */
  private fun noteChart(reading: Reading) {
    reading.difficulty?.let { difficulty = it }
    reading.level?.let { seenLevel = it }
  }

  // ------------------------------------------------------------------ overlay on the stream

  /** Puts the card for the song on screen into the picture, moves it, or takes it away: whatever differs from what is up. */
  private fun syncOverlay(app: Context, settings: StreamSettings) {
    val current = title
    val info = when {
      !settings.songSpotting || !settings.songOverlay -> null
      current != null -> cards?.info(current, difficulty, seenLevel) ?: SongCard.Info(current, difficulty, null, null)
      sample -> SAMPLE
      else -> null
    }
    val frameW = LiveSession.frameWidth
    val frameH = LiveSession.frameHeight
    val art = if (current != null) jacket else null
    val wanted = info?.let {
      listOf(it, art != null, settings.songCardTop, settings.songCardSide, settings.songCardSize, frameW, frameH).joinToString("|")
    }
    if (wanted == overlayFor) return
    overlayFor = wanted
    if (info == null || frameW <= 0 || frameH <= 0) {
      cardRect = null
      LiveSession.setSongOverlay(null, 0f, 0f, 0f, 0f)
      return
    }
    // sized by the short side, so the card is as large in a portrait picture as in a landscape one
    val width = (minOf(frameW, frameH) * settings.songCardSize.fraction).toInt().coerceAtMost(frameW)
    val card = SongCard.render(app, info, art, width)
    val w = card.width * 100f / frameW
    val h = card.height * 100f / frameH
    val x = when (settings.songCardSide) {
      CardSide.LEFT -> CARD_MARGIN_X
      CardSide.CENTER -> (100f - w) / 2f
      CardSide.RIGHT -> 100f - w - CARD_MARGIN_X
    }.coerceAtLeast(0f)
    val y = if (settings.songCardTop) CARD_MARGIN_Y else 100f - h - CARD_MARGIN_Y
    val left = (x * frameW / 100f).toInt()
    val top = (y * frameH / 100f).toInt()
    cardRect = Rect(left, top, left + card.width, top + card.height)
    LiveSession.setSongOverlay(card, x, y, w, h)
  }

  /** percent of the picture between the card and its edge */
  private const val CARD_MARGIN_X = 2.5f
  private const val CARD_MARGIN_Y = 4f
  private val SAMPLE = SongCard.Info("곡 카드 위치 보기", SongCard.Difficulty.MASTER, SongCard.Kind.DX, "14")

  /** Asks for the jacket of the song on screen, once: from the phone's cache, else through the server. */
  private fun wantJacket(app: Context) {
    val current = title ?: return
    val image = cards?.image(current) ?: return
    if (image == jacketOf || image in jacketFailed) return
    jacketOf = image
    jacket = null
    val paired = UploadConfig.paired(app)
    fetcher.execute {
      val loaded = runCatching {
        val file = File(File(app.cacheDir, JACKET_DIR).apply { mkdirs() }, "$image.png")
        if (!file.exists() || file.length() == 0L) {
          // the server relays the game's jacket images; without pairing there is nowhere to ask
          val p = paired ?: error("not paired")
          file.writeBytes(Api.getBytes(p, "/api/device/maimai/img/Music/$image.png", JACKET_MAX_BYTES))
        }
        BitmapFactory.decodeFile(file.path) ?: run {
          file.delete()
          error("not an image")
        }
      }.onFailure { Log.w(TAG, "no jacket for $image", it) }.getOrNull()
      ui.post {
        if (loaded == null) jacketFailed.add(image)
        else if (jacketOf == image) jacket = loaded
      }
    }
  }

  // ------------------------------------------------------------------ what the phone shows

  /** one or two lines for the live screen, null when the experiment is off */
  fun describe(): String? = when (status) {
    Status.OFF -> null
    Status.LOADING_TITLES -> "곡 인식 · 곡 목록을 읽는 중입니다"
    Status.NO_TITLES -> "곡 인식 · " + (problem ?: "곡 목록이 없습니다")
    Status.FAILED -> "곡 인식 · " + (problem ?: "시작하지 못했습니다")
    Status.WATCHING -> "곡 인식 · " + (title ?: "찾는 중") +
      (difficulty?.let { " · ${it.label}" } ?: "") + " (곡 ${titleCount}개)" +
      (lastRead?.let { "\n$it" } ?: "") +
      (if (coversPanel()) "\n곡 카드가 곡명 자리를 가립니다. 조정에서 위치를 옮겨 주세요" else "") +
      (problem?.let { "\n$it" } ?: "")
  }

  private fun coversPanel(): Boolean {
    val card = cardRect ?: return false
    val panel = panelBox ?: return false
    return Rect.intersects(card, panel)
  }

  // ------------------------------------------------------------------ song titles (worker thread)

  /** [onNote] gets a line for the screen when the newer titles could not be fetched (the rest still works) */
  private fun loadTitles(app: Context, onNote: (String) -> Unit): TitleIndex? {
    val bundled = runCatching { app.assets.open(TITLES_ASSET).bufferedReader().use { it.readLines() } }
      .onFailure { Log.w(TAG, "no bundled titles", it) }
      .getOrDefault(emptyList())
    val file = File(app.filesDir, TITLES_FILE)
    val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < TITLES_MAX_AGE_MS
    if (!fresh) {
      runCatching { file.writeText(fetchTitles().joinToString("\n")) }
        .onFailure {
          Log.w(TAG, "could not refresh titles", it)
          onNote("새 곡 목록을 받지 못했습니다 (${reason(it)}) · 앱에 든 목록으로 읽습니다")
        }
    }
    // an older copy is still worth having when the phone is offline
    val online = if (file.exists()) runCatching { file.readLines() }.getOrDefault(emptyList()) else emptyList()
    val all = (bundled + online).filter { it.isNotBlank() }
    return if (all.isEmpty()) null else TitleIndex(all)
  }

  private fun fetchTitles(): Set<String> {
    val connection = (URL(TITLES_URL).openConnection() as HttpURLConnection).apply {
      connectTimeout = 10_000
      readTimeout = 20_000
      setRequestProperty("Accept", "application/json")
      setRequestProperty("User-Agent", "carol-live/${Updates.currentVersion} (Android)")
    }
    try {
      val code = connection.responseCode
      if (code != 200) error("HTTP $code")
      val body = connection.inputStream.bufferedReader().use { it.readText() }
      val aliases = JSONObject(body).getJSONArray("aliases")
      val set = LinkedHashSet<String>()
      for (i in 0 until aliases.length()) {
        val t = aliases.getJSONObject(i).optString("title").replace('\n', ' ').trim()
        if (t.isNotEmpty()) set.add(t)
      }
      if (set.size < 100) error("곡이 ${set.size}개뿐")
      return set
    } finally {
      connection.disconnect()
    }
  }

  // ------------------------------------------------------------------ matching

  class Match(val line: String, val title: String, val score: Float, val accepted: Boolean)

  /** a line of text in the picture with its box (pixels of the picture that was read) */
  class SeenLine(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val key: String = TitleIndex.normalize(text)
    val height: Int get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
  }

  /**
   * What one read found: how many lines, whether the play panel was there, and the title in it if any.
   * With the panel come its difficulty, the level printed beside it when that was legible, and its box.
   */
  class Reading(
    val lines: Int,
    val playScreen: Boolean,
    val match: Match?,
    val difficulty: SongCard.Difficulty? = null,
    val level: String? = null,
    val panel: Rect? = null,
  )

  /** song titles prepared for comparing with what was read */
  class TitleIndex(titles: List<String>) {
    private class Entry(val title: String, val key: String)

    private val entries: List<Entry> = titles.map { Entry(it, normalize(it)) }.filter { it.key.isNotEmpty() }.distinctBy { it.key }
    val size: Int get() = entries.size

    /**
     * Finds the play panel and the title in it. The panel is a difficulty word with "ACHIEVEMENT" or the
     * percentage a little below it; the title is a line between the two, not left of the difficulty (the
     * jacket is there, often with the title printed on it). Without the panel nothing is matched.
     */
    fun read(lines: List<SeenLine>): Reading {
      val below = lines.filter { isAchievementLabel(it.key) || isPercent(it.text) }
      var difficulty: SeenLine? = null
      var floor: SeenLine? = null
      var gap = Float.MAX_VALUE
      for (d in lines) {
        if (!isDifficulty(d.key)) continue
        for (b in below) {
          val g = (b.top - d.bottom).toFloat()
          if (g < -0.3f * d.height || g > 8f * d.height || b.centerX < d.left - d.height) continue
          if (g < gap) {
            gap = g
            difficulty = d
            floor = b
          }
        }
      }
      val d = difficulty ?: return Reading(lines.size, false, null)
      val b = floor ?: return Reading(lines.size, false, null)
      val inPanel = lines.filter {
        it !== d && it !== b && !isAchievementLabel(it.key) && !isPercent(it.text) &&
          it.centerY > d.bottom - 0.25f * d.height && it.centerY < b.top + 0.25f * b.height &&
          it.centerX >= d.left - d.height
      }
      val panel = Rect(minOf(d.left, b.left), d.top, maxOf(d.right, b.right), b.bottom)
      for (l in inPanel) panel.union(l.left, l.top, l.right, l.bottom)
      // "Lv14+" is printed at the right end of the title bar; the difficulty line itself may carry it too
      val level = (inPanel + d).firstNotNullOfOrNull { levelIn(it.text) }
      return Reading(lines.size, true, best(inPanel.map { it.text }), difficultyOf(d.key), level, panel)
    }

    /** the line that looks most like a title, and whether that is sure enough to believe */
    fun best(lines: List<String>): Match? {
      var top: Match? = null
      for (line in lines) {
        val key = normalize(line)
        if (key.isEmpty() || isScreenWord(key)) continue
        var first: Entry? = null
        var firstScore = 0f
        var secondScore = 0f
        for (e in entries) {
          val s = score(key, e.key)
          if (s > firstScore) {
            secondScore = firstScore
            firstScore = s
            first = e
          } else if (s > secondScore) secondScore = s
        }
        val hit = first ?: continue
        val lead = firstScore - secondScore
        val accepted = when {
          // one or two characters ("竹", "39"): only when read exactly
          key.length < 3 -> firstScore >= 0.999f && key.length == hit.key.length
          firstScore >= 0.97f -> true
          firstScore >= 0.80f -> lead >= 0.05f
          firstScore >= 0.62f -> key.length >= 5 && lead >= 0.12f
          else -> false
        }
        val better = top == null || (accepted && !top.accepted) || (accepted == top.accepted && firstScore > top.score)
        if (better) top = Match(line, hit.title, firstScore, accepted)
      }
      return top
    }

    /**
     * How alike a read line and a title are, 0..1. A title too long for its bar may show only in part, so a
     * long read that covers at least half of a longer title is also compared with the best-fitting part of
     * it (a little less trusted). Short reads are never matched that way: a stray word like "LASTER" (the
     * cut-off "MASTER" of the song select screen) is inside "Galaxy Blaster", and was taken for it.
     */
    private fun score(read: String, title: String): Float {
      val whole = 1f - distance(read, title, anywhere = false).toFloat() / maxOf(read.length, title.length)
      if (read.length < 8 || read.length * 2 < title.length || title.length < read.length + 3) return whole
      val part = (1f - distance(read, title, anywhere = true).toFloat() / read.length) * 0.92f
      return maxOf(whole, part)
    }

    companion object {
      /** words the game shows around the title, which are not it ("Credits" is also a song) */
      private val SCREEN_WORD = Regex("^(track\\d*|credits?\\d*|basic|advanced|expert|master|remaster|achievement|lv\\d*|ver.*|dxscore|freeplay)$")
      private val NUMBER = Regex("^[\\d.,%]+$")
      private val DIFFICULTIES = listOf("basic", "advanced", "expert", "master", "remaster")
      /** the achievement as the panel shows it ("100.8696%"); O for 0 is a common misread */
      private val PERCENT = Regex("^[\\doO]{2,3}[.,][\\doO]{2,4}%?$")

      private fun isScreenWord(key: String): Boolean =
        SCREEN_WORD.matches(key) || key.contains("achievement") || (NUMBER.matches(key) && (key.contains('.') || key.contains('%')))

      private fun isDifficulty(key: String): Boolean =
        DIFFICULTIES.any { (key.startsWith(it) && key.length <= it.length + 4) || similarity(key, it) >= 0.75f }

      /** which difficulty a line that passed [isDifficulty] names ("master" is inside "remaster": the closest wins) */
      private fun difficultyOf(key: String): SongCard.Difficulty? =
        SongCard.Difficulty.entries.maxByOrNull { d ->
          if (key.startsWith(d.key) && key.length <= d.key.length + 4) 2f - (key.length - d.key.length) * 0.01f else similarity(key, d.key)
        }

      /** the level in a line like "Lv14+" or "LV 13", as "14+" or "13" */
      private val LEVEL = Regex("(?i)L[vV]\\.?\\s*(1[0-5]|[1-9])(?!\\d)\\s*([+＋])?")

      private fun levelIn(text: String): String? =
        LEVEL.find(text)?.let { it.groupValues[1] + if (it.groupValues[2].isEmpty()) "" else "+" }

      private fun isAchievementLabel(key: String): Boolean = key.length >= 7 && similarity(key, "achievement") >= 0.7f

      private fun isPercent(text: String): Boolean = PERCENT.matches(text.replace(" ", ""))

      private fun similarity(a: String, b: String): Float =
        if (a.isEmpty() || b.isEmpty()) 0f else 1f - distance(a, b, anywhere = false).toFloat() / maxOf(a.length, b.length)

      /** edit distance; with [anywhere], from [a] to the closest stretch inside [b] */
      private fun distance(a: String, b: String, anywhere: Boolean): Int {
        var prev = IntArray(b.length + 1) { if (anywhere) 0 else it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
          cur[0] = i
          val ca = a[i - 1]
          for (j in 1..b.length) {
            val swap = prev[j - 1] + if (ca == b[j - 1]) 0 else 1
            cur[j] = minOf(swap, prev[j] + 1, cur[j - 1] + 1)
          }
          val t = prev
          prev = cur
          cur = t
        }
        return if (anywhere) prev.min() else prev[b.length]
      }

      /** same letters in the same form: full-width to half-width, lower case, no spaces or marks */
      fun normalize(text: String): String {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        val out = StringBuilder(folded.length)
        for (c in folded) if (Character.isLetterOrDigit(c)) out.append(c)
        return out.toString()
      }
    }
  }
}
