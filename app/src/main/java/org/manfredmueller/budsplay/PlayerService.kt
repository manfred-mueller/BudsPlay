package org.manfredmueller.budsplay

import android.Manifest
import android.app.Notification
import android.content.pm.PackageManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.media.session.MediaButtonReceiver

class PlayerService : Service() {

    companion object {
        const val TAG = "BudsPlay"
        const val REPEAT_PAUSE_MS = 5_000L
        const val CHANNEL_ID = "playback_channel"
        const val NOTIFICATION_ID = 1
        const val DEFAULT_EQ_PRESET = 2  // Index von "Entspannung" in eqPresets

        // Keep-Buds-on: hochfrequenter Ton hält Bluetooth-Buds wach
        const val KEEP_ALIVE_FREQ_HZ = 16196.0
        const val KEEP_ALIVE_DURATION_S = 5
        const val KEEP_ALIVE_INTERVAL_MS = 60_000L
        const val KEEP_ALIVE_SAMPLE_RATE = 44100
        // So niedrig wie möglich, so hoch wie nötig: Bei den meisten BT-Buds hält
        // schon der aktive Stream die Verbindung – Amplitude nur erhöhen, falls
        // die Buds trotzdem abschalten (Schwelle ist gerätespezifisch).
        const val KEEP_ALIVE_AMPLITUDE = 0.02
    }

    inner class LocalBinder : Binder() {
        fun getService(): PlayerService = this@PlayerService
    }

    private val binder = LocalBinder()

    // Wiederholung mit Pause; wird bei Pause, Stopp oder neuer Wahl abgebrochen
    private val repeatHandler = Handler(Looper.getMainLooper())
    private var repeatPending = false

    private fun scheduleRepeat(slot: Int) {
        repeatPending = true
        repeatHandler.postDelayed({
            if (repeatPending && currentSlot == slot && isBluetoothOutputActive()) restartForRepeat(slot)
        }, REPEAT_PAUSE_MS)
    }

    private fun cancelRepeat() {
        repeatPending = false
        repeatHandler.removeCallbacksAndMessages(null)
        stopAnnouncement()
    }

    // Zählt Ansage-Starts; alte Ansagen dürfen keinen Track mehr starten
    private var announceToken = 0
    // true, sobald der Track vorbereitet ist (verhindert start() auf nicht bereitem Player)
    private var trackReady = false
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private lateinit var focusRequest: AudioFocusRequest
    private var mediaPlayer: MediaPlayer? = null
    private var equalizer: Equalizer? = null
    val heartbeatGenerator = HeartbeatGenerator()

    // Aktuell gewählter Preset-Index (Standard = Entspannung)
    var eqPresetIndex: Int = DEFAULT_EQ_PRESET

    // Lautstärke = Systemlautstärke Musik (0.0–1.0), keine eigene App-Lautstärke mehr
    val volume: Float
        get() = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() /
                audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    // Nach transientem Fokusverlust nur fortsetzen, wenn vorher gespielt wurde
    private var resumeOnFocusGain = false

    // ── Nur-Bluetooth-Ausgabe ────────────────────────────────────────
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pauseForOutputLoss()
        }
    }

    /** True, wenn ein Bluetooth-Gerät als Audioausgabe aktiv ist */
    fun isBluetoothOutputActive(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }

    /** Herzschlag ein-/ausschalten und sofort synchronisieren */
    fun setHeartbeatEnabled(on: Boolean) {
        heartbeatGenerator.isEnabled = on
        syncHeartbeat()
    }

    /** Herzschlag läuft nur bei aktiver Wiedergabe und Bluetooth-Ausgabe */
    private fun syncHeartbeat() {
        val shouldRun = heartbeatGenerator.isEnabled && isPlaying() && isBluetoothOutputActive()
        if (shouldRun) {
            if (!heartbeatGenerator.isPlaying) heartbeatGenerator.start()
        } else if (heartbeatGenerator.isPlaying) {
            heartbeatGenerator.stop()
        }
    }

    // ── Einstellungen pro Track ──────────────────────────────────────
    private val slotPrefs by lazy { getSharedPreferences("slot_settings", MODE_PRIVATE) }

    fun getSlotInt(slot: Int, key: String, def: Int): Int = slotPrefs.getInt("s${slot}_$key", def)
    fun getSlotBool(slot: Int, key: String, def: Boolean): Boolean = slotPrefs.getBoolean("s${slot}_$key", def)

    private fun saveSlot(key: String, value: Any) {
        if (currentSlot !in 0..2) return
        slotPrefs.edit {
            when (value) {
                is Int -> putInt("s${currentSlot}_$key", value)
                is Boolean -> putBoolean("s${currentSlot}_$key", value)
            }
        }
    }

    /** Wendet die gespeicherten Einstellungen des Tracks an; beim Start der Wiedergabe */
    /** Speichert die aktuelle Systemlautstärke für den angegebenen Slot (auch bei Hardware-Tasten) */
    private fun storeVolumeFor(slot: Int) {
        if (slot !in 0..2) return
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val pct = (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
        slotPrefs.edit { putInt("s${slot}_volume", pct) }
    }

    private fun applySlotSettings(slot: Int) {
        if (slot !in 0..2) return
        val savedVol = getSlotInt(slot, "volume", -1)
        if (savedVol >= 0) {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (savedVol / 100f * max).roundToInt(), 0)
        }
        heartbeatGenerator.bpm = getSlotInt(slot, "hb_bpm", 40)
        heartbeatGenerator.volume = getSlotInt(slot, "hb_vol", 30) / 100f
        heartbeatGenerator.isEnabled = getSlotBool(slot, "hb_on", false)
    }

    /** Nutzeraktionen: ändern und für den aktuellen Track speichern */
    fun userSetHeartbeatEnabled(on: Boolean) { setHeartbeatEnabled(on); saveSlot("hb_on", on) }
    fun userSetHeartbeatBpm(bpm: Int) { heartbeatGenerator.bpm = bpm; saveSlot("hb_bpm", bpm) }
    fun userSetHeartbeatVolume(pct: Int) { heartbeatGenerator.volume = pct / 100f; saveSlot("hb_vol", pct) }

    /** Hinweis, wenn Wiedergabe ohne Bluetooth-Kopfhörer angefragt wird */
    private fun bluetoothOutputOrHint(): Boolean {
        if (isBluetoothOutputActive()) return true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(noOutput = true))
        }
        Toast.makeText(this, R.string.no_output_hint, Toast.LENGTH_SHORT).show()
        return false
    }

    /** Ausgabe ist weggefallen (Buds raus, BT getrennt): laufende Wiedergabe pausieren */
    private fun pauseForOutputLoss() {
        if (mediaPlayer?.isPlaying == true) {
            mediaPlayer?.pause()
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
            onPlaybackChanged?.invoke(false)
        }
    }

    // ── Keep-Buds-on ─────────────────────────────────────────────────
    private val keepAliveHandler = Handler(Looper.getMainLooper())
    private var keepAliveTrack: AudioTrack? = null
    private val keepAliveSamples: ShortArray by lazy { buildKeepAliveTone() }

    var keepBudsOn: Boolean = false
        set(value) {
            field = value
            keepAliveHandler.removeCallbacksAndMessages(null)
            if (value) keepAliveHandler.post(keepAliveRunnable) else stopKeepAliveTone()
        }

    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            if (!keepBudsOn) return
            // Nur senden, wenn gerade keine andere Audioquelle aktiv ist
            if (!audioManager.isMusicActive && isBluetoothOutputActive()) playKeepAliveTone()
            keepAliveHandler.postDelayed(this, KEEP_ALIVE_INTERVAL_MS)
        }
    }

    /** Erzeugt den 16,2-kHz-Sinuston mit Fade-In/Out (verhindert Knackser) */
    private fun buildKeepAliveTone(): ShortArray {
        val numSamples = KEEP_ALIVE_SAMPLE_RATE * KEEP_ALIVE_DURATION_S
        val fadeSamples = KEEP_ALIVE_SAMPLE_RATE / 20  // 50 ms
        val amplitude = Short.MAX_VALUE * KEEP_ALIVE_AMPLITUDE
        return ShortArray(numSamples) { i ->
            val fade = when {
                i < fadeSamples -> i.toDouble() / fadeSamples
                i > numSamples - fadeSamples -> (numSamples - i).toDouble() / fadeSamples
                else -> 1.0
            }
            (amplitude * fade * sin(2.0 * PI * KEEP_ALIVE_FREQ_HZ * i / KEEP_ALIVE_SAMPLE_RATE))
                .toInt().toShort()
        }
    }

    private fun playKeepAliveTone() {
        stopKeepAliveTone()
        keepAliveTrack = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(KEEP_ALIVE_SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            keepAliveSamples.size * 2,
            AudioTrack.MODE_STATIC,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        ).apply {
            write(keepAliveSamples, 0, keepAliveSamples.size)
            play()
        }
        // Track nach Abspielende freigeben (Runnable bleibt unberührt)
        keepAliveHandler.postDelayed({ stopKeepAliveTone() }, (KEEP_ALIVE_DURATION_S + 1) * 1000L)
    }

    private fun stopKeepAliveTone() {
        keepAliveTrack?.let {
            try { it.stop() } catch (e: Exception) { Log.w(TAG, "AudioTrack bereits gestoppt", e) }
            it.release()
        }
        keepAliveTrack = null
    }

    // Vordefinierte Presets: Name → Gain-Werte in mB pro Band (5 Bänder: 60Hz, 230Hz, 910Hz, 3.6kHz, 14kHz)
    val eqPresets: List<Pair<Int, ShortArray>> = listOf(
        R.string.eq_bass_boost  to shortArrayOf(600, 400, 0, 0, 0),
        R.string.eq_vocal       to shortArrayOf(-200, 0, 400, 300, 0),
        R.string.eq_relax       to shortArrayOf(200, 100, 0, -100, 200),
        R.string.eq_flat        to shortArrayOf(0, 0, 0, 0, 0)   // Aus – am Ende
    )

    var track0: Uri? = null
        set(value) {
            val changed = field != value
            field = value
            if (changed && currentSlot == 0) currentSlot = -1
        }
    var track1: Uri? = null
        set(value) {
            val changed = field != value
            field = value
            if (changed && currentSlot == 1) currentSlot = -1
        }
    var track2: Uri? = null
        set(value) {
            val changed = field != value
            field = value
            if (changed && currentSlot == 2) currentSlot = -1
        }
    var currentSlot: Int = 1
        private set

    private var announcementPlayer: MediaPlayer? = null  // Für Sprachansagen

    var onSlotChanged: ((slot: Int, title: String) -> Unit)? = null
    var onPlaybackChanged: ((playing: Boolean) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        createNotificationChannel()
        setupMediaSession()
        setupAudioFocus()
        ContextCompat.registerReceiver(
            this, noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        repeatHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(noisyReceiver) } catch (e: IllegalArgumentException) { Log.w(TAG, "Receiver nicht registriert", e) }
        keepAliveHandler.removeCallbacksAndMessages(null)
        stopKeepAliveTone()
        heartbeatGenerator.release()
        abandonAudioFocus()
        equalizer?.release()
        mediaPlayer?.release()
        announcementPlayer?.release()
        mediaSession.release()
        super.onDestroy()
    }

    /** Spielt Ansage ab und startet Track danach */
    private fun playAnnouncementThenPlay(announcementResId: Int) {
        cancelRepeat()  // bricht auch eine laufende Ansage ab
        if (!isBluetoothOutputActive()) return
        applySlotSettings(currentSlot)
        val token = announceToken
        val player = MediaPlayer.create(this, announcementResId)
        if (player == null) {
            startTrack()
            return
        }
        announcementPlayer = player
        player.setVolume(0.25f, 0.25f)  // 25% Lautstärke (~-12dB)
        player.setOnCompletionListener {
            it.release()
            if (announcementPlayer === it) announcementPlayer = null
            // Nur starten, wenn in der Zwischenzeit keine neue Aktion gestartet wurde
            if (token == announceToken) startTrack()
        }
        player.start()
    }

    /** Wiederholung: Track ohne Ansage neu starten (Ansage nur bei manuellem Start) */
    private fun restartForRepeat(slot: Int) {
        if (!trackReady || mediaPlayer == null) {
            playSlot(slot)
            return
        }
        applySlotSettings(slot)
        startTrack()
    }

    /** Startet den Track, sofern er vorbereitet ist */
    private fun startTrack() {
        if (!trackReady || mediaPlayer == null) return
        try {
            stopKeepAliveTone()
            requestAudioFocus()
            mediaPlayer?.setVolume(1f, 1f)
            mediaPlayer?.start()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Track konnte nicht gestartet werden", e)
            return
        }
        updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
        startForeground(NOTIFICATION_ID, buildNotification())
        onPlaybackChanged?.invoke(true)
    }

    /** Bricht eine laufende Ansage ab, sie startet danach keinen Track mehr */
    private fun stopAnnouncement() {
        announceToken++
        announcementPlayer?.let { p ->
            p.setOnCompletionListener(null)
            try {
                p.stop()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Ansage konnte nicht gestoppt werden", e)
            }
            p.release()
        }
        announcementPlayer = null
    }

    /** Spielt Ansage-MP3 ab (nur Ansage, kein Auto-Play) */
    private fun playAnnouncement(resourceId: Int) {
        if (!isBluetoothOutputActive()) return
        announcementPlayer?.release()
        announcementPlayer = MediaPlayer.create(this, resourceId)
        announcementPlayer?.setVolume(0.25f, 0.25f)  // 25% Lautstärke (~-12dB)
        announcementPlayer?.setOnCompletionListener {
            it.release()
            announcementPlayer = null
        }
        announcementPlayer?.start()
    }

    private fun setupMediaSession() {
        mediaSession = MediaSessionCompat(this, "BudsPlay").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    cancelRepeat()
                    if (mediaPlayer?.isPlaying != true && !bluetoothOutputOrHint()) return
                    // Single Tap → Play/Pause des aktuellen Slots
                    if (mediaPlayer?.isPlaying == true) {
                        mediaPlayer?.pause()
                        updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                        onPlaybackChanged?.invoke(false)
                    } else if (currentSlot in 0..2) {
                        // Wenn nichts vorbereitet → aktuellen Slot spielen (mit prepareAsync)
                        if (mediaPlayer == null) {
                            playSlot(currentSlot)
                        } else {
                            // Track ist bereits vorbereitet → Ansage + direkt starten
                            val announcementResId = when (currentSlot) {
                                0 -> R.raw.track1
                                1 -> R.raw.track2
                                else -> R.raw.track3
                            }
                            playAnnouncementThenPlay(announcementResId)
                        }
                    }
                }
                override fun onPause() {
                    cancelRepeat()
                    mediaPlayer?.pause()
                    updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                    onPlaybackChanged?.invoke(false)
                }
                override fun onStop() {
                    cancelRepeat()
                    mediaPlayer?.stop()
                    setActive(false)
                    updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    onPlaybackChanged?.invoke(false)
                }
                // Double Tap → vorheriger Slot (zyklisch: 0→2→1→0)
                override fun onSkipToPrevious() {
                    val nextSlot = when (currentSlot) {
                        0 -> 2
                        1 -> 0
                        else -> 1
                    }
                    playSlot(nextSlot)
                }
                // Triple Tap → nächster Slot (zyklisch: 0→1→2→0)
                override fun onSkipToNext() {
                    val nextSlot = when (currentSlot) {
                        0 -> 1
                        1 -> 2
                        else -> 0
                    }
                    playSlot(nextSlot)
                }
            })
        }
        updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
        mediaSession.isActive = true
    }

    private fun updatePlaybackState(state: Int) {
        val position = mediaPlayer?.currentPosition?.toLong() ?: 0L
        val ps = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_STOP
            )
            .setState(state, position, 1.0f)
            .build()
        mediaSession.setPlaybackState(ps)
        syncHeartbeat()
    }

    private fun updateMetadata(title: String) {
        val meta = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, mediaPlayer?.duration?.toLong() ?: -1L)
            .build()
        mediaSession.setMetadata(meta)
    }

    private fun setupAudioFocus() {
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        resumeOnFocusGain = false
                        mediaSession.controller.transportControls.pause()
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        resumeOnFocusGain = mediaPlayer?.isPlaying == true
                        mediaPlayer?.pause()
                        updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                        onPlaybackChanged?.invoke(false)
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        if (resumeOnFocusGain) {
                            resumeOnFocusGain = false
                            mediaPlayer?.start()
                            updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                            onPlaybackChanged?.invoke(true)
                        }
                    }
                }
            }
            .build()
    }

    private fun requestAudioFocus() { audioManager.requestAudioFocus(focusRequest) }
    private fun abandonAudioFocus() { audioManager.abandonAudioFocusRequest(focusRequest) }

    fun playSlot(slot: Int) {
        cancelRepeat()
        if (!bluetoothOutputOrHint()) return
        storeVolumeFor(currentSlot)
        applySlotSettings(slot)

        val uri = (if (slot == 0) track0 else if (slot == 1) track1 else track2) ?: return

        // Track bereits vorbereitet → direkt starten
        if (currentSlot == slot && mediaPlayer != null) {
            onSlotChanged?.invoke(slot, titleFromUri(uri))
            playAnnouncementThenPlay(
                when (slot) {
                    0 -> R.raw.track1
                    1 -> R.raw.track2
                    else -> R.raw.track3
                }
            )
            return
        }

        // Sonst neu laden
        currentSlot = slot
        trackReady = false
        mediaPlayer?.reset() ?: run { mediaPlayer = MediaPlayer() }

        mediaPlayer?.apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            setDataSource(applicationContext, uri)
            setOnPreparedListener {
                trackReady = true
                stopKeepAliveTone()
                requestAudioFocus()
                setVolume(1f, 1f)
                // Equalizer an neue AudioSession hängen
                applyEqualizer(audioSessionId)
                mediaSession.isActive = true
                val title = titleFromUri(uri)
                updateMetadata(title)
                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                startForeground(NOTIFICATION_ID, buildNotification())

                // Sprachansage: "Track 1", "Track 2" oder "Track 3"
                val announcementResId = when (slot) {
                    0 -> R.raw.track1
                    1 -> R.raw.track2
                    else -> R.raw.track3
                }
                playAnnouncementThenPlay(announcementResId)

                onSlotChanged?.invoke(slot, title)
                onPlaybackChanged?.invoke(true)
            }
            setOnCompletionListener {
                // Repeat-Einstellung prüfen
                val repeatMode = TrackPrefs.loadRepeatMode(applicationContext, slot)
                if (repeatMode == 1 && currentSlot == slot) {
                    // Repeat aktiv & Slot nicht gewechselt → nach Pause erneut abspielen
                    scheduleRepeat(slot)
                } else {
                    updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
                    onPlaybackChanged?.invoke(false)
                }
            }
            setOnErrorListener { _, _, _ ->
                // Defekte/nicht lesbare Datei: Player zurücksetzen statt hängen bleiben
                currentSlot = -1
                trackReady = false
                stopAnnouncement()
                reset()
                updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
                onPlaybackChanged?.invoke(false)
                true
            }
            prepareAsync()
        }
    }

    /**
     * Lädt einen Track vor ohne ihn abzuspielen.
     * Wird beim App-Start aufgerufen damit Play sofort verfügbar ist.
     */
    fun prepareSlot(slot: Int) {
        val uri = (if (slot == 0) track0 else if (slot == 1) track1 else track2) ?: return
        cancelRepeat()  // stoppt auch eine laufende Ansage
        storeVolumeFor(currentSlot)
        currentSlot = slot
        trackReady = false

        mediaPlayer?.reset() ?: run { mediaPlayer = MediaPlayer() }

        mediaPlayer?.apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            setDataSource(applicationContext, uri)
            setOnPreparedListener {
                trackReady = true
                // Kein start() — aber Audio Focus anfordern!
                requestAudioFocus()
                setVolume(1f, 1f)
                applyEqualizer(audioSessionId)
                val title = titleFromUri(uri)
                updateMetadata(title)
                updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                mediaSession.isActive = true  // ← wichtig!
                startForeground(NOTIFICATION_ID, buildNotification())  // ← Notification zeigen
                onSlotChanged?.invoke(slot, title)
                onPlaybackChanged?.invoke(false)
            }
            setOnCompletionListener {
                // Repeat-Einstellung prüfen
                val repeatMode = TrackPrefs.loadRepeatMode(applicationContext, slot)
                if (repeatMode == 1 && currentSlot == slot) {
                    // Repeat aktiv & Slot nicht gewechselt → Track erneut vorbereiten
                    prepareSlot(slot)
                } else {
                    updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
                    onPlaybackChanged?.invoke(false)
                }
            }
            setOnErrorListener { _, _, _ ->
                // Defekte/nicht lesbare Datei: Player zurücksetzen statt hängen bleiben
                currentSlot = -1
                trackReady = false
                stopAnnouncement()
                reset()
                updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
                onPlaybackChanged?.invoke(false)
                true
            }
            prepareAsync()
        }
    }

    fun togglePlayPause() {
        cancelRepeat()
        if (mediaPlayer?.isPlaying != true && !bluetoothOutputOrHint()) return
        if (mediaPlayer?.isPlaying == true) {
            mediaPlayer?.pause()
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
            onPlaybackChanged?.invoke(false)
        } else if (currentSlot in 0..2) {
            // Ansage abspielen, dann Track starten
            val announcementResId = when (currentSlot) {
                0 -> R.raw.track1
                1 -> R.raw.track2
                else -> R.raw.track3
            }
            playAnnouncementThenPlay(announcementResId)
        }
    }

    fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true
    fun getDuration(): Int = mediaPlayer?.duration ?: 0
    fun getPosition(): Int = mediaPlayer?.currentPosition ?: 0
    fun seekTo(ms: Int) { mediaPlayer?.seekTo(ms) }

    fun stopPlayback() {
        cancelRepeat()
        storeVolumeFor(currentSlot)
        mediaSession.controller.transportControls.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Setzt die Systemlautstärke Musik (0.0–1.0) */
    fun setVolume(v: Float) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC, (v.coerceIn(0f, 1f) * max).roundToInt(), 0
        )
        saveSlot("volume", (v.coerceIn(0f, 1f) * 100).roundToInt())
    }

    fun setEqPreset(index: Int) {
        eqPresetIndex = index
        mediaPlayer?.audioSessionId?.let { applyEqualizer(it) }
    }

    private fun applyEqualizer(sessionId: Int) {
        equalizer?.release()
        equalizer = Equalizer(0, sessionId).apply {
            enabled = true
            val gains = eqPresets[eqPresetIndex.coerceIn(0, eqPresets.size - 1)].second
            for (band in 0 until numberOfBands.toInt()) {
                if (band < gains.size) setBandLevel(band.toShort(), gains[band])
            }
        }
    }

    fun titleFromUri(uri: Uri): String = try {
        (uri.lastPathSegment?.substringAfterLast('/') ?: "?")
            .removeSuffix(".mp3").removeSuffix(".MP3")
            .removeSuffix(".wav").removeSuffix(".WAV")
            .removeSuffix(".flac").removeSuffix(".FLAC")
            .removeSuffix(".ogg").removeSuffix(".OGG")
            .removeSuffix(".aac").removeSuffix(".AAC")
            .removeSuffix(".m4a").removeSuffix(".M4A")
    } catch (e: Exception) { Log.w(TAG, "Titel nicht lesbar", e); "?" }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(noOutput: Boolean = false): Notification {
        val title = when {
            currentSlot == 0 && track0 != null -> titleFromUri(track0!!)
            currentSlot == 1 && track1 != null -> titleFromUri(track1!!)
            currentSlot == 2 && track2 != null -> titleFromUri(track2!!)
            else -> getString(R.string.app_name)
        }

        val actIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(if (noOutput) getString(R.string.notification_no_output) else if (currentSlot in 0..2) getString(R.string.track_index, currentSlot + 1) else "")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(actIntent)
            .addAction(android.R.drawable.ic_media_previous,
                getString(R.string.notification_track_prev),
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS))
            .addAction(
                if (isPlaying()) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                getString(R.string.notification_play_pause),
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY_PAUSE))
            .addAction(android.R.drawable.ic_media_next,
                getString(R.string.notification_track_next),
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_NEXT))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }
}
