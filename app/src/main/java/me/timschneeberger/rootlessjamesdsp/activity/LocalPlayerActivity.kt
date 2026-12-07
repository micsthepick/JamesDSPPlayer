package me.timschneeberger.rootlessjamesdsp.activity

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.view.Gravity
import android.view.View
import android.provider.DocumentsContract
import kotlinx.coroutines.runBlocking
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspWrapper
import me.timschneeberger.rootlessjamesdsp.interop.ProcessorMessageHandler
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import me.timschneeberger.rootlessjamesdsp.liveprog.EelParser
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/** A small local-file player. Playback is intentionally limited to this activity's lifetime. */
class LocalPlayerActivity : Activity() {
    private lateinit var status: TextView
    private data class Song(val uri: Uri, val name: String, val album: String, val artist: String, val order: Int)
    private var queue: List<Song> = emptyList()
    @Volatile private var queueIndex = 0
    private val skipRequest = AtomicInteger(0)
    private val scanGeneration = AtomicInteger(0)
    @Volatile private var scriptFile: File? = null
    @Volatile private var stopping = false
    private var worker: Thread? = null
    @Volatile private var paused = false
    @Volatile private var durationUs = 0L
    @Volatile private var positionBaseUs = 0L
    @Volatile private var playbackRate = 0
    @Volatile private var activeTrack: AudioTrack? = null
    private val seekRequest = AtomicLong(-1)
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var seekBar: SeekBar
    private lateinit var timeLabel: TextView
    private lateinit var pauseButton: ImageButton
    private lateinit var cover: ImageView
    private lateinit var trackTitle: TextView
    private lateinit var trackSubtitle: TextView
    private var dragging = false
    private val reloadScript = AtomicBoolean(false)
    private val reloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { reloadScript.set(true) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerLocalReceiver(reloadReceiver, IntentFilter(Constants.ACTION_SERVICE_RELOAD_LIVEPROG))
        scriptFile = File(filesDir, "player-script.eel").takeIf { it.isFile }
        val bgColor = Color.rgb(15, 19, 30)
        val muted = Color.rgb(170, 184, 205)
        fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
        fun pill(color: Int, radius: Int = 12) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12)); setBackgroundColor(bgColor)
        }
        fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }
        layout.addView(label("JAMESDSP  /  PLAYER", 13f, Color.rgb(113, 214, 204), true))
        cover = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_media_play); setColorFilter(muted)
            background = pill(Color.rgb(31, 43, 61), 20); scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "Album artwork"
        }
        val coverSize = (resources.configuration.screenHeightDp - 410).coerceIn(72, 144)
        layout.addView(cover, LinearLayout.LayoutParams(dp(coverSize), dp(coverSize)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(10); bottomMargin = dp(8) })
        trackTitle = label("Choose something to play", 21f, Color.WHITE, true).apply { gravity = Gravity.CENTER; maxLines = 2 }
        trackSubtitle = label("Your music, through JamesDSP", 14f, muted).apply { gravity = Gravity.CENTER; maxLines = 2 }
        layout.addView(trackTitle)
        layout.addView(trackSubtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2); bottomMargin = dp(4) })
        seekBar = SeekBar(this).apply { max = 1000; isEnabled = false }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) timeLabel.text = "${formatTime(durationUs * progress / 1000)} / ${formatTime(durationUs)}"
            }
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (durationUs > 0 && worker?.isAlive == true) seekRequest.set(durationUs * bar.progress / 1000)
                dragging = false
            }
        })
        layout.addView(seekBar)
        timeLabel = label("0:00 / 0:00", 12f, muted).apply { gravity = Gravity.END }
        layout.addView(timeLabel)
        fun makeButton(label: String, accent: Boolean = false, action: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 14f
            setTextColor(if (accent) bgColor else Color.WHITE)
            this.background = pill(if (accent) Color.rgb(113, 214, 204) else Color.rgb(37, 48, 65))
            setOnClickListener { action() }
        }
        fun row(vararg buttons: View) {
            val container = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            buttons.forEachIndexed { i, button -> container.addView(button, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (i > 0) marginStart = dp(8) }) }
            layout.addView(container, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }
        fun mediaButton(icon: Int, description: String, accent: Boolean = false, action: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(if (accent) bgColor else Color.WHITE)
            background = pill(if (accent) Color.rgb(113, 214, 204) else Color.rgb(37, 48, 65))
            contentDescription = description
            setOnClickListener { action() }
        }
        pauseButton = mediaButton(android.R.drawable.ic_media_play, "Play", true) {
            if (worker?.isAlive == true) paused = !paused else play()
            updatePlayButton()
        }
        row(mediaButton(android.R.drawable.ic_media_previous, "Previous track") { skip(-1) }, pauseButton,
            mediaButton(android.R.drawable.ic_media_next, "Next track") { skip(1) })
        status = label("Choose music to begin", 13f, muted).apply { gravity = Gravity.CENTER }
        status.maxLines = 2
        layout.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(4) })
        layout.addView(label("YOUR MUSIC", 12f, muted, true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        row(makeButton("Track") { choose("audio/*", 1) }, makeButton("Change folder") { chooseFolder(3) }.apply { textSize = 11f }, makeButton("Albums") { chooseFolder(4) })
        layout.addView(label("DSP SCRIPT", 12f, muted, true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        row(makeButton("Choose EEL") { choose("*/*", 2) }, makeButton("Parameters") {
            val file = scriptFile
            if (file == null) show("Choose an EEL script first")
            else if (!EelParser().let { it.load(file.absolutePath); it.properties.isNotEmpty() }) show("This script has no recognized parameters")
            else {
                startActivity(Intent(this, LiveprogParamsActivity::class.java).putExtra(LiveprogParamsActivity.EXTRA_TARGET_FILE, file.absolutePath))
            }
        }, makeButton("Editor") {
            val file = scriptFile
            if (file == null) show("Choose an EEL script first")
            else startActivity(Intent(this, LiveprogEditorActivity::class.java)
                .putExtra(LiveprogEditorActivity.EXTRA_TARGET_FILE, file.absolutePath)
                .putExtra(LiveprogEditorActivity.EXTRA_PLAYER_MODE, true))
        })
        setContentView(ScrollView(this).apply { addView(layout) })
        uiHandler.post(updateProgress)
    }

    private fun formatTime(us: Long): String {
        val seconds = (us / 1_000_000).coerceAtLeast(0)
        return "%d:%02d".format(seconds / 60, seconds % 60)
    }

    private val updateProgress = object : Runnable {
        override fun run() {
            val length = durationUs
            val rate = playbackRate
            val head = activeTrack?.playbackHeadPosition?.toLong()?.and(0xffffffffL) ?: 0L
            val position = (positionBaseUs + if (rate > 0) head * 1_000_000 / rate else 0).coerceIn(0, length.coerceAtLeast(0))
            seekBar.isEnabled = length > 0 && worker?.isAlive == true
            updatePlayButton()
            if (!dragging) {
                seekBar.progress = if (length > 0) (position * 1000 / length).toInt() else 0
                timeLabel.text = "${formatTime(position)} / ${formatTime(length)}"
            }
            uiHandler.postDelayed(this, 250)
        }
    }

    private fun updatePlayButton() {
        val playing = worker?.isAlive == true && !paused && !stopping
        pauseButton.setImageResource(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
        pauseButton.contentDescription = if (playing) "Pause" else "Play"
    }

    private fun choose(type: String, request: Int) {
        if (request == 1 && worker?.isAlive == true) stop()
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type), request)
    }

    private fun chooseFolder(request: Int) {
        if (worker?.isAlive == true) stop()
        scanGeneration.incrementAndGet()
        if (request == 4) {
            val saved = getPreferences(Context.MODE_PRIVATE).getString("music_folder", null)
            if (saved != null) {
                val tree = Uri.parse(saved)
                if (contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }) {
                    openCachedAlbums(tree)
                    return
                }
                getPreferences(Context.MODE_PRIVATE).edit().remove("music_folder").apply()
            }
        }
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), request)
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        try {
            if (requestCode == 1) {
                queue = listOf(Song(uri, "Selected audio", "", "", 0)); queueIndex = 0
                show("Audio selected")
            }
            if (requestCode == 3 || requestCode == 4) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    getPreferences(Context.MODE_PRIVATE).edit().putString("music_folder", uri.toString()).apply()
                } catch (_: SecurityException) {
                    getPreferences(Context.MODE_PRIVATE).edit().remove("music_folder").apply()
                    show("Folder access is temporary")
                }
                scanFolder(uri, requestCode == 4)
            }
            if (requestCode == 2) {
                val script = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: error("Unable to open script")
                val file = File(filesDir, "player-script.eel")
                val pending = File(filesDir, "player-script.tmp")
                pending.writeText(script)
                check(pending.renameTo(file)) { "Unable to save script" }
                scriptFile = file
                reloadScript.set(true)
                show(if (worker?.isAlive == true) "Loading script…" else "Script selected")
            }
        } catch (e: Exception) { show("Could not open file: ${e.message}") }
    }

    private fun show(message: String) { runOnUiThread { status.text = message } }

    private fun stop() { stopping = true; worker?.interrupt() }

    private fun skip(direction: Int) {
        if (worker?.isAlive != true) return
        skipRequest.set(direction)
        paused = false
        updatePlayButton()
    }

    private fun scanFolder(tree: Uri, chooseAlbum: Boolean) {
        val generation = scanGeneration.incrementAndGet()
        show("Scanning music…")
        Thread {
            try {
                val songs = ArrayList<Song>()
                val pending = ArrayDeque<String>()
                pending.add(DocumentsContract.getTreeDocumentId(tree))
                while (pending.isNotEmpty()) {
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, pending.removeFirst())
                    val result = contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)
                        ?: error("Folder provider did not return a listing")
                    result.use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getString(0) ?: continue
                            val name = cursor.getString(1) ?: "Untitled"
                            val mime = cursor.getString(2) ?: ""
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) { pending.add(id); continue }
                            if (!mime.startsWith("audio/") && !name.lowercase().matches(Regex(".*\\.(mp3|m4a|aac|flac|wav|ogg|opus|mp4)$"))) continue
                            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                            val metadata = MediaMetadataRetriever()
                            var title = name
                            var album = "Unknown album"
                            var artist = "Unknown artist"
                            var order = Int.MAX_VALUE
                            try {
                                metadata.setDataSource(this, uri)
                                title = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: name
                                album = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() } ?: album
                                artist = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.takeIf { it.isNotBlank() }
                                    ?: metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() } ?: artist
                                val disc = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)?.substringBefore('/')?.toIntOrNull() ?: 1
                                val track = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)?.substringBefore('/')?.toIntOrNull()
                                if (track != null) order = disc.coerceIn(0, 999) * 10000 + track.coerceIn(0, 9999)
                            } catch (_: Exception) { } finally { metadata.release() }
                            songs.add(Song(uri, title, album, artist, order))
                        }
                    }
                }
                val sorted = songs.sortedWith(compareBy<Song>({ it.artist.lowercase() }, { it.album.lowercase() }, { it.order }, { it.name.lowercase() }))
                if (generation != scanGeneration.get()) return@Thread
                saveLibraryCache(tree, sorted)
                runOnUiThread {
                    if (isFinishing || isDestroyed || generation != scanGeneration.get()) return@runOnUiThread
                    if (sorted.isEmpty() && !chooseAlbum) { show("No audio files found"); return@runOnUiThread }
                    if (!chooseAlbum) selectQueue(sorted, "Folder: ${sorted.size} tracks")
                    else showAlbums(tree, sorted)
                }
            } catch (e: SecurityException) {
                getPreferences(Context.MODE_PRIVATE).edit().remove("music_folder").apply()
                show("Folder access expired. Choose the folder again.")
            } catch (e: Exception) { show("Could not scan folder: ${e.message}") }
        }.start()
    }

    private fun saveLibraryCache(tree: Uri, songs: List<Song>) {
        try {
            val items = JSONArray()
            songs.forEach { song ->
                items.put(JSONObject().put("uri", song.uri.toString()).put("name", song.name)
                    .put("album", song.album).put("artist", song.artist).put("order", song.order))
            }
            val pending = File(filesDir, "music-library.tmp")
            pending.writeText(JSONObject().put("version", 1).put("tree", tree.toString()).put("songs", items).toString())
            check(pending.renameTo(File(filesDir, "music-library.json")))
        } catch (_: Exception) {
            // Playback can still use the scan; a later visit can scan again.
        }
    }

    private fun openCachedAlbums(tree: Uri) {
        val generation = scanGeneration.incrementAndGet()
        show("Loading albums…")
        Thread {
            val songs = try {
                val data = JSONObject(File(filesDir, "music-library.json").readText())
                check(data.getInt("version") == 1 && data.getString("tree") == tree.toString())
                val items = data.getJSONArray("songs")
                List(items.length()) { index ->
                    val item = items.getJSONObject(index)
                    Song(Uri.parse(item.getString("uri")), item.getString("name"), item.getString("album"), item.getString("artist"), item.getInt("order"))
                }
            } catch (_: Exception) { null }
            if (generation != scanGeneration.get()) return@Thread
            if (songs == null) { scanFolder(tree, true); return@Thread }
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != scanGeneration.get()) return@runOnUiThread
                showAlbums(tree, songs)
            }
        }.start()
    }

    private fun showAlbums(tree: Uri, songs: List<Song>) {
        val albums = songs.groupBy { it.artist to it.album }.toList()
        val choices = arrayOf("Rescan folder") + albums.map { "${it.first.second} — ${it.first.first} (${it.second.size})" }
        AlertDialog.Builder(this).setTitle("Choose album")
            .setItems(choices) { _, which ->
                if (which == 0) scanFolder(tree, true)
                else {
                    val album = albums[which - 1]
                    selectQueue(album.second, "${album.first.second}: ${album.second.size} tracks")
                }
            }.show()
    }

    private fun selectQueue(songs: List<Song>, label: String) {
        queue = songs
        queueIndex = 0
        show("$label selected. Press Play.")
    }

    private fun play() {
        val songs = queue.toList()
        if (songs.isEmpty()) { show("Choose audio, a folder, or an album first"); return }
        if (worker?.isAlive == true) { show("Stop playback before starting another file"); return }
        if (queueIndex !in songs.indices) queueIndex = 0
        stopping = false
        skipRequest.set(0)
        paused = false
        updatePlayButton()
        seekRequest.set(-1)
        durationUs = 0
        positionBaseUs = 0
        playbackRate = 0
        reloadScript.set(false)
        worker = Thread {
            while (!stopping && queueIndex in songs.indices) {
                val song = songs[queueIndex]
                show("${queueIndex + 1}/${songs.size}: ${song.name}")
                showSong(song)
                durationUs = 0; positionBaseUs = 0; playbackRate = 0; seekRequest.set(-1)
                try { decode(song.uri, scriptFile?.readText()) }
                catch (e: Exception) { if (!stopping) { show("Playback failed: ${e.message}"); break } }
                if (!stopping) {
                    val direction = skipRequest.getAndSet(0)
                    queueIndex = if (direction < 0) (queueIndex - 1).coerceAtLeast(0) else queueIndex + 1
                }
            }
            if (!stopping && queueIndex >= songs.size) show("Queue finished")
        }.also { it.start() }
    }

    private fun showSong(song: Song) {
        val retriever = MediaMetadataRetriever()
        var title = song.name
        var artist = song.artist
        var album = song.album
        var artwork: android.graphics.Bitmap? = null
        try {
            retriever.setDataSource(this, song.uri)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: title
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() } ?: artist
            album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() } ?: album
            retriever.embeddedPicture?.let { bytes ->
                artwork = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 4 })
            }
        } catch (_: Exception) { } finally { retriever.release() }
        val caption = listOf(artist, album).filter { it.isNotBlank() }.joinToString("  •  ").ifBlank { "Local audio" }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            trackTitle.text = title
            trackSubtitle.text = caption
            if (artwork != null) { cover.clearColorFilter(); cover.scaleType = ImageView.ScaleType.CENTER_CROP; cover.setImageBitmap(artwork) }
            else { cover.scaleType = ImageView.ScaleType.CENTER_INSIDE; cover.setColorFilter(Color.rgb(170, 184, 205)); cover.setImageResource(android.R.drawable.ic_media_play) }
        }
    }

    private fun decode(uri: Uri, selectedScript: String?) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        var engine: JamesDspLocalEngine? = null
        try {
            extractor.setDataSource(this, uri, null)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track found")
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0
            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("Unknown audio format")
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            val decoder = MediaCodec.createDecoderByType(mime).also { codec = it }
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var channels = 0
            var framesWritten = 0L
            var trackPaused = false
            var scriptResult: Int? = null
            var scriptError: String? = null
            fun loadScript(dsp: JamesDspLocalEngine, text: String) {
                scriptResult = null
                scriptError = null
                JamesDspWrapper.setLiveprog(dsp.handle, true, "player", text)
                check(scriptResult != null && scriptResult!! > 0) { "EEL script failed: ${scriptError ?: "invalid or empty script"}" }
            }
            while (!stopping && skipRequest.get() == 0 && !outputDone) {
                val seekUs = seekRequest.getAndSet(-1)
                if (seekUs >= 0) {
                    track?.pause()
                    track?.flush()
                    decoder.flush()
                    extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    positionBaseUs = extractor.sampleTime.coerceAtLeast(0)
                    framesWritten = 0
                    inputDone = false
                    if (!paused) track?.play()
                    trackPaused = paused
                }
                if (engine != null && reloadScript.getAndSet(false)) {
                    scriptFile?.let { loadScript(engine!!, it.readText()); show("Script enabled") }
                }
                if (paused) {
                    if (!trackPaused) { track?.pause(); trackPaused = true }
                    Thread.sleep(30)
                    continue
                } else if (trackPaused) { track?.play(); trackPaused = false }
                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = decoder.getInputBuffer(inputIndex) ?: error("Missing decoder input")
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                when (val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(track == null) { "Audio format changed during playback" }
                        val out = decoder.outputFormat
                        channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        check(channels == 1 || channels == 2) { "Only mono and stereo files are supported" }
                        val encoding = if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) out.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        check(encoding == AudioFormat.ENCODING_PCM_16BIT) { "Decoder did not provide 16-bit PCM" }
                        val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        playbackRate = rate
                        val messages = ProcessorMessageHandler()
                        val callbacks = object : JamesDspWrapper.JamesDspCallbacks {
                            override fun onLiveprogOutput(message: String) = messages.onLiveprogOutput(message)
                            override fun onLiveprogExec(id: String) = messages.onLiveprogExec(id)
                            override fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?) {
                                scriptResult = resultCode; scriptError = errorMessage
                                messages.onLiveprogResult(resultCode, id, errorMessage)
                            }
                            override fun onVdcParseError() = messages.onVdcParseError()
                            override fun onConvolverParseError(errorCode: ProcessorMessage.ConvolverErrorCode) = messages.onConvolverParseError(errorCode)
                        }
                        val dsp = JamesDspLocalEngine(applicationContext, callbacks).also { engine = it }
                        dsp.sampleRate = rate.toFloat()
                        // Complete preference loading before applying the selected script, so
                        // its asynchronous Liveprog setting cannot overwrite the selection.
                        runBlocking { dsp.syncWithPreferencesAsync() }
                        if (selectedScript != null) loadScript(dsp, selectedScript)
                        val minBuffer = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                        check(minBuffer > 0) { "Unsupported sample rate" }
                        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) attributes.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                        track = AudioTrack.Builder().setAudioAttributes(attributes.build())
                            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                            .setBufferSizeInBytes(minBuffer.coerceAtLeast(16384)).build().also { it.play() }
                        activeTrack = track
                    }
                    else -> if (outputIndex >= 0) {
                        val buffer = decoder.getOutputBuffer(outputIndex) ?: error("Missing decoder output")
                        if (info.size > 0) {
                            check(channels > 0 && track != null && engine != null) { "Decoder output format unavailable" }
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            val shorts = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                            val raw = ShortArray(shorts.remaining()).also { shorts.get(it) }
                            val stereo = if (channels == 1) ShortArray(raw.size * 2) { raw[it / 2] } else raw
                            check(stereo.size % 2 == 0) { "Incomplete stereo frame" }
                            val processed = ShortArray(stereo.size)
                            engine!!.processInt16(stereo, processed)
                            var written = 0
                            while (!stopping && skipRequest.get() == 0 && written < processed.size) {
                                val n = track!!.write(processed, written, processed.size - written, AudioTrack.WRITE_BLOCKING)
                                check(n > 0) { "Audio output error $n" }
                                written += n
                                framesWritten += n / 2
                            }
                        }
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        decoder.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            // Let the final output buffer play before releasing the track.
            if (!stopping && skipRequest.get() == 0) track?.let { while (!stopping && skipRequest.get() == 0 && (it.playbackHeadPosition.toLong() and 0xffffffffL) < framesWritten) Thread.sleep(20) }
        } finally {
            activeTrack = null
            track?.release(); codec?.release(); extractor.release(); engine?.close()
        }
    }

    override fun onDestroy() { stop(); uiHandler.removeCallbacks(updateProgress); unregisterLocalReceiver(reloadReceiver); super.onDestroy() }
}
