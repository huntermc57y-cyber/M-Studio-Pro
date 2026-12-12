package com.prince.mstudiopro

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

data class EditClipPlan(
    var startSec: Double,
    var endSec: Double,
    var effect: String,
    var triggerSfx: Boolean,
    var reason: String
)

class AutoEditService : Service() {

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private val CHANNEL_ID = "m_studio_pro_channel"

    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val videoUriString = intent?.getStringExtra("VIDEO_URI") ?: return START_NOT_STICKY
        val musicUriString = intent.getStringExtra("MUSIC_URI")
        val sfxUriString = intent.getStringExtra("SFX_URI")
        val refUriStrings = intent.getStringArrayListExtra("REF_URIS") ?: arrayListOf()
        val prompt = intent.getStringExtra("PROMPT") ?: "Make an extreme Phonk beat-sync edit."
        val apiKey = intent.getStringExtra("API_KEY") ?: ""
        val manualPlanJson = intent.getStringExtra("MANUAL_PLAN_JSON")

        startForeground(101, buildProgressNotification("Starting M Studio Pro..."))

        serviceScope.launch {
            val workspaceDir = File(cacheDir, "work_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                updateProgress("Loading Main Video & Audio Tracks...")
                val mainVideoFile = copyUriToFile(Uri.parse(videoUriString), workspaceDir, "main.mp4")

                val musicFile = if (!musicUriString.isNullOrEmpty()) {
                    copyUriToFile(Uri.parse(musicUriString), workspaceDir, "bgm.mp3")
                } else null

                val sfxFile = if (!sfxUriString.isNullOrEmpty()) {
                    copyUriToFile(Uri.parse(sfxUriString), workspaceDir, "sfx.mp3")
                } else null

                val clipPlans: List<EditClipPlan> = if (!manualPlanJson.isNullOrEmpty()) {
                    updateProgress("Applying Your Touch Edits Offline...")
                    parsePlansFromJson(manualPlanJson)
                } else {
                    val refFiles = mutableListOf<File>()
                    refUriStrings.forEachIndexed { idx, uriStr ->
                        refFiles.add(copyUriToFile(Uri.parse(uriStr), workspaceDir, "ref_$idx.mp4"))
                    }

                    updateProgress("Uploading media to Gemini AI...")
                    val mainGeminiUri = uploadMediaToGemini(mainVideoFile, "video/mp4", "main_video", apiKey)
                    val musicGeminiUri = if (musicFile != null) {
                        updateProgress("Analyzing Phonk BGM beats...")
                        uploadMediaToGemini(musicFile, "audio/mp3", "phonk_bgm", apiKey)
                    } else null

                    val refGeminiUris = refFiles.mapIndexed { idx, file ->
                        updateProgress("Studying Reference Style ${idx + 1}/${refFiles.size}...")
                        uploadMediaToGemini(file, "video/mp4", "ref_$idx", apiKey)
                    }

                    updateProgress("AI Planning Millisecond Cuts, FX & SFX...")
                    askGeminiForPhonkPlan(
                        mainGeminiUri,
                        musicGeminiUri,
                        refGeminiUris,
                        sfxFile != null,
                        prompt,
                        apiKey
                    )
                }

                updateProgress("Rendering FX, Shakes & Audio Mix via FFmpeg...")
                val finalOutputFile = File(workspaceDir, "final_phonk_edit.mp4")
                renderWithFFmpeg(mainVideoFile, musicFile, sfxFile, clipPlans, workspaceDir, finalOutputFile)

                val savedUri = saveVideoToGallery(finalOutputFile)

                val doneIntent = Intent("com.prince.mstudiopro.EDIT_COMPLETE").apply {
                    setPackage(packageName)
                    putExtra("OUTPUT_URI", savedUri.toString())
                    putExtra("SEGMENTS_JSON", plansToJson(clipPlans))
                }
                sendBroadcast(doneIntent)

                showCompletionNotification(savedUri)
            } catch (e: Exception) {
                val errIntent = Intent("com.prince.mstudiopro.EDIT_ERROR").apply {
                    setPackage(packageName)
                    putExtra("ERROR_MSG", e.message ?: "Rendering Error")
                }
                sendBroadcast(errIntent)
                showErrorNotification(e.message ?: "Failed to render edit")
            } finally {
                workspaceDir.deleteRecursively()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun parsePlansFromJson(jsonStr: String): List<EditClipPlan> {
        val arr = JSONArray(jsonStr)
        val list = mutableListOf<EditClipPlan>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val s = obj.getDouble("start")
            val e = obj.getDouble("end")
            val fx = obj.optString("effect", "normal")
            val sfx = obj.optBoolean("sfx", false)
            val r = obj.optString("reason", "Manual Cut ${i + 1}")
            if (e > s) list.add(EditClipPlan(s, e, fx, sfx, r))
        }
        if (list.isEmpty()) throw Exception("No clips on timeline to render")
        return list
    }

    private fun copyUriToFile(uri: Uri, dir: File, name: String): File {
        val outFile = File(dir, name)
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(outFile).use { output ->
                input.copyTo(output)
            }
        } ?: throw Exception("Failed to read file: $name")
        return outFile
    }

    private fun uploadMediaToGemini(file: File, mimeType: String, label: String, apiKey: String): String {
        val size = file.length()
        val startReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/upload/v1beta/files?key=$apiKey")
            .addHeader("X-Goog-Upload-Protocol", "resumable")
            .addHeader("X-Goog-Upload-Command", "start")
            .addHeader("X-Goog-Upload-Header-Content-Length", size.toString())
            .addHeader("X-Goog-Upload-Header-Content-Type", mimeType)
            .post("{\"file\":{\"display_name\":\"$label\"}}".toRequestBody("application/json".toMediaType()))
            .build()

        val uploadUrl = client.newCall(startReq).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("Upload Init Failed (${resp.code})")
            resp.header("X-Goog-Upload-URL") ?: throw Exception("Missing Upload URL")
        }

        val uploadReq = Request.Builder()
            .url(uploadUrl)
            .addHeader("Content-Length", size.toString())
            .addHeader("X-Goog-Upload-Offset", "0")
            .addHeader("X-Goog-Upload-Command", "upload, finalize")
            .post(file.asRequestBody(mimeType.toMediaType()))
            .build()

        val fileUri = client.newCall(uploadReq).execute().use { resp ->
            val bodyStr = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw Exception("Upload Failed (${resp.code})")
            JSONObject(bodyStr).getJSONObject("file").getString("uri")
        }

        val fileName = fileUri.substringAfter("/v1beta/")
        var isActive = false
        for (attempt in 1..25) {
            val checkReq = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/$fileName?key=$apiKey")
                .get()
                .build()
            client.newCall(checkReq).execute().use { resp ->
                val state = JSONObject(resp.body?.string() ?: "{}").optString("state", "")
                if (state == "ACTIVE") isActive = true
                if (state == "FAILED") throw Exception("AI could not process $label")
            }
            if (isActive) break
            Thread.sleep(2000)
        }
        if (!isActive) throw Exception("Processing timed out for $label")
        return fileUri
    }

    private fun askGeminiForPhonkPlan(
        mainVideoUri: String,
        musicUri: String?,
        refUris: List<String>,
        hasSfx: Boolean,
        userPrompt: String,
        apiKey: String
    ): List<EditClipPlan> {
        val parts = JSONArray()

        parts.put(JSONObject().put("text", "MAIN RAW VIDEO TO EDIT:"))
        parts.put(JSONObject().put("file_data", JSONObject().apply {
            put("mime_type", "video/mp4")
            put("file_uri", mainVideoUri)
        }))

        if (musicUri != null) {
            parts.put(JSONObject().put("text", "BACKGROUND PHONK / BGM TRACK (Listen carefully to beat drops, bass kicks, and tempo):"))
            parts.put(JSONObject().put("file_data", JSONObject().apply {
                put("mime_type", "audio/mp3")
                put("file_uri", musicUri)
            }))
        }

        refUris.forEachIndexed { idx, rUri ->
            parts.put(JSONObject().put("text", "OPTIONAL REFERENCE VIDEO ${idx + 1} (Copy its fast cut rhythm, camera energy, and hook style):"))
            parts.put(JSONObject().put("file_data", JSONObject().apply {
                put("mime_type", "video/mp4")
                put("file_uri", rUri)
            }))
        }

        val sfxRule = if (hasSfx) {
            "- Set \"sfx\": true on key dramatic moments (like eye close-ups, Sharingan activation, heavy beat drops, or character reveals) even if user didn't explicitly specify exact timestamps."
        } else {
            "- Set \"sfx\": false."
        }

        val systemInstruction = """
            You are an elite Phonk & Anime AMV editor (like top TikTok/Shorts CapCut editors).
            User Request: "$userPrompt"
            
            Create an aggressive, beat-synced edit plan from the MAIN RAW VIDEO.
            - For Phonk beat drops or intense action, use ultra-fast millisecond cuts (e.g., 0.18s, 0.25s, 0.35s, 0.50s) rapid-firing 8 to 15 clips in a couple of seconds!
            - Choose the best visual camera effect for each cut from ONLY these exact keywords:
              "zoom_in" (punchy zoom), "shake" (hard camera shake on bass), "flash" (white impact flash), "zoom_shake" (both zoom and shake), "dark_phonk" (high-contrast moody phonk grade), "normal".
            $sfxRule
            
            Return ONLY a valid JSON array. Format:
            [{"start": 1.20, "end": 1.45, "effect": "zoom_shake", "sfx": true, "reason": "Beat drop Sharingan eye flash"}]
            Rules:
            - Timestamps MUST be within MAIN RAW VIDEO duration (use 2 decimal places for millisecond accuracy).
            - Ensure end > start (minimum 0.15s duration).
            - Output ONLY raw JSON array, no markdown backticks.
        """.trimIndent()

        parts.put(JSONObject().put("text", systemInstruction))

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply { put("parts", parts) }))
        }

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val responseText = client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw Exception("Gemini AI Error (${resp.code})")
            JSONObject(raw).getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
        }

        val cleanJson = responseText.replace("```json", "").replace("```", "").trim()
        val arr = JSONArray(cleanJson)
        val plans = mutableListOf<EditClipPlan>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val s = obj.getDouble("start")
            val e = obj.getDouble("end")
            val fx = obj.optString("effect", "normal")
            val sfx = obj.optBoolean("sfx", false)
            val r = obj.optString("reason", "Beat Cut ${i + 1}")
            if (e - s >= 0.12) {
                plans.add(EditClipPlan(s, e, fx, sfx, r))
            }
        }
        if (plans.isEmpty()) throw Exception("AI returned no valid beat cuts")
        return plans
    }

    private fun renderWithFFmpeg(
        mainVideo: File,
        musicFile: File?,
        sfxFile: File?,
        plans: List<EditClipPlan>,
        workDir: File,
        outputFile: File
    ) {
        val processedClips = mutableListOf<File>()
        val sfxTriggerTimesMs = mutableListOf<Long>()
        var accumulatedTimelineMs = 0L

        plans.forEachIndexed { index, plan ->
            val duration = plan.endSec - plan.startSec
            if (plan.triggerSfx) {
                sfxTriggerTimesMs.add(accumulatedTimelineMs)
            }
            accumulatedTimelineMs += (duration * 1000).toLong()

            val clipOut = File(workDir, "clip_$index.mp4")
            val vfFilter = buildVideoFilter(plan.effect)

            val cmd = String.format(
                Locale.US,
                "-y -ss %.3f -t %.3f -i \"%s\" -vf \"%s,scale=1280:720:force_original_aspect_ratio=decrease,pad=1280:720:(ow-iw)/2:(oh-ih)/2,fps=30\" -c:v libx264 -preset ultrafast -crf 22 -an \"%s\"",
                plan.startSec,
                duration,
                mainVideo.absolutePath,
                vfFilter,
                clipOut.absolutePath
            )

            val session = FFmpegKit.execute(cmd)
            if (ReturnCode.isSuccess(session.returnCode) && clipOut.exists()) {
                processedClips.add(clipOut)
            }
        }

        if (processedClips.isEmpty()) throw Exception("Failed to render video clips")

        val concatListFile = File(workDir, "concat.txt")
        concatListFile.writeText(processedClips.joinToString("\n") { "file '${it.absolutePath}'" })

        val mergedSilentVideo = File(workDir, "merged_silent.mp4")
        val concatCmd = "-y -f concat -safe 0 -i \"${concatListFile.absolutePath}\" -c copy \"${mergedSilentVideo.absolutePath}\""
        FFmpegKit.execute(concatCmd)

        if (musicFile != null && sfxFile != null && sfxTriggerTimesMs.isNotEmpty()) {
            val inputs = StringBuilder("-y -i \"${mergedSilentVideo.absolutePath}\" -i \"${musicFile.absolutePath}\" ")
            val filterComplex = StringBuilder("[1:a]volume=0.85[bgm];")
            val mixLabels = StringBuilder("[bgm]")

            val activeTriggers = sfxTriggerTimesMs.take(8)
            activeTriggers.forEachIndexed { idx, delayMs ->
                inputs.append("-i \"${sfxFile.absolutePath}\" ")
                val inputIdx = idx + 2
                filterComplex.append("[$inputIdx:a]adelay=${delayMs}|${delayMs},volume=1.35[sfx$idx];")
                mixLabels.append("[sfx$idx]")
            }

            val totalInputs = activeTriggers.size + 1
            filterComplex.append("${mixLabels}amix=inputs=$totalInputs:duration=first:dropout_transition=0[aout]")

            val mixCmd = "$inputs -filter_complex \"$filterComplex\" -map 0:v -map \"[aout]\" -c:v copy -c:a aac -shortest \"${outputFile.absolutePath}\""
            FFmpegKit.execute(mixCmd)
        } else if (musicFile != null) {
            val bgmCmd = "-y -i \"${mergedSilentVideo.absolutePath}\" -i \"${musicFile.absolutePath}\" -map 0:v -map 1:a -c:v copy -c:a aac -shortest \"${outputFile.absolutePath}\""
            FFmpegKit.execute(bgmCmd)
        } else if (sfxFile != null && sfxTriggerTimesMs.isNotEmpty()) {
            val inputs = StringBuilder("-y -i \"${mergedSilentVideo.absolutePath}\" ")
            val filterComplex = StringBuilder()
            val mixLabels = StringBuilder()

            val activeTriggers = sfxTriggerTimesMs.take(8)
            activeTriggers.forEachIndexed { idx, delayMs ->
                inputs.append("-i \"${sfxFile.absolutePath}\" ")
                val inputIdx = idx + 1
                filterComplex.append("[$inputIdx:a]adelay=${delayMs}|${delayMs},volume=1.3[sfx$idx];")
                mixLabels.append("[sfx$idx]")
            }
            filterComplex.append("${mixLabels}amix=inputs=${activeTriggers.size}:duration=longest[aout]")
            val sfxOnlyCmd = "$inputs -filter_complex \"$filterComplex\" -map 0:v -map \"[aout]\" -c:v copy -c:a aac -shortest \"${outputFile.absolutePath}\""
            FFmpegKit.execute(sfxOnlyCmd)
        } else {
            mergedSilentVideo.copyTo(outputFile, overwrite = true)
        }
    }

    private fun buildVideoFilter(effect: String): String {
        return when (effect) {
            "zoom_in" -> "zoompan=z='min(zoom+0.015,1.35)':d=1:x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)':s=1280x720"
            "shake" -> "crop=iw*0.90:ih*0.90:(iw*0.05)+sin(n*1.8)*(iw*0.04):(ih*0.05)+cos(n*2.2)*(ih*0.04)"
            "flash" -> "eq=brightness='if(lt(n,4),0.55,0.0)':contrast=1.25"
            "zoom_shake" -> "crop=iw*0.86:ih*0.86:(iw*0.07)+sin(n*2.0)*(iw*0.05):(ih*0.07)+cos(n*2.4)*(ih*0.05),eq=contrast=1.2"
            "dark_phonk" -> "eq=contrast=1.35:saturation=0.75:brightness=-0.05"
            else -> "null"
        }
    }

    private fun saveVideoToGallery(file: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "M_Studio_Pro_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/M-Studio-Pro")
            }
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw Exception("Failed to save to gallery")

        contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        }
        return uri
    }

    private fun plansToJson(plans: List<EditClipPlan>): String {
        val arr = JSONArray()
        for (p in plans) {
            arr.put(JSONObject().apply {
                put("start", p.startSec)
                put("end", p.endSec)
                put("effect", p.effect)
                put("sfx", p.triggerSfx)
                put("reason", p.reason)
            })
        }
        return arr.toString()
    }

        private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "M Studio Pro Editor",
                NotificationManager.IMPORTANCE_HIGH
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildProgressNotification(text: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("M • AI Studio Pro")
            .setContentText(text)
            .setOngoing(true)
            .build()

    private fun updateProgress(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(101, buildProgressNotification(text))
    }

    private fun showCompletionNotification(outputUri: Uri) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("OPEN_RESULT_URI", outputUri.toString())
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Video Ready!")
            .setContentText("Tap to preview or touch timeline clips to tweak FX.")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(102, notification)
    }

    private fun showErrorNotification(msg: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Edit Failed")
            .setContentText(msg)
            .setAutoCancel(true)
            .build()

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(103, notification)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceJob.cancel()
    }
}

