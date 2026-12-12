package com.prince.mstudiopro

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var videoView: VideoView
    private lateinit var emptyProjectBox: LinearLayout
    private lateinit var processingOverlay: LinearLayout
    private lateinit var tvStatusOverlay: TextView
    private lateinit var tvTimeDisplay: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var tvTimelineInfo: TextView
    private lateinit var timelineTrackContainer: LinearLayout
    private lateinit var etPrompt: EditText

    private lateinit var btnAddMusic: Button
    private lateinit var btnAddSfx: Button
    private lateinit var btnAddRefVideos: Button
    private lateinit var tvClearExtras: TextView

    // Interactive Touch Inspector Views
    private lateinit var clipInspectorBar: View
    private lateinit var tvSelectedClipLabel: TextView
    private lateinit var btnChangeClipFx: Button
    private lateinit var btnToggleClipSfx: Button
    private lateinit var btnTrimClipTime: Button
    private lateinit var btnDeleteClip: Button
    private lateinit var btnReRenderManual: Button

    private var rawMainVideoUri: Uri? = null
    private var currentPreviewUri: Uri? = null
    private var selectedMusicUri: Uri? = null
    private var selectedSfxUri: Uri? = null
    private val referenceVideoUris = ArrayList<String>()
    private val timerHandler = Handler(Looper.getMainLooper())

    // Editable interactive list of timeline clips
    private val interactiveClips = mutableListOf<EditClipPlan>()
    private var selectedClipIndex: Int = -1

    private val availableEffects = arrayOf("zoom_in", "shake", "flash", "zoom_shake", "dark_phonk", "normal")

    private val pickMainVideoLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            rawMainVideoUri = uri
            interactiveClips.clear()
            selectedClipIndex = -1
            clipInspectorBar.visibility = View.GONE
            btnReRenderManual.visibility = View.GONE
            loadVideoIntoPlayer(uri, isEditedResult = false)
        }
    }

    private val pickMusicLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            selectedMusicUri = uri
            btnAddMusic.text = "🎵 Phonk Loaded ✓"
            btnAddMusic.setTextColor(Color.parseColor("#00E676"))
            tvClearExtras.visibility = View.VISIBLE
            if (interactiveClips.isNotEmpty()) btnReRenderManual.visibility = View.VISIBLE
        }
    }

    private val pickSfxLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            selectedSfxUri = uri
            btnAddSfx.text = "🔊 SFX Loaded ✓"
            btnAddSfx.setTextColor(Color.parseColor("#00E676"))
            tvClearExtras.visibility = View.VISIBLE
            if (interactiveClips.isNotEmpty()) btnReRenderManual.visibility = View.VISIBLE
        }
    }

    private val pickRefVideosLauncher = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (!uris.isNullOrEmpty()) {
            referenceVideoUris.clear()
            uris.take(3).forEach { referenceVideoUris.add(it.toString()) }
            btnAddRefVideos.text = "🎬 Ref (${referenceVideoUris.size}/3) ✓"
            btnAddRefVideos.setTextColor(Color.parseColor("#00E5FF"))
            tvClearExtras.visibility = View.VISIBLE
        }
    }

    private val editReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            processingOverlay.visibility = View.GONE
            when (intent?.action) {
                "com.prince.mstudiopro.EDIT_COMPLETE" -> {
                    val outUriStr = intent.getStringExtra("OUTPUT_URI")
                    val segmentsJson = intent.getStringExtra("SEGMENTS_JSON") ?: "[]"
                    if (outUriStr != null) {
                        val outUri = Uri.parse(outUriStr)
                        loadVideoIntoPlayer(outUri, isEditedResult = true)
                        loadSegmentsIntoInteractiveTimeline(segmentsJson)
                        Toast.makeText(this@MainActivity, "Ready! Tap any clip on timeline to customize.", Toast.LENGTH_LONG).show()
                    }
                }
                "com.prince.mstudiopro.EDIT_ERROR" -> {
                    val err = intent.getStringExtra("ERROR_MSG") ?: "Error occurred"
                    Toast.makeText(this@MainActivity, "Error: $err", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        videoView = findViewById(R.id.videoView)
        emptyProjectBox = findViewById(R.id.emptyProjectBox)
        processingOverlay = findViewById(R.id.processingOverlay)
        tvStatusOverlay = findViewById(R.id.tvStatusOverlay)
        tvTimeDisplay = findViewById(R.id.tvTimeDisplay)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        tvTimelineInfo = findViewById(R.id.tvTimelineInfo)
        timelineTrackContainer = findViewById(R.id.timelineTrackContainer)
        etPrompt = findViewById(R.id.etPrompt)

        btnAddMusic = findViewById(R.id.btnAddMusic)
        btnAddSfx = findViewById(R.id.btnAddSfx)
        btnAddRefVideos = findViewById(R.id.btnAddRefVideos)
        tvClearExtras = findViewById(R.id.tvClearExtras)

        clipInspectorBar = findViewById(R.id.clipInspectorBar)
        tvSelectedClipLabel = findViewById(R.id.tvSelectedClipLabel)
        btnChangeClipFx = findViewById(R.id.btnChangeClipFx)
        btnToggleClipSfx = findViewById(R.id.btnToggleClipSfx)
        btnTrimClipTime = findViewById(R.id.btnTrimClipTime)
        btnDeleteClip = findViewById(R.id.btnDeleteClip)
        btnReRenderManual = findViewById(R.id.btnReRenderManual)

        requestAppPermissions()
        setupListeners()
        setupInspectorListeners()
        handleNotificationIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val resultUriStr = intent?.getStringExtra("OPEN_RESULT_URI")
        if (!resultUriStr.isNullOrEmpty()) {
            val uri = Uri.parse(resultUriStr)
            loadVideoIntoPlayer(uri, isEditedResult = true)
        }
    }

    private fun setupListeners() {
        emptyProjectBox.setOnClickListener { pickMainVideoLauncher.launch("video/*") }
        findViewById<TextView>(R.id.tvChangeVideo).setOnClickListener { pickMainVideoLauncher.launch("video/*") }

        btnAddMusic.setOnClickListener { pickMusicLauncher.launch("audio/*") }
        btnAddSfx.setOnClickListener { pickSfxLauncher.launch("audio/*") }
        btnAddRefVideos.setOnClickListener { pickRefVideosLauncher.launch("video/*") }

        tvClearExtras.setOnClickListener {
            selectedMusicUri = null
            selectedSfxUri = null
            referenceVideoUris.clear()
            btnAddMusic.text = "🎵 + Phonk/BGM"
            btnAddMusic.setTextColor(Color.parseColor("#00E5FF"))
            btnAddSfx.text = "🔊 + SFX (Sharingan)"
            btnAddSfx.setTextColor(Color.parseColor("#FFD54F"))
            btnAddRefVideos.text = "🎬 + Ref (0/3 Optional)"
            btnAddRefVideos.setTextColor(Color.parseColor("#B0B8C4"))
            tvClearExtras.visibility = View.GONE
        }

        findViewById<Button>(R.id.btnApiKey).setOnClickListener { showApiKeyDialog() }

        btnPlayPause.setOnClickListener {
            if (currentPreviewUri == null) return@setOnClickListener
            if (videoView.isPlaying) {
                videoView.pause()
                btnPlayPause.text = "Play"
            } else {
                videoView.start()
                btnPlayPause.text = "Pause"
                startTimeUpdater()
            }
        }

        findViewById<Button>(R.id.btnExport).setOnClickListener { startAutoEditing(useManualPlan = false) }
        btnReRenderManual.setOnClickListener { startAutoEditing(useManualPlan = true) }

        findViewById<Button>(R.id.presetAddManualClip).setOnClickListener {
            if (rawMainVideoUri == null) {
                Toast.makeText(this, "Select Main Video first (+)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val lastEnd = interactiveClips.lastOrNull()?.endSec ?: 0.0
            interactiveClips.add(EditClipPlan(lastEnd, lastEnd + 0.35, "zoom_shake", false, "Custom Cut"))
            selectedClipIndex = interactiveClips.size - 1
            refreshInteractiveTimeline()
            updateInspectorBar()
            btnReRenderManual.visibility = View.VISIBLE
        }

        findViewById<Button>(R.id.presetPhonkBeat).setOnClickListener {
            etPrompt.setText("Create an extreme Phonk beat-sync edit! Rapid-fire 10-12 millisecond cuts (0.2s-0.35s) on the beat drop with hard zoom-in, camera shake, white flash, and dark phonk color grading.")
        }
        findViewById<Button>(R.id.presetAnimeAmv).setOnClickListener {
            etPrompt.setText("Make an intense Anime AMV edit synced to the Phonk bass. Trigger the SFX sound effect (Sharingan/Swoosh) on dramatic eye/power moments with camera shake and white flash.")
        }
        findViewById<Button>(R.id.presetStyleFusion).setOnClickListener {
            etPrompt.setText("Analyze my optional reference videos (if provided) and fuse their fast beat-cut rhythm and zoom/shake transitions into my main video.")
        }
        findViewById<Button>(R.id.presetOpenSaved).setOnClickListener {
            val target = currentPreviewUri ?: rawMainVideoUri
            if (target != null) {
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(target, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(viewIntent, "Open Video With"))
            } else {
                Toast.makeText(this, "No video available yet", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupInspectorListeners() {
        btnChangeClipFx.setOnClickListener {
            if (selectedClipIndex !in interactiveClips.indices) return@setOnClickListener
            val clip = interactiveClips[selectedClipIndex]
            AlertDialog.Builder(this)
                .setTitle("Choose Camera Effect for Clip #${selectedClipIndex + 1}")
                .setItems(availableEffects) { _, which ->
                    clip.effect = availableEffects[which]
                    refreshInteractiveTimeline()
                    updateInspectorBar()
                    btnReRenderManual.visibility = View.VISIBLE
                }
                .show()
        }

        btnToggleClipSfx.setOnClickListener {
            if (selectedClipIndex !in interactiveClips.indices) return@setOnClickListener
            val clip = interactiveClips[selectedClipIndex]
            clip.triggerSfx = !clip.triggerSfx
            refreshInteractiveTimeline()
            updateInspectorBar()
            btnReRenderManual.visibility = View.VISIBLE
        }

        btnTrimClipTime.setOnClickListener {
            if (selectedClipIndex !in interactiveClips.indices) return@setOnClickListener
            val clip = interactiveClips[selectedClipIndex]

            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 24, 48, 12)
            }
            val etStart = EditText(this).apply {
                hint = "Start Second (e.g. 1.20)"
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(String.format(Locale.US, "%.2f", clip.startSec))
            }
            val etEnd = EditText(this).apply {
                hint = "End Second (e.g. 1.55)"
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(String.format(Locale.US, "%.2f", clip.endSec))
            }
            layout.addView(etStart)
            layout.addView(etEnd)

            AlertDialog.Builder(this)
                .setTitle("Adjust Clip #${selectedClipIndex + 1} Timing (Seconds)")
                .setView(layout)
                .setPositiveButton("Update") { _, _ ->
                    val newS = etStart.text.toString().toDoubleOrNull() ?: clip.startSec
                    val newE = etEnd.text.toString().toDoubleOrNull() ?: clip.endSec
                    if (newE > newS) {
                        clip.startSec = newS
                        clip.endSec = newE
                        refreshInteractiveTimeline()
                        updateInspectorBar()
                        btnReRenderManual.visibility = View.VISIBLE
                    } else {
                        Toast.makeText(this, "End time must be greater than start time", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        btnDeleteClip.setOnClickListener {
            if (selectedClipIndex !in interactiveClips.indices) return@setOnClickListener
            interactiveClips.removeAt(selectedClipIndex)
            selectedClipIndex = if (interactiveClips.isNotEmpty()) 0 else -1
            refreshInteractiveTimeline()
            updateInspectorBar()
            btnReRenderManual.visibility = View.VISIBLE
        }
    }

    private fun loadVideoIntoPlayer(uri: Uri, isEditedResult: Boolean) {
        currentPreviewUri = uri
        emptyProjectBox.visibility = View.GONE
        videoView.setVideoURI(uri)
        videoView.setOnPreparedListener { mp ->
            mp.isLooping = true
            videoView.start()
            btnPlayPause.text = "Pause"
            startTimeUpdater()
            if (!isEditedResult && interactiveClips.isEmpty()) {
                tvTimelineInfo.text = "TIMELINE • Raw Video (${formatMs(videoView.duration)}) — Tap Auto Edit or '+ Add Cut Manually'"
                showDefaultTrackBlock(videoView.duration)
            }
        }
    }

    private fun showDefaultTrackBlock(durationMs: Int) {
        timelineTrackContainer.removeAllViews()
        val block = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(560, 110)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.parseColor("#00E5FF"))
            gravity = Gravity.CENTER
            text = "MAIN VIDEO TRACK • ${formatMs(durationMs)}"
            textSize = 11f
        }
        timelineTrackContainer.addView(block)
    }

    private fun loadSegmentsIntoInteractiveTimeline(segmentsJson: String) {
        interactiveClips.clear()
        val arr = JSONArray(segmentsJson)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            interactiveClips.add(
                EditClipPlan(
                    startSec = obj.getDouble("start"),
                    endSec = obj.getDouble("end"),
                    effect = obj.optString("effect", "normal"),
                    triggerSfx = obj.optBoolean("sfx", false),
                    reason = obj.optString("reason", "Cut ${i + 1}")
                )
            )
        }
        selectedClipIndex = if (interactiveClips.isNotEmpty()) 0 else -1
        refreshInteractiveTimeline()
        updateInspectorBar()
    }

    private fun refreshInteractiveTimeline() {
        timelineTrackContainer.removeAllViews()
        if (interactiveClips.isEmpty()) {
            tvTimelineInfo.text = "TIMELINE • Empty (Tap '+ Add Cut Manually' or 'Auto Edit')"
            return
        }

        tvTimelineInfo.text = "TIMELINE • ${interactiveClips.size} Clips (Tap any clip to touch & edit)"

        interactiveClips.forEachIndexed { i, clip ->
            val isSelected = (i == selectedClipIndex)
            val clipCard = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(350, 115).apply {
                    marginEnd = 10
                }
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(if (isSelected) Color.parseColor("#004D61") else Color.parseColor("#14222B"))
                setPadding(14, 8, 14, 8)
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener {
                    selectedClipIndex = i
                    refreshInteractiveTimeline()
                    updateInspectorBar()
                }
            }

            val fxName = clip.effect.uppercase(Locale.US)
            val sfxBadge = if (clip.triggerSfx) " • 🔊 SFX" else ""
            val title = TextView(this).apply {
                text = String.format(Locale.US, "#%d (%.2fs-%.2fs) [%s%s]", i + 1, clip.startSec, clip.endSec, fxName, sfxBadge)
                setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#00E5FF"))
                textSize = 10f
            }

            val desc = TextView(this).apply {
                text = if (isSelected) "✎ Selected — Edit below" else clip.reason
                setTextColor(if (isSelected) Color.parseColor("#FFD54F") else Color.LTGRAY)
                textSize = 10f
                maxLines = 1
            }

            clipCard.addView(title)
            clipCard.addView(desc)
            timelineTrackContainer.addView(clipCard)
        }
    }

    private fun updateInspectorBar() {
        if (selectedClipIndex !in interactiveClips.indices) {
            clipInspectorBar.visibility = View.GONE
            return
        }
        val clip = interactiveClips[selectedClipIndex]
        clipInspectorBar.visibility = View.VISIBLE
        tvSelectedClipLabel.text = "Clip #${selectedClipIndex + 1}:"
        btnChangeClipFx.text = "✨ FX: ${clip.effect.uppercase(Locale.US)}"
        btnToggleClipSfx.text = if (clip.triggerSfx) "🔊 SFX: ON" else "🔇 SFX: OFF"
    }

    private fun startAutoEditing(useManualPlan: Boolean) {
        val uri = rawMainVideoUri
        if (uri == null) {
            Toast.makeText(this, "Select your Main Video first (+)", Toast.LENGTH_SHORT).show()
            return
        }

        val prefs = getSharedPreferences("m_editor_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "") ?: ""
        if (!useManualPlan && apiKey.isEmpty()) {
            Toast.makeText(this, "Tap 'API Key' at top right first", Toast.LENGTH_LONG).show()
            showApiKeyDialog()
            return
        }

        val prompt = etPrompt.text.toString().trim().ifEmpty {
            "Make a high-energy Phonk beat-sync edit with fast millisecond cuts, zoom-in, camera shake, flash effects, and smart SFX triggers."
        }

        processingOverlay.visibility = View.VISIBLE
        tvStatusOverlay.text = if (useManualPlan) {
            "Rendering Your Touch Edits..."
        } else {
            "AI Syncing Phonk Beats, FX & SFX...\nYou will get a notification when ready!"
        }

        val serviceIntent = Intent(this, AutoEditService::class.java).apply {
            putExtra("VIDEO_URI", uri.toString())
            putExtra("MUSIC_URI", selectedMusicUri?.toString())
            putExtra("SFX_URI", selectedSfxUri?.toString())
            putStringArrayListExtra("REF_URIS", referenceVideoUris)
            putExtra("PROMPT", prompt)
            putExtra("API_KEY", apiKey)
            if (useManualPlan) {
                putExtra("MANUAL_PLAN_JSON", serializeCurrentClips())
            }
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun serializeCurrentClips(): String {
        val arr = JSONArray()
        for (c in interactiveClips) {
            arr.put(JSONObject().apply {
                put("start", c.startSec)
                put("end", c.endSec)
                put("effect", c.effect)
                put("sfx", c.triggerSfx)
                put("reason", c.reason)
            })
        }
        return arr.toString()
    }

    private fun showApiKeyDialog() {
        val prefs = getSharedPreferences("m_editor_prefs", Context.MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = "Paste Gemini API Key (AIza...)"
            setText(prefs.getString("gemini_api_key", ""))
            setPadding(40, 30, 40, 30)
        }

        AlertDialog.Builder(this)
            .setTitle("Gemini API Key")
            .setMessage("Paste your free Google AI Studio key.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString("gemini_api_key", input.text.toString().trim()).apply()
                Toast.makeText(this, "API Key Saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startTimeUpdater() {
        timerHandler.removeCallbacksAndMessages(null)
        timerHandler.post(object : Runnable {
            override fun run() {
                if (currentPreviewUri != null && videoView.isPlaying) {
                    tvTimeDisplay.text = "${formatMs(videoView.currentPosition)} / ${formatMs(videoView.duration)}"
                    timerHandler.postDelayed(this, 500)
                }
            }
        })
    }

    private fun formatMs(ms: Int): String {
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format(Locale.US, "%02d:%02d", min, sec)
    }

    private fun requestAppPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
            perms.add(Manifest.permission.READ_MEDIA_AUDIO)
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 200)
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction("com.prince.mstudiopro.EDIT_COMPLETE")
            addAction("com.prince.mstudiopro.EDIT_ERROR")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(editReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(editReceiver, filter)
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(editReceiver)
        timerHandler.removeCallbacksAndMessages(null)
    }
}
