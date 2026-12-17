package live.mehiz.mpvkt.ui.player

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.util.Rational
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.github.k1rakishou.fsaf.FileManager
import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import live.mehiz.mpvkt.database.entities.PlaybackStateEntity
import live.mehiz.mpvkt.databinding.PlayerLayoutBinding
import live.mehiz.mpvkt.domain.playbackstate.repository.PlaybackStateRepository
import live.mehiz.mpvkt.preferences.AdvancedPreferences
import live.mehiz.mpvkt.preferences.AudioPreferences
import live.mehiz.mpvkt.preferences.GesturePreferences
import live.mehiz.mpvkt.preferences.PlayerPreferences
import live.mehiz.mpvkt.preferences.SubtitlesPreferences
import live.mehiz.mpvkt.network.remote.RemoteRuntime
import live.mehiz.mpvkt.ui.player.PlaylistItem
import live.mehiz.mpvkt.ui.player.controls.PlayerControls
import live.mehiz.mpvkt.ui.theme.MpvKtTheme
import live.mehiz.mpvkt.ui.utils.NaturalSort
import org.koin.android.ext.android.inject
import java.io.File

@Suppress("TooManyFunctions", "LargeClass")
class PlayerActivity : AppCompatActivity() {

  private val viewModel: PlayerViewModel by viewModels<PlayerViewModel> { PlayerViewModelProviderFactory(this) }
  private val binding by lazy { PlayerLayoutBinding.inflate(layoutInflater) }
  private val playerObserver by lazy { PlayerObserver(this) }
  private val playbackStateRepository: PlaybackStateRepository by inject()
  val player by lazy { binding.player }
  val windowInsetsController by lazy { WindowCompat.getInsetsController(window, window.decorView) }
  val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
  private var mediaSession: MediaSession? = null
  private val playerPreferences: PlayerPreferences by inject()
  private val audioPreferences: AudioPreferences by inject()
  private val subtitlesPreferences: SubtitlesPreferences by inject()
  private val advancedPreferences: AdvancedPreferences by inject()
  private val gesturePreferences: GesturePreferences by inject()
  private val fileManager: FileManager by inject()
  private val remoteRuntime: RemoteRuntime by inject()

  private var fileName = ""
  private var playlistInitialized = false
  private var playlistUrls: List<String> = emptyList()
  private var playlistTitles: List<String> = emptyList()
  private var playlistStartPosition = 0
  // 本次会话已自动添加的本地字幕路径，播放列表内切换文件时据此避免重复 sub-add。
  private val loadedAutoSubtitlePaths = mutableSetOf<String>()
  // One-shot opt-in: initial loads and explicit playlist selections may resume their saved position.
  private var restorePositionOnNextFileLoaded = true
  private var remoteProfileId: String? = null
  private var remoteShareName: String? = null
  private var remoteDirectoryPath: String? = null
  private var mediaPlaybackService: MediaPlaybackService? = null
  private var serviceBound = false

  private var audioFocusRequest: AudioFocusRequest? = null
  private var restoreAudioFocus: () -> Unit = {}

  private var pipRect: android.graphics.Rect? = null
  val isPipSupported by lazy {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
      false
    } else {
      packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }
  }
  private var pipReceiver: BroadcastReceiver? = null

  private val noisyReceiver = object : BroadcastReceiver() {
    var initialized = false
    override fun onReceive(context: Context?, intent: Intent?) {
      if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
        viewModel.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    setContentView(binding.root)

    setupMPV()
    setupAudio()
    setupMediaSession()
    val initialPath = configurePlaylist(intent)
    initialPath?.let(player::playFile)
    setOrientation()

    binding.controls.setContent {
      MpvKtTheme {
        PlayerControls(
          viewModel = viewModel,
          onBackPress = ::finish,
          modifier = Modifier.onGloballyPositioned {
            val bounds = it.boundsInWindow()
            pipRect = android.graphics.Rect(
              bounds.left.roundToInt(),
              bounds.top.roundToInt(),
              bounds.right.roundToInt(),
              bounds.bottom.roundToInt(),
            )
          },
        )
      }
    }
  }

  private fun getPlayableUri(intent: Intent): String? {
    val uri = parsePathFromIntent(intent)
    return if (uri?.startsWith("content://") == true) uri.toUri().openContentFd(this) else uri
  }

  override fun onDestroy() {
    Log.d(TAG, "Exiting")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    } else {
      @Suppress("DEPRECATION") // API 24/25 无 AudioFocusRequest，只能使用监听器式 API
      audioManager.abandonAudioFocus(audioFocusChangeListener)
    }
    audioFocusRequest = null
    mediaSession?.release()
    if (noisyReceiver.initialized) {
      unregisterReceiver(noisyReceiver)
      noisyReceiver.initialized = false
    }

    player.isExiting = true
    if (isFinishing) MPVLib.command("stop")
    MPVLib.removeObserver(playerObserver)
    player.destroy()
    MPVLib.removeLogObserver(MpvLogRecorder)
    MpvLogRecorder.stop()
    remoteRuntime.closePlayback()

    super.onDestroy()
  }

  private fun configurePlaylist(playIntent: Intent): String? {
    restorePositionOnNextFileLoaded = true
    // 新 intent（含 onNewIntent）代表新的播放来源，重置去重集合以便字幕重新加载。
    loadedAutoSubtitlePaths.clear()
    remoteProfileId = playIntent.getStringExtra("smb_profile_id")
    remoteShareName = playIntent.getStringExtra("smb_share")
    remoteDirectoryPath = playIntent.getStringExtra("smb_directory_path")
    // A previous SMB item may have forced its filename as the media title.
    // Clear it before loading another intent; intent titles are reapplied below.
    MPVLib.setPropertyString("force-media-title", "")
    playlistUrls = playIntent.getStringArrayListExtra("playlist_urls") ?: emptyList()
    playlistTitles = playIntent.getStringArrayListExtra("playlist_titles") ?: emptyList()
    playlistStartPosition = playIntent.getIntExtra("playlist_start_index", 0)
      .coerceIn(0, (playlistUrls.size - 1).coerceAtLeast(0))
    var initialPath = playlistUrls.getOrNull(playlistStartPosition) ?: getPlayableUri(playIntent)
    if (playlistUrls.isEmpty()) {
      buildLocalPlaylist(initialPath)
      if (playlistUrls.isEmpty()) {
        fillSingleItemPlaylist(playIntent, initialPath)
      }
      playlistStartPosition = playlistUrls.indexOf(initialPath).takeIf { it >= 0 } ?: 0
      initialPath = playlistUrls.getOrNull(playlistStartPosition) ?: initialPath
    }
    viewModel.setPlaylist(
      playlistUrls.mapIndexed { index, source ->
        PlaylistItem(playlistTitles.getOrNull(index) ?: mediaDisplayName(source) ?: source, source)
      },
      playlistStartPosition,
    )
    return initialPath
  }

  /**
   * Intents from other apps (ACTION_VIEW/SEND) carry a single media source and no playlist extras,
   * while [buildLocalPlaylist] can only enumerate a local directory. Fall back to a one-item
   * playlist so the drawer always reflects what mpv actually plays.
   */
  private fun fillSingleItemPlaylist(playIntent: Intent, initialPath: String?) {
    val source = initialPath?.takeIf { it.isNotBlank() } ?: return
    playlistUrls = listOf(source)
    playlistTitles = listOf(getFileName(playIntent).ifBlank { mediaDisplayName(source) ?: source })
  }

  private fun buildLocalPlaylist(path: String?) {
    if (path.isNullOrBlank() || path.contains("://") || path.startsWith("fd://")) return
    val file = File(path)
    val parent = file.parentFile ?: return
    val files = parent.listFiles()?.asSequence()
      ?.filter { it.isFile && videoExtensions.contains(it.extension.lowercase()) }
      ?.sortedWith(Comparator<File> { left, right -> NaturalSort.compare(left.name, right.name) })
      ?.toList().orEmpty()
    if (files.isEmpty()) return
    playlistUrls = files.map { it.absolutePath }
    playlistTitles = files.map { it.name }
  }

  /**
   * 针对当前播放的本地文件，按目录规则加载外部字幕，每次 FILE_LOADED 调用。
   *
   * - 仅处理普通文件系统路径，http/fd 等协议路径在此跳过（SMB 字幕由 intent subs 处理）；
   * - 与 [loadedAutoSubtitlePaths] 及 intent 自带 subs 去重，播放列表内切换文件不会产生重复轨，
   *   且新视频的同名前缀字幕会在切换时补载；
   * - 当前没有选中任何字幕（sid 为空）时，第一条新字幕以 select 自动显示，其余以 auto 入列表。
   */
  private fun loadAutoSubtitles(currentPath: String?) {
    if (currentPath.isNullOrBlank() || currentPath.contains("://") || currentPath.startsWith("fd://")) return
    if (!subtitlesPreferences.autoLoadExternal.get()) return
    val file = File(currentPath)
    val parent = file.parentFile ?: return
    val allNames = parent.listFiles()
      ?.filter { it.isFile }
      ?.map { it.name }
      ?: return
    val intentSubPaths = intent.extras
      ?.takeIf { it.containsKey("subs") }
      ?.let { Utils.getParcelableArray<Uri>(it, "subs") }
      ?.mapNotNull { it.resolveUri(this) }
      .orEmpty()
      .toSet()
    resolveAutoSubtitles(allNames, file.name)
      .map { File(parent, it).absolutePath }
      .filterNot { it in loadedAutoSubtitlePaths || it in intentSubPaths }
      .forEachIndexed { index, subtitlePath ->
        loadedAutoSubtitlePaths.add(subtitlePath)
        val flag = if (index == 0 && MPVLib.getPropertyInt("sid") == null) "select" else "auto"
        MPVLib.command("sub-add", subtitlePath, flag)
      }
  }

  fun selectPlaylistItem(position: Int) {
    if (position !in playlistUrls.indices) return
    if (MPVLib.getPropertyInt("playlist-pos") == position) return
    restorePositionOnNextFileLoaded = true
    MPVLib.setPropertyInt("playlist-pos", position)
    MPVLib.setPropertyBoolean("pause", false)
  }

  fun createRemoteSubtitlePickerIntent(): Intent {
    return Intent(this, live.mehiz.mpvkt.MainActivity::class.java).apply {
      putExtra(live.mehiz.mpvkt.MainActivity.EXTRA_REMOTE_SUBTITLE_PICKER, true)
      remoteProfileId?.let { putExtra(live.mehiz.mpvkt.MainActivity.EXTRA_REMOTE_PROFILE_ID, it) }
      remoteShareName?.let { putExtra(live.mehiz.mpvkt.MainActivity.EXTRA_REMOTE_SHARE, it) }
      remoteDirectoryPath?.let { putExtra(live.mehiz.mpvkt.MainActivity.EXTRA_REMOTE_DIRECTORY_PATH, it) }
    }
  }

  private val remoteSubtitlePickerLauncher =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      if (result.resultCode == RESULT_OK) {
        result.data?.data?.let(viewModel::addSubtitle)
      }
    }

  internal fun launchRemoteSubtitlePicker() {
    remoteSubtitlePickerLauncher.launch(createRemoteSubtitlePickerIntent())
  }

  override fun onPause() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
      !isInPictureInPictureMode &&
      !playerPreferences.automaticBackgroundPlayback.get()
    ) {
      viewModel.pause()
    }
    saveVideoPlaybackState(fileName)
    super.onPause()
  }

  override fun finish() {
    setReturnIntent()
    super.finish()
  }

  override fun onStop() {
    saveVideoPlaybackState(fileName)
    if (!serviceBound && playerPreferences.automaticBackgroundPlayback.get()) {
      startBackgroundPlayback()
    } else {
      viewModel.pause()
      if (serviceBound) {
        unbindService(serviceConnection)
        serviceBound = false
      }
    }
    window.attributes.screenBrightness.let {
      if (playerPreferences.rememberBrightness.get() && it != -1f) {
        playerPreferences.defaultBrightness.set(it)
      }
    }
    super.onStop()
  }

  @SuppressLint("NewApi")
  override fun onUserLeaveHint() {
    if (isPipSupported && viewModel.paused == false && playerPreferences.automaticallyEnterPip.get()) {
      enterPip()
    }
    super.onUserLeaveHint()
  }

  @SuppressLint("NewApi")
  @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // onBackPressed 已被 OnBackPressedDispatcher 取代，低版本兼容仍需保留
  override fun onBackPressed() {
    if (isPipSupported && viewModel.paused == false && playerPreferences.automaticallyEnterPip.get()) {
      if (viewModel.sheetShown.value == Sheets.None && viewModel.panelShown.value == Panels.None) {
        enterPip()
      }
    } else {
      super.onBackPressed()
    }
  }

  override fun onStart() {
    super.onStart()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isPipSupported) {
      setPictureInPictureParams(createPipParams())
    }
    WindowCompat.setDecorFitsSystemWindows(window, false)
    window.setFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
    windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())
    windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      window.attributes.layoutInDisplayCutoutMode = if (playerPreferences.drawOverDisplayCutout.get()) {
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      } else {
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
      }
    }

    if (playerPreferences.rememberBrightness.get()) {
      playerPreferences.defaultBrightness.get().let {
        if (it != -1f) viewModel.changeBrightnessTo(it)
      }
    }

    if (serviceBound) {
      endBackgroundPlayback()
    }
  }

  private fun copyMPVAssets() {
    Utils.copyAssets(this@PlayerActivity)
    copyMPVScripts()
    copyMPVConfigFiles()
    // fonts can be lazily loaded
    lifecycleScope.launch(Dispatchers.IO) {
      copyMPVFonts()
    }
  }

  private fun setupMPV() {
    copyMPVAssets()
    MPVLib.attachInstance(player.mpv)
    // 在 initialize 之前挂上日志监听，才能把 mpv 初始化阶段的输出也写入 mpv.log
    MpvLogRecorder.start(this)
    MPVLib.addLogObserver(MpvLogRecorder)
    player.initialize(filesDir.path, cacheDir.path)
    MPVLib.addObserver(playerObserver)
  }

  private fun setupAudio() {
    audioPreferences.audioChannels.get().let { MPVLib.setPropertyString(it.property, it.value) }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build(),
        )
        .setOnAudioFocusChangeListener(audioFocusChangeListener)
        .build()
      if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
        audioFocusRequest = request
      }
    } else {
      @Suppress("DEPRECATION") // API 24/25 无 AudioFocusRequest，只能使用监听器式 API
      audioManager.requestAudioFocus(
        audioFocusChangeListener,
        AudioManager.STREAM_MUSIC,
        AudioManager.AUDIOFOCUS_GAIN,
      )
    }
  }

  private fun copyMPVConfigFiles() {
    val applicationPath = filesDir.path
    try {
      val mpvConf = fileManager.fromUri(advancedPreferences.mpvConfStorageUri.get().toUri())
        ?: error("User hasn't set any mpvConfig directory")
      if (!fileManager.exists(mpvConf)) error("Couldn't access mpv configuration directory")
      fileManager.copyDirectoryWithContent(mpvConf, fileManager.fromPath(applicationPath), true)
    } catch (e: Exception) {
      File("$applicationPath/mpv.conf")
        .also { if (!it.exists()) it.createNewFile() }
        .writeText(advancedPreferences.mpvConf.get())
      File("$applicationPath/input.conf")
        .also { if (!it.exists()) it.createNewFile() }
        .writeText(advancedPreferences.inputConf.get())
      Log.e("PlayerActivity", "Couldn't copy mpv configuration files: ${e.message}")
    }
  }

  private fun copyMPVScripts() {
    val mpvktLua = assets.open("mpvkt.lua")
    val applicationPath = filesDir.path

    val scriptsDir = fileManager.createDir(fileManager.fromPath(applicationPath), "scripts")!!

    fileManager.deleteContent(scriptsDir)

    File("$scriptsDir/mpvkt.lua")
      .also { if (!it.exists()) it.createNewFile() }
      .writeText(mpvktLua.bufferedReader().readText())
  }

  private fun copyMPVFonts() {
    try {
      val cachePath = cacheDir.path
      val fontsDir = fileManager.fromUri(subtitlesPreferences.fontsFolder.get().toUri())
        ?: error("User hasn't set any fonts directory")
      if (!fileManager.exists(fontsDir)) error("Couldn't access fonts directory")

      val destDir = fileManager.fromPath("$cachePath/fonts")
      if (!fileManager.exists(destDir)) fileManager.createDir(fileManager.fromPath(cachePath), "fonts")

      if (fileManager.findFile(destDir, "subfont.ttf") == null) {
        resources.assets.open("subfont.ttf")
          .copyTo(File("$cachePath/fonts/subfont.ttf").outputStream())
      }

      fileManager.copyDirectoryWithContent(fontsDir, destDir, false)
    } catch (e: Exception) {
      Log.e("PlayerActivity", "Couldn't copy fonts to application directory: ${e.message}")
    }
  }

  private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener {
    when (it) {
      AudioManager.AUDIOFOCUS_LOSS,
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
      -> {
        val oldRestore = restoreAudioFocus
        val wasPlayerPaused = viewModel.paused ?: false
        viewModel.pause()
        restoreAudioFocus = {
          oldRestore()
          if (!wasPlayerPaused) viewModel.unpause()
        }
      }

      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
        MPVLib.command("multiply", "volume", "0.5")
        restoreAudioFocus = {
          MPVLib.command("multiply", "volume", "2")
        }
      }

      AudioManager.AUDIOFOCUS_GAIN -> {
        restoreAudioFocus()
        restoreAudioFocus = {}
      }

      AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
        Log.d("PlayerActivity", "didn't get audio focus")
      }
    }
  }

  override fun onResume() {
    super.onResume()

    viewModel.currentVolume.update {
      audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).also {
        if (it < viewModel.maxVolume) viewModel.changeMPVVolumeTo(100)
      }
    }
  }

  private val serviceConnection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
      val binder = service as MediaPlaybackService.MediaPlaybackBinder
      mediaPlaybackService = binder.getService()
      serviceBound = true

      fileName.let { title ->
        val artist = MPVLib.getPropertyString("metadata/artist") ?: ""
        mediaPlaybackService?.setMediaInfo(title = title, artist = artist, thumbnail = MPVLib.grabThumbnail(1080))
      }
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      mediaPlaybackService = null
      serviceBound = false
    }
  }

  private fun startBackgroundPlayback() {
    val intent = Intent(this, MediaPlaybackService::class.java)
    startService(intent)
    bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
  }

  private fun endBackgroundPlayback() {
    stopService(Intent(this, MediaPlaybackService::class.java))
    mediaPlaybackService = null
    serviceBound = false
  }

  private fun setIntentExtras(extras: Bundle?) {
    if (extras == null) return

    extras.getString("title")?.let { MPVLib.setPropertyString("force-media-title", it) }
    MPVLib.setPropertyInt("time-pos", extras.getInt("position", 0) / 1000)

    // subtitles
    if (extras.containsKey("subs")) {
      val subList = Utils.getParcelableArray<Uri>(extras, "subs")
      val subsToEnable = Utils.getParcelableArray<Uri>(extras, "subs.enable")

      for (suburi in subList) {
        val subfile = suburi.resolveUri(this) ?: continue
        val flag = if (subsToEnable.any { it == suburi }) "select" else "auto"

        Log.v(TAG, "Adding subtitles from intent extras: $subfile")
        MPVLib.command("sub-add", subfile, flag)
      }
    }

    extras.getStringArray("headers")?.let { headers ->
      if (headers[0].startsWith("User-Agent", true)) MPVLib.setPropertyString("user-agent", headers[1])
      val headersString = headers.asSequence().drop(2).chunked(2).associate { it[0] to it[1] }
        .map { "${it.key}: ${it.value.replace(",", "\\,")}" }.joinToString(",")
      MPVLib.setPropertyString("http-header-fields", headersString)
    }
  }

  @Suppress("NestedBlockDepth")
  private fun parsePathFromIntent(intent: Intent): String? {
    return when (intent.action) {
      Intent.ACTION_VIEW -> intent.data?.resolveUri(this)
      Intent.ACTION_SEND -> {
        if (intent.hasExtra(Intent.EXTRA_STREAM)) {
          IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)!!.resolveUri(this)
        } else {
          intent.getStringExtra(Intent.EXTRA_TEXT)?.let {
            val uri = it.trim().toUri()
            if (uri.isHierarchical && !uri.isRelative) uri.resolveUri(this) else null
          }
        }
      }

      else -> intent.getStringExtra("uri")
    }
  }

  /** The raw media source carried by the intent, before it is resolved into a playable path. */
  private fun rawSourceOf(intent: Intent): String? = when (intent.action) {
    Intent.ACTION_VIEW -> intent.data?.toString()
    Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.toString()
      ?: intent.getStringExtra(Intent.EXTRA_TEXT)
    else -> intent.getStringExtra("uri")
  }

  private fun getFileName(intent: Intent): String {
    val uri = if (intent.type == "text/plain") {
      intent.getStringExtra(Intent.EXTRA_TEXT)?.toUri()
    } else {
      (intent.data ?: IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
    }
    val contentUri = uri?.takeIf { it.scheme == "content" }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && contentUri != null) {
      // The provider's DISPLAY_NAME is more trustworthy than the uri's last path segment, which
      // for document uris is just an opaque id.
      val displayName = runCatching {
        contentResolver.query(contentUri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null)
          ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
      }.getOrNull()
      mediaDisplayName(displayName)?.let { return it }
      // SAF document uri 形如 .../document/primary%3AMovies%2Ffoo.mp4，document id 末尾就是真实文件名；
      // 而 MediaStore 的纯数字 id（.../video/media/142）不是文件名，交给后面的逻辑丢弃。
      val documentName = runCatching { DocumentsContract.getDocumentId(contentUri) }
        .getOrNull()
        ?.substringAfterLast('/')
        ?.substringAfterLast(':')
        ?.takeUnless { name -> name.isBlank() || name.all { it.isDigit() } }
      documentName?.let { return it }
    }
    mediaDisplayName(rawSourceOf(intent))?.takeUnless { name -> name.all { it.isDigit() } }?.let { return it }
    return uri?.lastPathSegment?.substringAfterLast("/") ?: uri?.path ?: ""
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      if (!isInPictureInPictureMode) {
        viewModel.changeVideoAspect(playerPreferences.videoAspect.get())
      } else {
        viewModel.hideControls()
      }
    }
    super.onConfigurationChanged(newConfig)
  }

  // a bunch of observers
  @Suppress("UnusedParameter")
  internal fun onObserverEvent(property: String, value: Long) {
    if (player.isExiting) return
  }

  @Suppress("UnusedParameter")
  internal fun onObserverEvent(property: String) {
    if (player.isExiting) return
  }

  internal fun onObserverEvent(property: String, value: Boolean) {
    if (player.isExiting) return
    when (property) {
      "pause" if value -> window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      "pause" -> window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      "eof-reached" if value && playerPreferences.closeAfterReachingEndOfVideo.get() -> finishAndRemoveTask()
    }
  }

  internal fun onObserverEvent(property: String, value: String) {
    if (player.isExiting) return
    when (property.substringBeforeLast("/")) {
      "user-data/mpvkt" -> viewModel.handleLuaInvocation(property, value)
    }
  }

  @Suppress("UnusedParameter")
  internal fun onObserverEvent(property: String, value: MPVNode) {
    if (player.isExiting) return
  }

  @SuppressLint("NewApi")
  @Suppress("UnusedParameter")
  internal fun onObserverEvent(property: String, value: Double) {
    if (player.isExiting) return
    when (property) {
      "video-params/aspect" -> if (isPipSupported) createPipParams()
    }
  }

  internal fun event(eventId: Int) {
    if (player.isExiting) return
    when (eventId) {
      MPVLib.mpvEventId.MPV_EVENT_FILE_LOADED -> {
        val initializingPlaylist = !playlistInitialized && playlistUrls.isNotEmpty()
        if (initializingPlaylist) {
          playlistUrls.forEachIndexed { index, source ->
            if (index != playlistStartPosition) MPVLib.command("loadfile", source, "append")
          }
          if (playlistStartPosition > 0) {
            MPVLib.command("playlist-move", "0", playlistStartPosition.toString())
          }
          MPVLib.setPropertyString("loop-playlist", if (playerPreferences.repeatPlaylist.get()) "inf" else "no")
          playlistInitialized = true
        }
        val playlistPosition = if (initializingPlaylist) {
          playlistStartPosition
        } else {
          MPVLib.getPropertyInt("playlist-pos") ?: 0
        }
        val restorePosition = restorePositionOnNextFileLoaded
        restorePositionOnNextFileLoaded = false
        val currentSource = playlistUrls.getOrNull(playlistPosition)
        fileName = playlistTitles.getOrNull(playlistPosition) ?: getFileName(intent)
        viewModel.setPlaylistPosition(playlistPosition)
        setIntentExtras(intent.extras)
        loadAutoSubtitles(currentSource)
        if (!restorePosition) MPVLib.setPropertyInt("time-pos", 0)
        applyMediaTitle(currentSource)
        lifecycleScope.launch(Dispatchers.IO) {
          loadVideoPlaybackState(fileName, restorePosition)
        }
        setOrientation()
        viewModel.changeVideoAspect(playerPreferences.videoAspect.get())
      }

      MPVLib.mpvEventId.MPV_EVENT_PLAYBACK_RESTART -> player.isExiting = false
    }
  }

  /**
   * 左上角标题读取的是 mpv 的 `media-title`，但该属性只读（`setPropertyString` 无效），
   * 真正可写的是 `force-media-title`。本地文件若内嵌了 title 元数据，或经 `fd://<n>` 打开时
   * mpv 退回的 filename 只是 fd 数字，标题就会显示成元数据/数字而非真实文件名；这里统一强制为文件名。
   * SMB 等远程代理流的 URL 是内部生成的，也使用文件名。外部 intent 显式传入的 title 优先级更高，
   * 已由 [setIntentExtras] 处理。
   */
  private fun applyMediaTitle(source: String?) {
    if (fileName.isBlank()) return
    if (!intent.extras?.getString("title").isNullOrEmpty()) return
    if (remoteProfileId != null || isLocalSource(source)) {
      MPVLib.setPropertyString("force-media-title", fileName)
    }
  }

  /** 普通文件路径和 content:// 解析出的 fd:// 属于本地文件；网络流保留 mpv 自己的标题。 */
  private fun isLocalSource(source: String?): Boolean {
    if (source.isNullOrBlank()) return false
    return !source.contains("://") || source.startsWith("fd://")
  }

  private fun saveVideoPlaybackState(mediaTitle: String) {
    if (mediaTitle.isBlank()) return
    lifecycleScope.launch(Dispatchers.IO) {
      val oldState = playbackStateRepository.getVideoDataByTitle(fileName)
      Log.d(TAG, "Saving playback state")
      playbackStateRepository.upsert(
        PlaybackStateEntity(
          mediaTitle = mediaTitle,
          lastPosition = if (playerPreferences.savePositionOnQuit.get()) {
            val pos = viewModel.pos ?: 0
            val duration = viewModel.duration ?: 0
            if (pos < duration - 1) pos else 0
          } else {
            oldState?.lastPosition ?: 0
          },
          playbackSpeed = MPVLib.getPropertyDouble("speed")!!,
          sid = player.sid,
          subDelay = (MPVLib.getPropertyDouble("sub-delay")!! * 1000).toInt(),
          subSpeed = MPVLib.getPropertyDouble("sub-speed")!!,
          secondarySid = player.secondarySid,
          secondarySubDelay = (MPVLib.getPropertyDouble("secondary-sub-delay")!! * 1000).toInt(),
          aid = player.aid,
          audioDelay = (MPVLib.getPropertyDouble("audio-delay")!! * 1000).toInt(),
        ),
      )
    }
  }

  private suspend fun loadVideoPlaybackState(mediaTitle: String, restorePosition: Boolean) {
    if (mediaTitle.isBlank()) return
    val state = playbackStateRepository.getVideoDataByTitle(mediaTitle)
    val getDelay: (Int, Int?) -> Double = { preferenceDelay, stateDelay ->
      (stateDelay ?: preferenceDelay) / 1000.0
    }
    val subDelay = getDelay(subtitlesPreferences.defaultSubDelay.get(), state?.subDelay)
    val secondarySubDelay = getDelay(subtitlesPreferences.defaultSecondarySubDelay.get(), state?.secondarySubDelay)
    val audioDelay = getDelay(audioPreferences.defaultAudioDelay.get(), state?.audioDelay)
    state?.let {
      player.sid = it.sid
      player.secondarySid = it.secondarySid
      player.aid = it.aid
      MPVLib.setPropertyDouble("sub-delay", subDelay)
      MPVLib.setPropertyDouble("sub-delay", secondarySubDelay)
      MPVLib.setPropertyDouble("sub-delay", it.playbackSpeed)
      MPVLib.setPropertyDouble("audio-delay", audioDelay)
    }
    if (restorePosition && playerPreferences.savePositionOnQuit.get()) {
      state?.lastPosition?.let { if (it != 0) MPVLib.setPropertyInt("time-pos", it) }
    }
    MPVLib.setPropertyDouble("sub-speed", state?.subSpeed ?: subtitlesPreferences.defaultSubSpeed.get().toDouble())
  }

  private fun setReturnIntent() {
    Log.d(TAG, "setting return intent")
    setResult(
      RESULT_OK,
      Intent(RESULT_INTENT).apply {
        viewModel.pos?.let { putExtra("position", it * 1000) }
        viewModel.duration?.let { putExtra("duration", it * 1000) }
      },
    )
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)

    setIntent(intent)
    playlistInitialized = false
    configurePlaylist(intent)?.let { MPVLib.command("loadfile", it, "replace") }
  }

  @Suppress("DEPRECATION") // API 24/25 仅有无参版本；O 及以上使用带 PictureInPictureParams 的版本
  internal fun enterPip() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      enterPictureInPictureMode(createPipParams())
    } else {
      enterPictureInPictureMode()
    }
  }

  @RequiresApi(Build.VERSION_CODES.O)
  fun createPipParams(): PictureInPictureParams {
    val builder = PictureInPictureParams.Builder()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      builder.setTitle(MPVLib.getPropertyString("media-title") ?: fileName)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val autoEnter = playerPreferences.automaticallyEnterPip.get()
      builder.setAutoEnterEnabled(viewModel.paused == false && autoEnter)
      builder.setSeamlessResizeEnabled(viewModel.paused == false && autoEnter)
    }
    builder.setActions(createPipActions(this, viewModel.paused == true))
    builder.setSourceRectHint(pipRect)
    MPVLib.getPropertyInt("video-params/h")?.let {
      val height = it
      val width = it * player.getVideoOutAspect()!!
      val rational = Rational(height, width.toInt()).toFloat()
      if (rational in 0.42..2.38) builder.setAspectRatio(Rational(width.toInt(), height))
    }
    return builder.build()
  }

  override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
    if (!isInPictureInPictureMode) {
      pipReceiver?.let {
        unregisterReceiver(pipReceiver)
        pipReceiver = null
      }
      super.onPictureInPictureModeChanged(false, newConfig)
      return
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      setPictureInPictureParams(createPipParams())
    }
    viewModel.hideControls()
    viewModel.hideSeekBar()
    viewModel.isBrightnessSliderShown.update { false }
    viewModel.isVolumeSliderShown.update { false }
    viewModel.sheetShown.update { Sheets.None }
    viewModel.closePlaylist()
    pipReceiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null || intent.action != PIP_INTENTS_FILTER) return
        when (intent.getIntExtra(PIP_INTENT_ACTION, 0)) {
          PIP_PAUSE -> viewModel.pause()
          PIP_PLAY -> viewModel.unpause()
          PIP_FF -> viewModel.handleRightDoubleTap()
          PIP_FR -> viewModel.handleLeftDoubleTap()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          setPictureInPictureParams(createPipParams())
        }
      }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER), RECEIVER_NOT_EXPORTED)
    } else {
      registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER))
    }
    super.onPictureInPictureModeChanged(true, newConfig)
  }

  private fun setOrientation() {
    requestedOrientation = when (playerPreferences.orientation.get()) {
      PlayerOrientation.Free -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
      PlayerOrientation.Video -> if ((player.getVideoOutAspect() ?: 0.0) > 1.0) {
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
      } else {
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
      }

      PlayerOrientation.Portrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
      PlayerOrientation.ReversePortrait -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
      PlayerOrientation.SensorPortrait -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
      PlayerOrientation.Landscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
      PlayerOrientation.ReverseLandscape -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
      PlayerOrientation.SensorLandscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }
  }

  override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
    when (keyCode) {
      KeyEvent.KEYCODE_VOLUME_UP -> {
        viewModel.changeVolumeBy(1)
        viewModel.displayVolumeSlider()
      }

      KeyEvent.KEYCODE_VOLUME_DOWN -> {
        viewModel.changeVolumeBy(-1)
        viewModel.displayVolumeSlider()
      }

      KeyEvent.KEYCODE_DPAD_RIGHT -> viewModel.handleLeftDoubleTap()
      KeyEvent.KEYCODE_DPAD_LEFT -> viewModel.handleRightDoubleTap()
      KeyEvent.KEYCODE_SPACE -> viewModel.pauseUnpause()
      KeyEvent.KEYCODE_MEDIA_STOP -> finishAndRemoveTask()

      KeyEvent.KEYCODE_MEDIA_REWIND -> viewModel.handleLeftDoubleTap()
      KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> viewModel.handleRightDoubleTap()

      // other keys should be bound by the user in input.conf ig
      else -> {
        event?.let { player.onKey(it) }
        super.onKeyDown(keyCode, event)
      }
    }
    return true
  }

  override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
    if (player.onKey(event!!)) return true
    return super.onKeyUp(keyCode, event)
  }

  private fun setupMediaSession() {
    val previousAction = gesturePreferences.mediaPreviousGesture.get()
    val playAction = gesturePreferences.mediaPlayGesture.get()
    val nextAction = gesturePreferences.mediaNextGesture.get()

    mediaSession = MediaSession(this, "PlayerActivity").apply {
      setCallback(
        object : MediaSession.Callback() {
          override fun onPlay() {
            when (playAction) {
              SingleActionGesture.None -> {}
              SingleActionGesture.Seek -> {}
              SingleActionGesture.PlayPause -> {
                super.onPlay()
                viewModel.unpause()
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
              }

              SingleActionGesture.Custom -> {
                MPVLib.command("keypress", CustomKeyCodes.MediaPlay.keyCode)
              }
            }
          }

          override fun onPause() {
            when (playAction) {
              SingleActionGesture.None -> {}
              SingleActionGesture.Seek -> {}
              SingleActionGesture.PlayPause -> {
                super.onPause()
                viewModel.pause()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
              }

              SingleActionGesture.Custom -> {
                MPVLib.command("keypress", CustomKeyCodes.MediaPlay.keyCode)
              }
            }
          }

          override fun onSkipToPrevious() {
            when (previousAction) {
              SingleActionGesture.None -> {}
              SingleActionGesture.Seek -> {
                viewModel.leftSeek()
              }

              SingleActionGesture.PlayPause -> {
                viewModel.pauseUnpause()
              }

              SingleActionGesture.Custom -> {
                MPVLib.command("keypress", CustomKeyCodes.MediaPrevious.keyCode)
              }
            }
          }

          override fun onSkipToNext() {
            when (nextAction) {
              SingleActionGesture.None -> {}
              SingleActionGesture.Seek -> {
                viewModel.rightSeek()
              }

              SingleActionGesture.PlayPause -> {
                viewModel.pauseUnpause()
              }

              SingleActionGesture.Custom -> {
                MPVLib.command("keypress", CustomKeyCodes.MediaNext.keyCode)
              }
            }
          }

          override fun onStop() {
            super.onStop()
            isActive = false
            this@PlayerActivity.onStop()
          }
        },
      )
      setPlaybackState(
        PlaybackState.Builder()
          .setActions(
            PlaybackState.ACTION_PLAY or
              PlaybackState.ACTION_PAUSE or
              PlaybackState.ACTION_STOP or
              PlaybackState.ACTION_SKIP_TO_PREVIOUS or
              PlaybackState.ACTION_SKIP_TO_NEXT,
          )
          .build(),
      )
      isActive = true
    }

    val filter = IntentFilter().apply { addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY) }
    registerReceiver(noisyReceiver, filter)
    noisyReceiver.initialized = true
  }

  companion object {
    // action of result intent
    private const val RESULT_INTENT = "live.mehiz.mpvkt.ui.player.PlayerActivity.result"
  }
}

const val TAG = "mpvKt"
