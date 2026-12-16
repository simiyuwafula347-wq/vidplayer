package com.larry.vidplayer

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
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
        view.player = player
        view.controllerShowTimeoutMs = 3000

        findViewById<View>(R.id.open).setOnClickListener { pick("video/*", PICK_VIDEO) }
        findViewById<View>(R.id.subs).setOnClickListener { pick("*/*", PICK_SUBS) }
        setUpGestures()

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
        if (request == PICK_VIDEO) open(uri) else addSubtitles(uri)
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
        view.controllerShowTimeoutMs = 3000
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
        prefs.edit().putLong(nameOf(uri), if (at > length - 10_000) 0L else at).apply()
    }

    private fun show(text: String) {
        hint.text = text
        hint.visibility = View.VISIBLE
        hint.removeCallbacks(hideHint)
        hint.postDelayed(hideHint, 1500)
    }

    /** Tap: controls. Double tap: skip 10s or pause. Swipe: seek, brightness (left), volume (right). */
    @SuppressLint("ClickableViewAccessibility")
    private fun setUpGestures() {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        var mode = 0 // 0 undecided, 1 seek, 2 brightness, 3 volume
        var startPos = 0L
        var startLevel = 0f
        var target = 0L

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                mode = 0
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (view.isControllerFullyVisible) view.hideController() else view.showController()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val x = e.x / view.width
                when {
                    x < 0.4f -> { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0)); show("-10s") }
                    x > 0.6f -> { player.seekTo(player.currentPosition + 10_000); show("+10s") }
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
            true
        }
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
        player.release()
        super.onDestroy()
    }
}
