package com.larry.vidplayer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import android.util.Size
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import java.util.concurrent.Executors
import android.media.audiofx.LoudnessEnhancer
import android.widget.Button
import android.widget.EditText
import androidx.media3.ui.AspectRatioFrameLayout
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlin.math.abs
import kotlin.math.roundToInt

private const val PICK_VIDEO = 1
private const val PICK_SUBS = 2
private const val PICK_FOLDER = 3
private const val ASK_VIDEOS = 4

@SuppressLint("UnsafeOptInUsageError")
class MainActivity : Activity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var hint: TextView
    private var video: Uri? = null
    private val prefs by lazy { getSharedPreferences("positions", MODE_PRIVATE) }
    private val hideHint = Runnable { hint.visibility = View.GONE }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        view = findViewById(R.id.player_view)
        hint = findViewById(R.id.hint)

        player = ExoPlayer.Builder(this).build()
        val audio = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        player.setAudioAttributes(audio, true)
        player.setHandleAudioBecomingNoisy(true)
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) =
                show("Can't play this: ${error.errorCodeName}")
        })
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED || a >= 0) return
                val i = queue.indexOf(video)
                if (i >= 0 && i + 1 < queue.size) open(queue[i + 1])
            }
        })
        view.player = player
        view.controllerShowTimeoutMs = 3000

        findViewById<View>(R.id.subs).setOnClickListener { pick("*/*", PICK_SUBS) }
        setUpGestures()
        setUpTools()

        val start = state?.getString("video")?.let(Uri::parse) ?: intent.data
        if (start != null) open(start) else { view.controllerShowTimeoutMs = 0; view.showController() }
    }

    private fun pick(type: String, request: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type)
        startActivityForResult(i, request)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        when (request) {
            PICK_VIDEO -> {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                queue = emptyList()
                open(uri)
            }
            PICK_FOLDER -> {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                prefs.edit().putString("folder", uri.toString()).apply()
                showLibrary(uri)
            }
            else -> addSubtitles(uri)
        }
    }

    private fun nameOf(uri: Uri): String {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        }
        return uri.lastPathSegment ?: "video"
    }

    private fun open(uri: Uri) {
        save()
        video = uri
        remember(uri)
        view.controllerShowTimeoutMs = if (findViewById<View>(R.id.frames).visibility == View.VISIBLE) 0 else 3000
        a = -1L
        b = -1L
        findViewById<Button>(R.id.ab).text = "A-B"
        findViewById<TextView>(R.id.title).text = nameOf(uri)
        player.setMediaItem(MediaItem.fromUri(uri), prefs.getLong(nameOf(uri), 0L))
        player.prepare()
        player.play()
    }

    private fun addSubtitles(uri: Uri) {
        val current = player.currentMediaItem ?: return show("Open a video first")
        val mime = if (nameOf(uri).endsWith(".vtt", true)) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
        val subs = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val at = player.currentPosition
        player.setMediaItem(current.buildUpon().setSubtitleConfigurations(listOf(subs)).build(), at)
        player.prepare()
        player.play()
    }

    private fun save() {
        val uri = video ?: return
        val length = player.duration
        if (length == C.TIME_UNSET) return
        val at = player.currentPosition
        if (at > length - 10_000) prefs.edit().putBoolean("done:${nameOf(uri)}", true).apply()
        prefs.edit().putLong(nameOf(uri), if (at > length - 10_000) 0L else at).apply()
    }

    private fun show(text: String) {
        hint.text = text
        hint.visibility = View.VISIBLE
        hint.removeCallbacks(hideHint)
        hint.postDelayed(hideHint, 1500)
    }

    private var a = -1L
    private var b = -1L
    private var boost = 0
    private var enhancer: LoudnessEnhancer? = null
    private val loop = object : Runnable {
        override fun run() {
            if (a >= 0 && b > a && (player.currentPosition >= b || player.playbackState == Player.STATE_ENDED)) player.seekTo(a)
            view.postDelayed(this, 100)
        }
    }

    private fun tap(id: Int, action: (Button) -> Unit) =
        findViewById<Button>(id).setOnClickListener { action(it as Button) }

    private fun icon(id: Int, action: () -> Unit) =
        findViewById<View>(id).setOnClickListener { action() }

    /** The extra tools. Each entry presses its hidden button, which also holds its current label. */
    private fun moreMenu() {
        val tools = intArrayOf(R.id.skip, R.id.mark, R.id.marks, R.id.ab, R.id.boost).map { findViewById<Button>(it) }
        val frames = findViewById<View>(R.id.frames)
        val showing = frames.visibility == View.VISIBLE
        val labels = tools.map { it.text.toString() } + if (showing) "Hide frame step" else "Frame step"
        AlertDialog.Builder(this)
            .setItems(labels.toTypedArray()) { _, n ->
                if (n < tools.size) tools[n].performClick()
                else {
                    frames.visibility = if (showing) View.GONE else View.VISIBLE
                    // Stay on screen while stepping through frames
                    view.controllerShowTimeoutMs = if (showing) 3000 else 0
                    view.showController()
                }
            }
            .show()
    }

    private fun time(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

    private fun jump(by: Long) = player.seekTo((player.currentPosition + by).coerceAtLeast(0))

    private fun setUpTools() {
        // Keep the controls above the system navigation bar
        findViewById<View>(R.id.bar).setOnApplyWindowInsetsListener { v, i ->
            val p = (8 * resources.displayMetrics.density).toInt()
            v.setPadding(p + i.systemWindowInsetLeft, p, p + i.systemWindowInsetRight, p + i.systemWindowInsetBottom)
            i
        }
        tap(R.id.skip) { jump(85_000) }
        tap(R.id.prev) { player.pause(); jump(-33) }
        tap(R.id.next) { player.pause(); jump(33) }
        tap(R.id.ab) {
            val at = player.currentPosition
            when {
                a < 0 -> { a = at; it.text = "Set B" }
                b < 0 && at > a -> { b = at; it.text = "Loop off" }
                else -> { a = -1; b = -1; it.text = "A-B" }
            }
        }
        icon(R.id.zoom) {
            val fill = view.resizeMode != AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            view.resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
            show(if (fill) "Crop to fill" else "Fit")
        }
        tap(R.id.boost) {
            boost = (boost + 1) % 3
            runCatching {
                val e = enhancer ?: LoudnessEnhancer(player.audioSessionId).also { n -> enhancer = n }
                e.setTargetGain(boost * 600)
                e.enabled = boost > 0
                it.text = arrayOf("Boost", "Boost +", "Boost ++")[boost]
            }.onFailure { show("Boost not supported") }
        }
        tap(R.id.mark) { addMark() }
        icon(R.id.folder) { libraryMenu() }
        tap(R.id.marks) { showMarks() }
        icon(R.id.previousVideo) { step(-1) }
        icon(R.id.nextVideo) { step(1) }
        icon(R.id.more) { moreMenu() }
        view.post(loop)
    }

    private var queue = listOf<Uri>()
    private var unwatchedOnly = false

    private fun pickFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER)

    /** Collects (path, uri) for every video in the folder and its subfolders. */
    private fun scan(tree: Uri, id: String, path: String, out: MutableList<Pair<String, Uri>>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        contentResolver.query(children, columns, null, null, null)?.use {
            while (it.moveToNext()) {
                val child = it.getString(0)
                val name = it.getString(1)
                val mime = it.getString(2)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) scan(tree, child, "$path$name/", out)
                else if (mime.startsWith("video/")) out.add("$path$name" to DocumentsContract.buildDocumentUriUsingTree(tree, child))
            }
        }
    }

    private fun showLibrary(tree: Uri) {
        show("Scanning…")
        Thread {
            val found = mutableListOf<Pair<String, Uri>>()
            runCatching { scan(tree, DocumentsContract.getTreeDocumentId(tree), "", found) }
            // Pad numbers so episode 2 sorts before episode 10
            found.sortBy { f -> f.first.lowercase().replace(Regex("\\d+")) { it.value.padStart(8, '0') } }
            runOnUiThread { if (!isFinishing) listVideos(tree, found) }
        }.start()
    }

    private fun listVideos(tree: Uri?, all: List<Pair<String, Uri>>, title: String = if (tree == null) "All videos" else "Folder") {
        fun done(path: String) = prefs.getBoolean("done:${path.substringAfterLast('/')}", false)
        val shown = if (unwatchedOnly) all.filter { !done(it.first) } else all
        val labels = shown.map { (if (done(it.first)) "✓ " else "") + it.first }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (shown.isEmpty()) "No videos to show" else title)
            .setNeutralButton(if (unwatchedOnly) "Show all" else "Unwatched only") { _, _ ->
                unwatchedOnly = !unwatchedOnly
                listVideos(tree, all, title)
            }
        if (tree != null) builder.setPositiveButton("Change folder") { _, _ -> pickFolder() }
        else if (title == "All videos") builder.setPositiveButton(if (newestFirst) "Sort by name" else "Newest first") { _, _ ->
            newestFirst = !newestFirst
            allVideos()
        }
        showList(builder, labels, shown.map { it.second }, { n -> play(shown, n) }) { n -> addToPlaylist(shown[n]) }
    }

    /** Tap picks an item; holding one runs the second action. */
    private fun showList(builder: AlertDialog.Builder, labels: List<String>, uris: List<Uri>, pick: (Int) -> Unit, hold: (Int) -> Unit) {
        val dialog = builder.setAdapter(Rows(builder.context, labels, uris)) { _, n -> pick(n) }.show()
        dialog.listView.setOnItemLongClickListener { _, _, n, _ ->
            dialog.dismiss()
            hold(n)
            true
        }
    }

    /** Moves through the list the current video was played from. */
    private fun step(by: Int) {
        val i = queue.indexOf(video)
        if (i < 0) return show("Play a video from Library first")
        val to = queue.getOrNull(i + by) ?: return show(if (by > 0) "Last video" else "First video")
        open(to)
    }

    private val thumbs = object : LruCache<Uri, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Uri, value: Bitmap) = value.byteCount
    }
    private val loader = Executors.newFixedThreadPool(2)

    private fun thumbnail(uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY)
            runCatching { return contentResolver.loadThumbnail(uri, Size(320, 180), null) }
        val reader = MediaMetadataRetriever()
        return runCatching {
            reader.setDataSource(this, uri)
            reader.getFrameAtTime(1_000_000)?.let { Bitmap.createScaledBitmap(it, 320, maxOf(1, 320 * it.height / it.width), true) }
        }.getOrNull().also { runCatching { reader.release() } }
    }

    /** List rows with a picture; pictures load in the background and are cached. */
    private inner class Rows(val themed: android.content.Context, val labels: List<String>, val uris: List<Uri>) : BaseAdapter() {
        private fun dp(n: Int) = (n * themed.resources.displayMetrics.density).roundToInt()
        override fun getCount() = labels.size
        override fun getItem(position: Int) = labels[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val row = old as? LinearLayout ?: LinearLayout(themed).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(6), dp(16), dp(6))
                addView(ImageView(themed).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, dp(96), dp(54))
                addView(TextView(themed).apply {
                    maxLines = 3
                    textSize = 15f
                    setPadding(dp(12), 0, 0, 0)
                })
            }
            val picture = row.getChildAt(0) as ImageView
            (row.getChildAt(1) as TextView).text = labels[position]
            val uri = uris[position]
            picture.tag = uri
            picture.setImageBitmap(thumbs.get(uri))
            if (thumbs.get(uri) == null) loader.execute {
                if (picture.tag != uri) return@execute
                val image = thumbnail(uri) ?: return@execute
                thumbs.put(uri, image)
                runOnUiThread { if (picture.tag == uri) picture.setImageBitmap(image) }
            }
            return row
        }
    }

    private fun play(list: List<Pair<String, Uri>>, n: Int) {
        queue = list.map { it.second }
        open(queue[n])
    }

    private fun libraryMenu() {
        val items = arrayOf("Recent", "All videos", "Folders", "Search", "Pick a folder", "Playlists", "Open file")
        AlertDialog.Builder(this).setTitle("Library (hold a video to add to a playlist)")
            .setItems(items) { _, n ->
                when (n) {
                    0 -> showRecent()
                    1 -> allVideos()
                    2 -> showFolders()
                    3 -> search()
                    4 -> {
                        val saved = prefs.getString("folder", null)
                        if (saved == null) pickFolder() else showLibrary(Uri.parse(saved))
                    }
                    5 -> showPlaylists()
                    else -> pick("video/*", PICK_VIDEO)
                }
            }
            .show()
    }

    // Lists are stored as one "uri<TAB>name" line per video
    private val lists by lazy { getSharedPreferences("lists", MODE_PRIVATE) }

    private fun load(key: String) = lists.getString(key, "")!!.lines().filter { '\t' in it }
        .map { it.substringAfter('\t') to Uri.parse(it.substringBefore('\t')) }

    private fun store(key: String, items: List<Pair<String, Uri>>) =
        lists.edit().putString(key, items.joinToString("\n") { "${it.second}\t${it.first}" }).apply()

    private fun remember(uri: Uri) =
        store("recent", (listOf(nameOf(uri) to uri) + load("recent").filter { it.second != uri }).take(20))

    private fun showRecent() {
        val recent = load("recent")
        if (recent.isEmpty()) return show("Nothing played yet")
        showList(AlertDialog.Builder(this).setTitle("Recent"), recent.map { it.first }, recent.map { it.second }, { n -> play(recent, n) }) { n ->
            addToPlaylist(recent[n])
        }
    }

    private fun playlistNames() = lists.all.keys.filter { it.startsWith("pl:") }.map { it.removePrefix("pl:") }.sorted()

    private fun addToPlaylist(item: Pair<String, Uri>) {
        val names = playlistNames()
        fun add(name: String) {
            store("pl:$name", load("pl:$name").filter { it.second != item.second } + item)
            show("Added to $name")
        }
        AlertDialog.Builder(this).setTitle("Add to playlist")
            .setItems(names.toTypedArray()) { _, n -> add(names[n]) }
            .setPositiveButton("New playlist") { _, _ ->
                val input = EditText(this).apply { hint = "Name" }
                AlertDialog.Builder(this).setTitle("New playlist").setView(input)
                    .setPositiveButton("Create") { _, _ ->
                        val name = input.text.toString().trim()
                        if (name.isNotEmpty()) add(name)
                    }
                    .setNegativeButton("Cancel", null).show()
            }
            .show()
    }

    private fun showPlaylists() {
        val names = playlistNames()
        if (names.isEmpty()) return show("Hold a video in a list to start a playlist")
        AlertDialog.Builder(this).setTitle("Playlists")
            .setItems(names.toTypedArray()) { _, n -> showPlaylist(names[n]) }
            .show()
    }

    private fun showPlaylist(name: String) {
        val items = load("pl:$name")
        val builder = AlertDialog.Builder(this).setTitle("$name (hold to remove)")
            .setPositiveButton("Delete playlist") { _, _ -> lists.edit().remove("pl:$name").apply() }
        showList(builder, items.map { it.first }, items.map { it.second }, { n -> play(items, n) }) { n ->
            store("pl:$name", items.filterIndexed { i, _ -> i != n })
            showPlaylist(name)
        }
    }

    private val videoPermission
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private var newestFirst = false
    private var afterPermission: () -> Unit = {}

    private class Found(val name: String, val uri: Uri, val folder: String, val added: Long)

    private fun byName(name: String) = name.lowercase().replace(Regex("\\d+")) { it.value.padStart(8, '0') }

    /** Asks for access if needed, reads the phone's video index off the main thread, then calls done. */
    private fun scan(done: (List<Found>) -> Unit) {
        if (checkSelfPermission(videoPermission) != PackageManager.PERMISSION_GRANTED) {
            afterPermission = { scan(done) }
            return requestPermissions(arrayOf(videoPermission), ASK_VIDEOS)
        }
        show("Scanning…")
        Thread {
            val found = mutableListOf<Found>()
            val table = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val columns = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Video.Media.DATE_ADDED
            )
            runCatching {
                contentResolver.query(table, columns, null, null, null)?.use {
                    while (it.moveToNext()) {
                        val name = it.getString(1) ?: continue
                        val uri = Uri.withAppendedPath(table, it.getString(0))
                        found.add(Found(name, uri, it.getString(2) ?: "Phone storage", it.getLong(3)))
                    }
                }
            }
            found.sortBy { byName(it.name) }
            runOnUiThread { if (!isFinishing) done(found) }
        }.start()
    }

    private fun allVideos(): Unit = scan { found ->
        val list = if (newestFirst) found.sortedByDescending { it.added } else found
        listVideos(null, list.map { it.name to it.uri })
    }

    private fun showFolders(): Unit = scan { found ->
        val folders = found.groupBy { it.folder }.toList().sortedBy { it.first.lowercase() }
        val labels = folders.map { "${it.first} (${it.second.size})" }.toTypedArray()
        AlertDialog.Builder(this).setTitle(if (folders.isEmpty()) "No videos to show" else "Folders")
            .setItems(labels) { _, n ->
                val (folder, videos) = folders[n]
                listVideos(null, videos.map { it.name to it.uri }, folder)
            }
            .show()
    }

    private fun search() {
        val input = EditText(this).apply {
            hint = "Part of the name"
            isSingleLine = true
        }
        AlertDialog.Builder(this).setTitle("Search videos").setView(input)
            .setPositiveButton("Search") { _, _ ->
                val words = input.text.toString().trim().lowercase().split(' ')
                scan { found ->
                    val hits = found.filter { f -> words.all { it in f.name.lowercase().replace('_', ' ') } }
                    listVideos(null, hits.map { it.name to it.uri }, "Results")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) {
        if (request != ASK_VIDEOS) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) afterPermission()
        else show("Allow video access in phone Settings")
    }

    private val marks by lazy { getSharedPreferences("marks", MODE_PRIVATE) }

    private fun marksFor(key: String) = marks.getStringSet(key, emptySet())!!.toMutableSet()

    private fun addMark() {
        val key = nameOf(video ?: return show("Open a video first"))
        val at = player.currentPosition
        val input = EditText(this).apply { hint = "Label" }
        AlertDialog.Builder(this).setTitle("Bookmark ${time(at)}").setView(input)
            .setPositiveButton("Save") { _, _ ->
                marks.edit().putStringSet(key, marksFor(key).apply { add("$at|${input.text}") }).apply()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showMarks() {
        val key = nameOf(video ?: return show("Open a video first"))
        val list = marksFor(key).sortedBy { it.substringBefore('|').toLong() }
        if (list.isEmpty()) return show("No bookmarks yet")
        val labels = list.map { "${time(it.substringBefore('|').toLong())}  ${it.substringAfter('|')}" }
        val dialog = AlertDialog.Builder(this).setTitle("Bookmarks (hold to delete)")
            .setItems(labels.toTypedArray()) { _, n -> player.seekTo(list[n].substringBefore('|').toLong()) }
            .show()
        dialog.listView.setOnItemLongClickListener { _, _, n, _ ->
            marks.edit().putStringSet(key, marksFor(key).apply { remove(list[n]) }).apply()
            dialog.dismiss()
            show("Deleted")
            true
        }
    }

    /** Hold: 2x. Tap: controls. Double tap: skip 5s or pause. Swipe: seek, brightness (left), volume (right). */
    @SuppressLint("ClickableViewAccessibility")
    private fun setUpGestures() {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        var mode = 0 // 0 undecided, 1 seek, 2 brightness, 3 volume
        var startPos = 0L
        var startLevel = 0f
        var target = 0L
        var fast = false

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                mode = 0
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (view.isControllerFullyVisible) view.hideController() else view.showController()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (!player.isPlaying) return
                fast = true
                player.setPlaybackSpeed(2f)
                show("2x speed")
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val x = e.x / view.width
                when {
                    x < 0.4f -> { player.seekTo((player.currentPosition - 5_000).coerceAtLeast(0)); show("-5s") }
                    x > 0.6f -> { player.seekTo(player.currentPosition + 5_000); show("+5s") }
                    player.isPlaying -> player.pause()
                    else -> player.play()
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                val from = e1 ?: return false
                val movedX = e2.x - from.x
                val movedY = from.y - e2.y
                if (mode == 0) {
                    startPos = player.currentPosition
                    target = startPos
                    mode = when {
                        abs(movedX) > abs(movedY) -> 1
                        from.x < view.width / 2 -> 2
                        else -> 3
                    }
                    startLevel = if (mode == 2) {
                        window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                    } else {
                        audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() /
                            audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    }
                }
                if (mode == 1) {
                    val length = player.duration
                    if (length == C.TIME_UNSET) return true
                    target = (startPos + (movedX / view.width * 90_000).toLong()).coerceIn(0, length)
                    show("%d:%02d".format(target / 60_000, target / 1000 % 60))
                    return true
                }
                val level = (startLevel + movedY / view.height).coerceIn(0f, 1f)
                if (mode == 2) {
                    window.attributes = window.attributes.apply { screenBrightness = level.coerceAtLeast(0.01f) }
                    show("Brightness ${(level * 100).roundToInt()}%")
                } else {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max).roundToInt(), 0)
                    show("Volume ${(level * 100).roundToInt()}%")
                }
                return true
            }
        })

        view.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP && mode == 1) player.seekTo(target)
            val done = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
            if (done && fast) {
                fast = false
                player.setPlaybackSpeed(1f)
            }
            true
        }
    }

    /** Full screen: hide the status and navigation bars. A swipe from the edge shows them briefly. */
    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        video?.let { out.putString("video", it.toString()) }
    }

    override fun onStop() {
        super.onStop()
        save()
        player.pause()
    }

    override fun onDestroy() {
        view.removeCallbacks(loop)
        enhancer?.release()
        player.release()
        super.onDestroy()
    }
}
