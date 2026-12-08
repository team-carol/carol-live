package com.teamcarol.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale

/**
 * Camera preview + controls. All streaming/recording state lives in [LiveSession], so this screen
 * can be closed, rotated or put behind the lock screen without stopping the broadcast.
 */
class MainActivity : AppCompatActivity(), LiveSession.Listener {

  private lateinit var preview: SurfaceView
  private lateinit var txtState: TextView
  private lateinit var txtRec: TextView
  private lateinit var statBitrate: TextView
  private lateinit var statFps: TextView
  private lateinit var statBattery: TextView
  private lateinit var statTemp: TextView
  private lateinit var txtVideoMeta: TextView
  private lateinit var txtAudioMeta: TextView
  private lateinit var txtRecordMeta: TextView
  private lateinit var txtSongMeta: TextView
  private lateinit var txtExposure: TextView
  private lateinit var btnGoLive: Button
  private lateinit var btnSettings: Button
  private lateinit var tunePanel: View
  private lateinit var tuneCardBox: View
  private lateinit var tuneNote: TextView
  private lateinit var tuneLimiter: RadioGroup
  private lateinit var tuneCard: RadioGroup
  private lateinit var tuneCardTop: RadioGroup
  private lateinit var tuneCardSide: RadioGroup
  private lateinit var tuneCardSize: RadioGroup
  /** true while the panel's tabs are being set from the settings, so that is not taken for a tap */
  private var fillingTune = false
  private lateinit var btnMute: Button
  private lateinit var btnRecord: Button
  private lateinit var btnUpdate: Button
  private lateinit var chatPanel: View
  private lateinit var chatStatus: TextView
  private lateinit var chatFold: TextView
  private lateinit var chatList: LinearLayout
  private var newRelease: Updates.Release? = null

  /** between onStart and onStop: chat is only fetched while this screen is on */
  private var visible = false
  private var chatRevision = -1

  private var surfaceReady = false
  private val session = LiveSession

  private val permissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
      if (REQUIRED.all { result[it] == true || has(it) }) {
        onPermissionsReady()
      } else {
        txtState.text = "권한 필요"
        toast("카메라와 마이크 권한이 있어야 방송할 수 있습니다")
      }
    }

  private val settingsLauncher =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      // orientation may have changed, so rebuild the screen; the session re-prepares in onCreate
      if (result.resultCode == RESULT_OK && !session.isActive) recreate()
    }

  /** a broadcast made on the go-live screen, waiting for the preview to be back before the stream starts */
  private var startWhenReady: LiveSession.Broadcast? = null

  private val goLiveLauncher =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val made = GoLiveActivity.takeCreated() ?: return@registerForActivityResult
      if (result.resultCode != RESULT_OK) {
        YouTubeAccount.endLater(this, made.id)
        return@registerForActivityResult
      }
      // this arrives before the preview surface is back; the stream starts once it is attached
      if (surfaceReady) startBroadcast(made) else startWhenReady = made
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    session.init(this)
    val settings = SettingsStore.load(this)
    // while a session runs its settings are locked, so keep its orientation
    val orientation = if (session.isActive) session.settings.orientation else settings.orientation
    requestedOrientation = if (orientation == StreamOrientation.PORTRAIT) {
      ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    } else {
      ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    setContentView(R.layout.activity_main)
    goFullscreen()
    bindViews()

    preview.holder.addCallback(object : SurfaceHolder.Callback {
      override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        if (hasPermissions()) session.attachPreview(preview)
        startPending()
      }

      override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        session.resizePreview(width, height)
      }

      override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        session.detachPreview()
      }
    })

    wireControls()
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        if (session.isActive) {
          // leaving keeps the broadcast running in the background (notification has a stop button)
          toast("방송·녹화는 백그라운드에서 계속됩니다. 알림에서 종료할 수 있습니다")
        }
        finish()
      }
    })

    val missing = (REQUIRED + OPTIONAL).filterNot { has(it) }
    if (REQUIRED.all { has(it) }) {
      onPermissionsReady()
      if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    } else {
      permissionLauncher.launch(missing.toTypedArray())
    }
  }

  override fun onStart() {
    super.onStart()
    visible = true
    session.listener = this
    YouTubeChat.listener = YouTubeChat.Listener { renderChat(force = true) }
    render()
    Updates.check(this, force = false) { result ->
      newRelease = result.getOrNull()
      btnUpdate.visibility = if (newRelease != null) View.VISIBLE else View.GONE
      newRelease?.let { btnUpdate.text = "새 버전 ${it.tag}" }
    }
  }

  override fun onResume() {
    super.onResume()
    showPendingSummary()
    // should the surface not come back (it normally does right after this), start without the preview
    if (startWhenReady != null) preview.postDelayed({ startPending() }, 1500)
  }

  override fun onStop() {
    super.onStop()
    visible = false
    // the example card must not stay in the picture when nobody is looking at the panel
    showTune(false)
    if (session.listener === this) session.listener = null
    YouTubeChat.listener = null
    // screen off / app in background: stop spending chat quota (the stream keeps going)
    YouTubeChat.update(this, session.settings, session.isStreaming, visible = false)
  }

  override fun onDestroy() {
    super.onDestroy()
    // closing the app while idle frees the camera; an active session keeps everything
    if (isFinishing) session.releaseIfIdle()
  }

  // ---------------------------------------------------------------- LiveSession.Listener

  override fun onChanged() = render()

  override fun onMessage(text: String) = toast(text)

  override fun onSessionEnded(summary: LiveSummary) = showPendingSummary()

  private fun showPendingSummary() {
    val s = session.pendingSummary ?: return
    session.pendingSummary = null
    SummaryActivity.open(this, s)
  }

  // ---------------------------------------------------------------- setup

  private fun onPermissionsReady() {
    session.configure(SettingsStore.load(this))
    if (surfaceReady) session.attachPreview(preview)
    updateExposureLabel()
    render()
  }

  private fun bindViews() {
    preview = findViewById(R.id.preview)
    txtState = findViewById(R.id.txt_state)
    txtRec = findViewById(R.id.txt_rec)
    statBitrate = findViewById(R.id.stat_bitrate)
    statFps = findViewById(R.id.stat_fps)
    statBattery = findViewById(R.id.stat_battery)
    statTemp = findViewById(R.id.stat_temp)
    txtVideoMeta = findViewById(R.id.txt_video_meta)
    txtAudioMeta = findViewById(R.id.txt_audio_meta)
    txtRecordMeta = findViewById(R.id.txt_record_meta)
    txtSongMeta = findViewById(R.id.txt_song_meta)
    txtExposure = findViewById(R.id.txt_exposure)
    btnGoLive = findViewById(R.id.btn_go_live)
    btnSettings = findViewById(R.id.btn_settings)
    tunePanel = findViewById(R.id.tune_panel)
    tuneCardBox = findViewById(R.id.tune_card_box)
    tuneNote = findViewById(R.id.tune_note)
    tuneLimiter = findViewById(R.id.tune_limiter)
    tuneCard = findViewById(R.id.tune_card)
    tuneCardTop = findViewById(R.id.tune_card_top)
    tuneCardSide = findViewById(R.id.tune_card_side)
    tuneCardSize = findViewById(R.id.tune_card_size)
    btnMute = findViewById(R.id.btn_mute)
    btnRecord = findViewById(R.id.btn_record)
    btnUpdate = findViewById(R.id.btn_update)
    chatPanel = findViewById(R.id.chat_panel)
    chatStatus = findViewById(R.id.chat_status)
    chatFold = findViewById(R.id.chat_fold)
    chatList = findViewById(R.id.chat_list)
    findViewById<View>(R.id.chat_header).setOnClickListener {
      val chat = YouTubeChat
      if (chat.status == YouTubeChat.Status.GAVE_UP || chat.status == YouTubeChat.Status.ERROR) {
        chat.retry()
      } else {
        chat.collapsed = !chat.collapsed
        chatRevision = -1
        renderChat(force = true)
      }
    }
  }

  private fun goFullscreen() {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    WindowInsetsControllerCompat(window, window.decorView).apply {
      hide(WindowInsetsCompat.Type.systemBars())
      systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
    val overlay = findViewById<View>(R.id.overlay)
    val base = overlay.paddingLeft
    ViewCompat.setOnApplyWindowInsetsListener(overlay) { v, insets ->
      val i = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
      v.setPadding(base + i.left, base + i.top, base + i.right, base + i.bottom)
      insets
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun wireControls() {
    btnGoLive.setOnClickListener {
      when {
        session.isStreaming -> confirmStop()
        session.settings.streamMode == StreamMode.ACCOUNT -> openGoLive()
        else -> session.startStream()?.let { error ->
          toast(error)
          if (!session.settings.hasKey) openSettings()
        }
      }
    }
    btnSettings.setOnClickListener { openSettings() }
    findViewById<Button>(R.id.btn_tune).setOnClickListener { showTune(tunePanel.visibility != View.VISIBLE) }
    val tuned = RadioGroup.OnCheckedChangeListener { _, _ -> if (!fillingTune) applyTune() }
    for (group in listOf(tuneLimiter, tuneCard, tuneCardTop, tuneCardSide, tuneCardSize)) group.setOnCheckedChangeListener(tuned)
    btnUpdate.setOnClickListener { newRelease?.let { UpdateDialog.show(this, it) } }
    btnRecord.setOnClickListener { session.toggleRecording() }
    btnMute.setOnClickListener { session.toggleMute() }
    findViewById<Button>(R.id.btn_ev_down).setOnClickListener {
      session.changeExposure(-1)
      updateExposureLabel()
    }
    findViewById<Button>(R.id.btn_ev_up).setOnClickListener {
      session.changeExposure(+1)
      updateExposureLabel()
    }
    // two fingers: pinch zoom, one finger tap: focus there
    preview.setOnTouchListener { v, event ->
      if (event.pointerCount > 1) session.zoom(event)
      else if (event.action == MotionEvent.ACTION_UP) session.focus(v, event)
      true
    }
  }

  /** YouTube account mode: title, description and visibility first; the stream starts when that screen returns */
  private fun openGoLive() {
    if (!session.prepared) {
      toast(session.prepareError ?: "아직 준비되지 않았습니다")
      return
    }
    goLiveLauncher.launch(Intent(this, GoLiveActivity::class.java))
  }

  private fun startPending() {
    val made = startWhenReady ?: return
    startWhenReady = null
    startBroadcast(made)
  }

  private fun startBroadcast(made: LiveSession.Broadcast) {
    val error = session.startStream(made)
    if (error != null) {
      toast(error)
      // nothing will be pushed to it: take it off the channel again
      YouTubeAccount.endLater(this, made.id)
    } else {
      toast("유튜브 방송을 만들었습니다: ${made.title}")
    }
  }

  private fun confirmStop() {
    AlertDialog.Builder(this)
      .setTitle("방송 종료")
      .setMessage(
        (if (session.isRecording) "방송과 녹화를 같이 끝낼까요?" else "방송을 끝낼까요?") +
          if (session.broadcast != null) " 유튜브 방송도 같이 끝납니다." else "",
      )
      .setPositiveButton("종료") { _, _ -> session.stopAll() }
      .setNegativeButton("취소", null)
      .show()
  }

  // ---------------------------------------------------------------- 조정 (works while live)

  private fun showTune(show: Boolean) {
    if (!::tunePanel.isInitialized) return
    if (show) fillTune()
    tunePanel.visibility = if (show) View.VISIBLE else View.GONE
    // an example card while the panel is open and no song is on, to see where it goes
    if (SongSpotter.sample != show) {
      SongSpotter.sample = show
      session.refreshSongCard()
    }
  }

  private fun fillTune() {
    val s = session.settings
    fillingTune = true
    tuneLimiter.check(
      when (s.clickLimiter) {
        ClickLimiter.Level.OFF -> R.id.tune_limiter_off
        ClickLimiter.Level.LIGHT -> R.id.tune_limiter_light
        ClickLimiter.Level.STRONG -> R.id.tune_limiter_strong
      },
    )
    tuneCard.check(if (s.songOverlay) R.id.tune_card_on else R.id.tune_card_off)
    tuneCardTop.check(if (s.songCardTop) R.id.tune_card_up else R.id.tune_card_down)
    tuneCardSide.check(
      when (s.songCardSide) {
        CardSide.LEFT -> R.id.tune_card_left
        CardSide.CENTER -> R.id.tune_card_center
        CardSide.RIGHT -> R.id.tune_card_right
      },
    )
    tuneCardSize.check(
      when (s.songCardSize) {
        CardSize.SMALL -> R.id.tune_card_small
        CardSize.NORMAL -> R.id.tune_card_normal
        CardSize.LARGE -> R.id.tune_card_large
      },
    )
    fillingTune = false
    // the card belongs to the song readout, which is switched on in settings (not while live)
    tuneCardBox.visibility = if (s.songSpotting) View.VISIBLE else View.GONE
    tuneNote.text = when {
      !s.songSpotting -> "곡 카드는 설정에서 곡 인식을 켜면 쓸 수 있습니다. 바꾼 내용은 바로 적용됩니다"
      else -> "바꾼 내용은 방송 중에도 바로 적용됩니다. 곡이 없을 때는 이 창이 열려 있는 동안 예시 카드가 방송 화면에 보입니다"
    }
  }

  private fun applyTune() {
    session.adjust(
      clickLimiter = when (tuneLimiter.checkedRadioButtonId) {
        R.id.tune_limiter_light -> ClickLimiter.Level.LIGHT
        R.id.tune_limiter_strong -> ClickLimiter.Level.STRONG
        else -> ClickLimiter.Level.OFF
      },
      songOverlay = tuneCard.checkedRadioButtonId == R.id.tune_card_on,
      songCardTop = tuneCardTop.checkedRadioButtonId != R.id.tune_card_down,
      songCardSide = when (tuneCardSide.checkedRadioButtonId) {
        R.id.tune_card_center -> CardSide.CENTER
        R.id.tune_card_right -> CardSide.RIGHT
        else -> CardSide.LEFT
      },
      songCardSize = when (tuneCardSize.checkedRadioButtonId) {
        R.id.tune_card_small -> CardSize.SMALL
        R.id.tune_card_large -> CardSize.LARGE
        else -> CardSize.NORMAL
      },
    )
  }

  private fun openSettings() {
    if (session.isActive) {
      toast("방송이나 녹화 중에는 설정을 바꿀 수 없습니다")
      return
    }
    settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
  }

  private fun updateExposureLabel() {
    txtExposure.text = String.format(Locale.US, "EV %+.1f", session.exposure * session.cameraInfo.exposureStep)
  }

  // ---------------------------------------------------------------- render

  private fun render() {
    if (!::txtState.isInitialized) return
    val s = session
    val settings = s.settings
    val streaming = s.isStreaming
    val recording = s.isRecording

    // crl-tag tones: accent = on air, warning = reconnecting, neutral = everything else
    val (label, tagBg, tagInk) = when (s.state) {
      LiveSession.State.IDLE -> Triple(
        if (s.prepared) "대기" else s.prepareError ?: "준비 중",
        R.drawable.crl_tag_neutral, R.color.crl_muted,
      )
      LiveSession.State.CONNECTING -> Triple("연결 중…", R.drawable.crl_tag_neutral, R.color.crl_ink_2)
      LiveSession.State.RETRYING -> Triple("재연결 중…", R.drawable.crl_tag_warning, R.color.crl_warning)
      LiveSession.State.LIVE -> Triple(
        "● LIVE  " + formatElapsed(SystemClock.elapsedRealtime() - s.liveSince),
        R.drawable.crl_tag_accent, R.color.crl_accent_ink,
      )
    }
    txtState.text = label
    txtState.setBackgroundResource(tagBg)
    txtState.setTextColor(color(tagInk))

    txtRec.visibility = if (recording) View.VISIBLE else View.GONE
    if (recording) txtRec.text = "● REC  " + formatElapsed(SystemClock.elapsedRealtime() - s.recordSince)

    val stats = s.lastStats
    statBitrate.text = if (streaming && stats != null) {
      String.format(Locale.US, "%.1fM", stats.smoothedBitrate / 1_000_000f)
    } else {
      "-"
    }
    statFps.text = if (streaming) s.encoderFps.toString() else "-"
    statFps.setTextColor(
      color(if (streaming && s.encoderFps in 1 until settings.fps - 5) R.color.crl_warning else R.color.crl_ink),
    )

    val phone = PhoneStatus.read(this)
    statBattery.text = if (phone.batteryPct >= 0) "${phone.batteryPct}%" else "-"
    statBattery.setTextColor(color(if (phone.charging) R.color.crl_success else R.color.crl_ink))
    statTemp.text = String.format(Locale.US, "%.0f°", phone.tempC)
    statTemp.setTextColor(
      color(
        when {
          phone.thermal >= PowerManager.THERMAL_STATUS_SEVERE -> R.color.crl_danger
          phone.thermal >= PowerManager.THERMAL_STATUS_MODERATE -> R.color.crl_warning
          else -> R.color.crl_ink
        },
      ),
    )

    val ae = s.lockedRange?.let { " · AE ${it.lower}–${it.upper}" } ?: ""
    val hot = if (phone.thermal >= PowerManager.THERMAL_STATUS_MODERATE) " · ${PhoneStatus.thermalLabel(phone.thermal)}" else ""
    txtVideoMeta.text = "${s.activeResolution.label}${settings.fps} · 목표 ${settings.videoBitrateKbps / 1000.0}M$ae$hot"
    val muted = if (s.isMuted) " · 음소거" else ""
    val pressed = if (settings.clickLimiter == ClickLimiter.Level.OFF) "" else " · 버튼 소리 줄이기 ${settings.clickLimiter.label}"
    txtAudioMeta.text = "${s.micLabel} · ${MicMode.labelOf(s.activeMicSource)} · " +
      "${settings.sampleRate / 1000.0}kHz ${settings.audioBitrateKbps}k$pressed$muted"

    val free = Recordings.freeBytes()
    val pending = UploadQueue.pendingCount(this)
    txtRecordMeta.text = "저장공간 ${Recordings.gigabytes(free)} · 녹화 가능 " +
      Recordings.remainingLabel(free, settings.recordBytesPerSecond) +
      if (pending > 0) " · 업로드 대기 ${pending}개" else ""
    txtRecordMeta.setTextColor(
      color(if (free < Recordings.START_MIN_FREE_BYTES) R.color.crl_warning else R.color.crl_muted),
    )

    val song = SongSpotter.describe()
    txtSongMeta.visibility = if (song != null) View.VISIBLE else View.GONE
    if (song != null) txtSongMeta.text = song

    if (streaming) {
      btnGoLive.text = "종료"
      btnGoLive.setBackgroundResource(R.drawable.crl_btn_danger)
      btnGoLive.setTextColor(color(R.color.crl_danger))
    } else {
      btnGoLive.text = "방송 시작"
      btnGoLive.setBackgroundResource(R.drawable.crl_btn_primary)
      btnGoLive.setTextColor(color(R.color.crl_accent_ink))
    }
    if (recording) {
      btnRecord.text = "녹화 중지"
      btnRecord.setBackgroundResource(R.drawable.crl_btn_danger)
      btnRecord.setTextColor(color(R.color.crl_danger))
    } else {
      btnRecord.text = "녹화"
      btnRecord.setBackgroundResource(R.drawable.crl_btn_secondary)
      btnRecord.setTextColor(color(R.color.crl_ink_2))
    }
    btnMute.text = if (s.isMuted) "음소거 해제" else "음소거"
    val busy = s.isActive
    btnSettings.isEnabled = !busy
    btnSettings.alpha = if (busy) DISABLED_ALPHA else 1f

    YouTubeChat.update(this, settings, streaming, visible)
    renderChat(force = false)
  }

  // ---------------------------------------------------------------- youtube chat

  private fun renderChat(force: Boolean) {
    if (!::chatPanel.isInitialized) return
    val chat = YouTubeChat
    val show = session.isStreaming && chat.status != YouTubeChat.Status.OFF
    chatPanel.visibility = if (show) View.VISIBLE else View.GONE
    if (!show) return

    chatStatus.text = when (chat.status) {
      YouTubeChat.Status.SEARCHING -> "라이브 찾는 중…"
      YouTubeChat.Status.LIVE -> chat.detail ?: "연결됨"
      YouTubeChat.Status.ENDED -> "방송이 끝났습니다 · 새 방송을 찾는 중입니다"
      YouTubeChat.Status.NEED_PAIRING -> "설정 → 업로드에서 서버에 연결해야 보입니다"
      else -> chat.detail ?: ""
    }
    chatStatus.setTextColor(
      color(
        when (chat.status) {
          YouTubeChat.Status.LIVE -> R.color.crl_success
          YouTubeChat.Status.QUOTA, YouTubeChat.Status.ERROR, YouTubeChat.Status.GAVE_UP -> R.color.crl_warning
          else -> R.color.crl_muted
        },
      ),
    )
    chatFold.text = if (chat.collapsed) "펼치기" else "접기"
    chatList.visibility = if (chat.collapsed) View.GONE else View.VISIBLE
    if (chat.collapsed || (!force && chat.revision == chatRevision)) return

    chatRevision = chat.revision
    val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    val recent = chat.messages.takeLast(if (portrait) 10 else 6)
    chatList.removeAllViews()
    if (recent.isEmpty() && chat.status == YouTubeChat.Status.LIVE) {
      chatList.addView(chatLine(SpannableStringBuilder("아직 채팅이 없습니다"), R.color.crl_dim))
    }
    for (m in recent) chatList.addView(chatLine(messageText(m), R.color.crl_ink_2))
  }

  /** "[₩5,000] 이름  내용": amount in warning, name tinted by role, text in ink */
  private fun messageText(m: YouTubeChat.Message): SpannableStringBuilder {
    val sb = SpannableStringBuilder()
    m.amount?.let {
      sb.append(it, ForegroundColorSpan(color(R.color.crl_warning)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      sb.append("  ")
    }
    val nameColor = when {
      m.owner -> R.color.crl_accent
      m.mod -> R.color.crl_success
      m.member -> R.color.crl_accent_soft
      else -> R.color.crl_muted
    }
    val start = sb.length
    sb.append(m.author)
    sb.setSpan(ForegroundColorSpan(color(nameColor)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    val text = m.text.ifBlank { if (m.type == "member") "멤버십 가입" else "" }
    if (text.isNotEmpty()) sb.append("  ").append(text)
    return sb
  }

  private fun chatLine(text: CharSequence, colorRes: Int) = TextView(this).apply {
    this.text = text
    setTextColor(color(colorRes))
    setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.crl_type_caption))
    maxLines = 3
    ellipsize = TextUtils.TruncateAt.END
    setPadding(0, resources.getDimensionPixelSize(R.dimen.crl_space_2), 0, 0)
  }

  private fun formatElapsed(ms: Long): String {
    val sec = ms / 1000
    return String.format(Locale.US, "%d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60)
  }

  // ---------------------------------------------------------------- utils

  private fun has(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

  private fun hasPermissions() = REQUIRED.all { has(it) }

  private fun color(res: Int): Int = ContextCompat.getColor(this, res)

  private fun toast(message: String) {
    Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
  }

  companion object {
    private const val DISABLED_ALPHA = 0.45f
    private val REQUIRED = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    /** notification permission only affects showing the "방송 중" notification */
    private val OPTIONAL = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      listOf(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      emptyList()
    }
  }
}
