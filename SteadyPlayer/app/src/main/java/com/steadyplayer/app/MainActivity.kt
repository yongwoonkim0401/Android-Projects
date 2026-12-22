package com.steadyplayer.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.tabs.TabLayout
import com.google.common.util.concurrent.ListenableFuture
import com.steadyplayer.app.databinding.ActivityMainBinding
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val adapter = MediaAdapter(::onItemClicked)
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private var audio: List<MediaEntry> = emptyList()
    private var video: List<MediaEntry> = emptyList()
    private var showingVideo = false
    // Android 13+ grants music and video access separately, so track them per tab.
    private var hasAudioPerm = false
    private var hasVideoPerm = false
    private val hasPermission: Boolean
        get() = if (showingVideo) hasVideoPerm else hasAudioPerm
    private var askedPermissionOnce = false
    private var libraryLoaded = false
    /** Android 14+ "allow limited access": only user-picked videos are visible. */
    private var videoPartial = false

    /** Load failure message per tab (shown instead of a silent empty list). */
    private var audioError: String? = null
    private var videoError: String? = null

    /** Opened folder per tab (null = folder list). */
    private var audioFolder: String? = null
    private var videoFolder: String? = null
    /** Files currently listed (when a folder is open), in list order. */
    private var shownEntries: List<MediaEntry> = emptyList()
    /** Uri string -> folder key, for highlighting the playing song's folder. */
    private var folderRowKeys: Map<String, String> = emptyMap()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pendingExternalAudio: Uri? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshPermissionAndLoad() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        setSupportActionBar(b.toolbar)

        b.list.layoutManager = LinearLayoutManager(this)
        b.list.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))
        b.list.adapter = adapter

        b.tabs.addTab(b.tabs.newTab().setText(R.string.tab_audio))
        b.tabs.addTab(b.tabs.newTab().setText(R.string.tab_video))
        b.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                showingVideo = tab.position == 1
                saveUiState()
                showCurrentList()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        onBackPressedDispatcher.addCallback(this, backToFolders)
        // Back where the user left off: rotation state first, else the last app session's.
        if (savedInstanceState != null) {
            audioFolder = savedInstanceState.getString(KEY_AUDIO_FOLDER)
            videoFolder = savedInstanceState.getString(KEY_VIDEO_FOLDER)
        } else {
            audioFolder = Prefs.uiAudioFolder(this)
            videoFolder = Prefs.uiVideoFolder(this)
        }
        if (Prefs.uiTab(this) == 1) b.tabs.getTabAt(1)?.select() // fires the listener above

        b.emptyText.setOnClickListener {
            when {
                !hasPermission -> onPermissionMessageTapped()
                showingVideo && videoPartial -> requestFullVideoAccess()
            }
        }
        b.partialBanner.setOnClickListener { requestFullVideoAccess() }
        setupControls()

        handleViewIntent(intent)
        refreshPermissionAndLoad()
        if (!hasAudioPerm || !hasVideoPerm) requestPermissions()
    }

    override fun onRestart() {
        super.onRestart()
        // Coming back (e.g. from system settings): pick up newly granted access or a changed
        // "limited access" selection. One MediaStore query on a background thread — cheap.
        refreshPermissionAndLoad()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    /** "Open with SteadyPlayer" from a file manager for an audio file. */
    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { uri ->
                pendingExternalAudio = uri
                controller?.let { playPendingExternal(it) }
            }
        }
    }

    // ---------------------------------------------------------------- permissions & loading

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissions() {
        val missing = requiredPermissions().filterNot(::granted)
        if (missing.isEmpty()) return
        askedPermissionOnce = true
        permissionLauncher.launch(missing.toTypedArray())
    }

    /** The permission this tab needs (Android 13+ splits audio / video). */
    private fun tabPermission(): String = when {
        Build.VERSION.SDK_INT < 33 -> Manifest.permission.READ_EXTERNAL_STORAGE
        showingVideo -> Manifest.permission.READ_MEDIA_VIDEO
        else -> Manifest.permission.READ_MEDIA_AUDIO
    }

    /**
     * Ask again, or — if the user already chose "don't allow" twice and Android won't show the
     * dialog any more — open this app's settings page so they can allow it there.
     */
    private fun onPermissionMessageTapped() {
        if (askedPermissionOnce && !shouldShowRequestPermissionRationale(tabPermission())) {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        } else {
            requestPermissions()
        }
    }

    /**
     * Android 14+: with "limited access" only, ask again with both permissions together — the
     * system then shows the picker again with an "Allow all" option.
     */
    private fun requestFullVideoAccess() {
        askedPermissionOnce = true
        permissionLauncher.launch(
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        )
    }

    private fun updatePermissionFlags() {
        if (Build.VERSION.SDK_INT >= 33) {
            hasAudioPerm = granted(Manifest.permission.READ_MEDIA_AUDIO)
            val fullVideo = granted(Manifest.permission.READ_MEDIA_VIDEO)
            // Android 14+ "limited access": we can list only the videos the user picked.
            videoPartial = !fullVideo && Build.VERSION.SDK_INT >= 34 &&
                granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            hasVideoPerm = fullVideo || videoPartial
        } else {
            val ok = granted(Manifest.permission.READ_EXTERNAL_STORAGE)
            hasAudioPerm = ok
            hasVideoPerm = ok
        }
    }

    private fun refreshPermissionAndLoad() {
        updatePermissionFlags()
        if (hasAudioPerm || hasVideoPerm) loadLibrary() else showCurrentList()
    }

    private fun loadLibrary() {
        val wantAudio = hasAudioPerm
        val wantVideo = hasVideoPerm
        io.execute {
            val a = if (wantAudio) runCatching { MediaLibrary.loadAudio(this) } else Result.success(emptyList())
            val v = if (wantVideo) runCatching { MediaLibrary.loadVideo(this) } else Result.success(emptyList())
            a.exceptionOrNull()?.let { Log.e(TAG, "audio list load failed", it) }
            v.exceptionOrNull()?.let { Log.e(TAG, "video list load failed", it) }
            ui.post {
                audio = a.getOrDefault(emptyList())
                video = v.getOrDefault(emptyList())
                audioError = a.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                videoError = v.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                libraryLoaded = true
                // A remembered folder that no longer has files (moved/deleted) -> back to the list.
                if (audioFolder != null && audioFolder != MediaLibrary.ALL_KEY && audio.none { it.folder == audioFolder }) audioFolder = null
                if (videoFolder != null && videoFolder != MediaLibrary.ALL_KEY && video.none { it.folder == videoFolder }) videoFolder = null
                showCurrentList()
            }
        }
    }

    // ---------------------------------------------------------------- folder / file lists

    private val openFolder: String?
        get() = if (showingVideo) videoFolder else audioFolder

    private fun setOpenFolder(key: String?) {
        if (showingVideo) videoFolder = key else audioFolder = key
        saveUiState()
    }

    private fun saveUiState() = Prefs.saveUi(this, if (showingVideo) 1 else 0, audioFolder, videoFolder)

    /**
     * Each tab has two levels: the folder list, and the files of one opened folder.
     * The first folder row is a pseudo-folder holding every file.
     */
    private fun showCurrentList() {
        val all = if (showingVideo) video else audio
        val folderKey = openFolder
        val unit = getString(if (showingVideo) R.string.unit_video else R.string.unit_audio)

        if (folderKey == null) {
            shownEntries = emptyList()
            val folders = MediaLibrary.folders(all)
            folderRowKeys = all.associate { it.uri.toString() to it.folder }
            val allRow = Row(
                key = MediaLibrary.ALL_KEY,
                title = getString(if (showingVideo) R.string.all_video else R.string.all_audio),
                subtitle = getString(R.string.folder_count, folders.size),
                trailing = "${all.size}$unit",
                isFolder = true,
            )
            adapter.items = if (all.isEmpty()) emptyList() else listOf(allRow) + folders.map { f ->
                Row(
                    key = f.key,
                    title = f.name,
                    subtitle = f.path,
                    trailing = "${f.count}$unit",
                    isFolder = true,
                )
            }
        } else {
            shownEntries = MediaLibrary.entriesIn(all, folderKey)
            adapter.items = shownEntries.map { e ->
                Row(
                    key = e.uri.toString(),
                    title = e.title,
                    subtitle = e.subtitle,
                    trailing = MediaLibrary.formatDuration(e.durationMs),
                    isFolder = false,
                )
            }
        }

        // Toolbar: folder name + up arrow inside a folder, app name at the top level.
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(folderKey != null)
            title = when (folderKey) {
                null -> getString(R.string.app_name)
                MediaLibrary.ALL_KEY -> getString(if (showingVideo) R.string.all_video else R.string.all_audio)
                else -> MediaLibrary.folderDisplayName(folderKey)
            }
            subtitle = if (folderKey != null) "${shownEntries.size}$unit" else null
        }
        backToFolders.isEnabled = folderKey != null
        invalidateOptionsMenu()
        refreshHighlight()

        b.partialBanner.visibility = if (showingVideo && videoPartial) View.VISIBLE else View.GONE

        when {
            !hasPermission -> {
                b.emptyText.visibility = View.VISIBLE
                b.emptyText.setText(if (showingVideo) R.string.need_permission_video else R.string.need_permission_audio)
            }
            (if (showingVideo) videoError else audioError) != null -> {
                b.emptyText.visibility = View.VISIBLE
                b.emptyText.text = getString(R.string.load_failed, if (showingVideo) videoError else audioError)
            }
            adapter.items.isEmpty() -> {
                b.emptyText.visibility = View.VISIBLE
                b.emptyText.setText(if (showingVideo) R.string.empty_video else R.string.empty_audio)
            }
            else -> b.emptyText.visibility = View.GONE
        }
    }

    private fun onItemClicked(position: Int) {
        val row = adapter.items.getOrNull(position) ?: return
        if (row.isFolder) {
            setOpenFolder(row.key)
            showCurrentList()
            b.list.scrollToPosition(0)
            return
        }
        if (showingVideo) {
            val e = shownEntries[position]
            startActivity(
                Intent(this, VideoActivity::class.java)
                    .setData(e.uri)
                    .putExtra(VideoActivity.EXTRA_TITLE, e.title)
            )
        } else {
            // The play queue is the opened folder, starting from the tapped song.
            playQueue(shownEntries, position, shuffle = null)
        }
    }

    private fun playQueue(entries: List<MediaEntry>, start: Int, shuffle: Boolean?) {
        val c = controller ?: return
        if (entries.isEmpty()) return
        shuffle?.let { c.shuffleModeEnabled = it } // null = keep the shuffle button state
        c.setMediaItems(entries.map { it.toMediaItem() }, start, 0L)
        c.prepare()
        c.play()
    }

    private fun closeFolder() {
        setOpenFolder(null)
        showCurrentList()
    }

    /** Highlight the playing song, or (in the folder list) the folder it came from. */
    private fun refreshHighlight() {
        val playing = if (showingVideo) null else controller?.currentMediaItem?.mediaId
        adapter.playingKey = when {
            playing == null -> null
            openFolder == null -> folderRowKeys[playing]
            else -> playing
        }
    }

    private val backToFolders = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeFolder()
    }

    override fun onSupportNavigateUp(): Boolean {
        closeFolder()
        return true
    }

    private fun MediaEntry.toMediaItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(uri.toString())
            .setUri(uri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(subtitle)
                    .build()
            )
            .build()

    private fun playPendingExternal(c: MediaController) {
        val uri = pendingExternalAudio ?: return
        pendingExternalAudio = null
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: uri.toString()
        c.setMediaItem(MediaEntry(0, uri, name, "", 0).toMediaItem())
        c.prepare()
        c.play()
    }

    // ---------------------------------------------------------------- controller connection

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) return@addListener
            val c = runCatching { future.get() }.getOrNull() ?: return@addListener
            controller = c
            c.addListener(playerListener)
            updateNowPlaying(c)
            updateControls()
            playPendingExternal(c)
            restartStatusTicker()
            invalidateOptionsMenu()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        saveUiState() // tab + open folders, also when the app is closed from recents
        ui.removeCallbacks(statusTicker)
        controller?.removeListener(playerListener)
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            // Only redraw for events that change what's shown (not for every position update).
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                )
            ) {
                updateNowPlaying(player)
            }
            if (events.containsAny(
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                )
            ) {
                updateControls()
            }
            if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) restartStatusTicker()
            if (events.containsAny(
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_TIMELINE_CHANGED,
                )
            ) {
                invalidateOptionsMenu() // toolbar ▶ / ❚❚
            }
        }
    }

    /** Runs one status update now; it keeps repeating only while music is playing. */
    private fun restartStatusTicker() {
        ui.removeCallbacks(statusTicker)
        ui.post(statusTicker)
    }

    private fun updateNowPlaying(p: Player) {
        val item = p.currentMediaItem
        val md = p.mediaMetadata
        b.nowTitle.text = md.title ?: item?.mediaMetadata?.title ?: getString(R.string.nothing_playing)
        b.nowArtist.text = md.artist ?: ""
        refreshHighlight()
    }

    // ---------------------------------------------------------------- play panel

    /** True while the user is dragging the seek bar (don't fight their finger with updates). */
    private var userSeeking = false

    private fun setupControls() {
        b.btnPlay.setOnClickListener { togglePlayPause() }
        b.btnPrev.setOnClickListener { controller?.seekToPrevious() } // >3 s in: restart song
        b.btnNext.setOnClickListener { controller?.seekToNext() }
        b.btnShuffle.setOnClickListener {
            controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled }
        }
        b.btnRepeat.setOnClickListener {
            controller?.let {
                it.repeatMode = when (it.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
        }
        b.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) b.posText.text = formatTime(progress.toLong())
            }
            override fun onStartTrackingTouch(bar: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(bar: SeekBar) {
                userSeeking = false
                controller?.seekTo(bar.progress.toLong())
                updateProgress()
            }
        })
    }

    /** Play/pause for the panel button (resumes from where it stopped). */
    private fun togglePlayPause() {
        val c = controller ?: return
        if (c.mediaItemCount == 0) return
        if (isPlayerActive()) {
            c.pause()
        } else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition(0)
            c.play()
        }
    }

    /** Buttons, state label and queue position. Called on player events, not on a timer. */
    private fun updateControls() {
        val c = controller
        val hasQueue = c != null && c.mediaItemCount > 0
        val active = isPlayerActive()

        b.btnPlay.setImageResource(if (active) R.drawable.ic_ctl_pause else R.drawable.ic_ctl_play)
        b.btnPlay.contentDescription = getString(if (active) R.string.menu_pause else R.string.menu_resume)
        b.btnPlay.isEnabled = hasQueue
        b.btnPrev.isEnabled = hasQueue
        b.btnNext.isEnabled = hasQueue && c!!.hasNextMediaItem()
        b.btnPrev.alpha = if (b.btnPrev.isEnabled) 1f else 0.35f
        b.btnNext.alpha = if (b.btnNext.isEnabled) 1f else 0.35f

        val accent = ContextCompat.getColorStateList(this, R.color.accent)
        val normal = ContextCompat.getColorStateList(this, R.color.panel_text)
        b.btnShuffle.imageTintList = if (c?.shuffleModeEnabled == true) accent else normal
        val repeat = c?.repeatMode ?: Player.REPEAT_MODE_OFF
        b.btnRepeat.setImageResource(
            if (repeat == Player.REPEAT_MODE_ONE) R.drawable.ic_ctl_repeat_one else R.drawable.ic_ctl_repeat
        )
        b.btnRepeat.imageTintList = if (repeat == Player.REPEAT_MODE_OFF) normal else accent

        // "▶ 재생 중  3/23"
        val state = when {
            c == null || !hasQueue -> ""
            c.playbackState == Player.STATE_ENDED -> getString(R.string.state_ended)
            c.playbackState == Player.STATE_IDLE -> getString(R.string.state_stopped)
            c.isPlaying -> getString(R.string.state_playing)
            c.playWhenReady -> getString(R.string.state_buffering)
            else -> getString(R.string.state_paused)
        }
        b.playState.text = if (hasQueue) "$state\n${c!!.currentMediaItemIndex + 1} / ${c.mediaItemCount}" else ""

        updateProgress()
    }

    /** Seek bar + elapsed/total time. Secondary progress = how far this song is buffered. */
    private fun updateProgress() {
        val c = controller
        val duration = c?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        b.seekBar.isEnabled = duration > 0
        b.durText.text = formatTime(duration)
        if (userSeeking) return
        val pos = (c?.currentPosition ?: 0L).coerceIn(0L, duration.coerceAtLeast(0L))
        b.seekBar.max = duration.toInt().coerceAtLeast(1)
        b.seekBar.progress = pos.toInt()
        b.seekBar.secondaryProgress = (c?.bufferedPosition ?: 0L).coerceAtMost(duration).toInt()
        b.posText.text = formatTime(pos)
    }

    private fun formatTime(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        else String.format("%d:%02d", s / 60, s % 60)
    }

    /**
     * Moves the play bar and shows how much is buffered — the latter is useful to see the
     * anti-stutter buffers doing their job. Ticks every second only while this screen is visible
     * AND music is playing; paused or screen-off, it doesn't wake the UI thread at all.
     */
    private val statusTicker = object : Runnable {
        override fun run() {
            updateProgress()
            val cache = RamAudioCache.get(this@MainActivity)
            val usedMb = cache.usedBytes / RamAudioCache.MB
            val budgetMb = cache.budgetBytes / RamAudioCache.MB
            val c = controller
            // Total buffered ahead across the queue (the current song's remainder + following
            // songs). bufferedPosition alone stops at the end of the current song.
            val ahead = if (c != null && c.mediaItemCount > 0) c.totalBufferedDuration.coerceAtLeast(0) / 1000 else 0
            // mediaId is the content Uri string (set in toMediaItem).
            val inRam = c?.currentMediaItem?.mediaId
                ?.takeIf { it.isNotEmpty() }
                ?.let { cache.peek(Uri.parse(it)) != null } ?: false
            val output = when {
                PlaybackStatus.offloaded -> "HW 디코딩(절전)"
                PlaybackStatus.offloadNote != null -> "PCM 1~2s (${PlaybackStatus.offloadNote})"
                else -> "PCM 1~2s"
            }
            b.bufferStatus.text = String.format(
                "RAM %d/%dMB %s · 앞서 읽음 %d:%02d · %s",
                usedMb, budgetMb, if (inRam) "(현재 곡 RAM)" else "", ahead / 60, ahead % 60, output,
            )
            if (c?.isPlaying == true) ui.postDelayed(this, 1000)
        }
    }

    // ---------------------------------------------------------------- menu

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        // "Shuffle this folder" only makes sense inside a music folder.
        val inAudioFolder = !showingVideo && audioFolder != null && shownEntries.isNotEmpty()
        menu.findItem(R.id.action_shuffle_folder)?.isVisible = inAudioFolder

        // Toolbar ▶/❚❚ button follows the player state: ❚❚ while playing (tap = pause),
        // ▶ otherwise (tap = resume, or start this folder if another queue is loaded).
        val hasQueue = (controller?.mediaItemCount ?: 0) > 0
        menu.findItem(R.id.action_play_folder)?.apply {
            isVisible = !showingVideo && (inAudioFolder || hasQueue)
            val playing = isPlayerActive()
            setIcon(if (playing) R.drawable.ic_action_pause else R.drawable.ic_action_play)
            setTitle(
                when {
                    playing -> R.string.menu_pause
                    inAudioFolder && !queueIsThisFolder() -> R.string.menu_play_folder
                    else -> R.string.menu_resume
                }
            )
        }
        menu.findItem(R.id.action_battery_saver)?.isChecked = Prefs.offloadEnabled(this)
        return super.onPrepareOptionsMenu(menu)
    }

    /** Playing, or play pressed and briefly buffering (so the icon doesn't flicker). */
    private fun isPlayerActive(): Boolean {
        val c = controller ?: return false
        return c.playWhenReady && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED
    }

    /** True when the loaded queue's current song is one of this folder's songs. */
    private fun queueIsThisFolder(): Boolean {
        val id = controller?.currentMediaItem?.mediaId ?: return false
        return shownEntries.any { it.uri.toString() == id }
    }

    private fun onTogglePlay() {
        val c = controller ?: return
        val inAudioFolder = !showingVideo && audioFolder != null && shownEntries.isNotEmpty()
        when {
            isPlayerActive() -> c.pause()
            inAudioFolder && !queueIsThisFolder() -> playQueue(shownEntries, 0, shuffle = false)
            else -> {
                // Resume. IDLE happens after the 5-min idle release; ENDED after the last song.
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition(0)
                c.play()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_AUDIO_FOLDER, audioFolder)
        outState.putString(KEY_VIDEO_FOLDER, videoFolder)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_play_folder -> { onTogglePlay(); true }
        R.id.action_shuffle_folder -> {
            playQueue(shownEntries, shownEntries.indices.random(), shuffle = true); true
        }
        R.id.action_battery_saver -> {
            // PlaybackService listens for this pref and re-applies it to the live player.
            val on = !Prefs.offloadEnabled(this)
            Prefs.setOffloadEnabled(this, on)
            item.isChecked = on
            android.widget.Toast.makeText(
                this, if (on) R.string.battery_saver_on else R.string.battery_saver_off,
                android.widget.Toast.LENGTH_LONG,
            ).show()
            true
        }
        R.id.action_memory -> { showMemoryDialog(); true }
        R.id.action_refresh -> { refreshPermissionAndLoad(); true }
        else -> super.onOptionsItemSelected(item)
    }

    private fun showMemoryDialog() {
        val choices = Prefs.RAM_CHOICES_MB
        val current = Prefs.ramCacheMb(this)
        val heapMb = (Runtime.getRuntime().maxMemory() / RamAudioCache.MB).toInt()
        val labels = choices.map { "$it MB" }.toTypedArray()

        // AlertDialog can't show a message and a choice list together, so the explanation goes in a custom title.
        val pad = (20 * resources.displayMetrics.density).toInt()
        val header = TextView(this).apply {
            setPadding(pad, pad, pad, pad / 2)
            text = getString(R.string.memory_dialog_title) + "\n\n" + getString(R.string.memory_dialog_msg, heapMb)
        }
        AlertDialog.Builder(this)
            .setCustomTitle(header)
            .setSingleChoiceItems(labels, choices.indexOf(current).coerceAtLeast(0)) { d, which ->
                RamAudioCache.get(this).setBudgetMb(choices[which])
                d.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        private const val TAG = "SteadyPlayer"
        private const val KEY_AUDIO_FOLDER = "audio_folder"
        private const val KEY_VIDEO_FOLDER = "video_folder"
    }
}
