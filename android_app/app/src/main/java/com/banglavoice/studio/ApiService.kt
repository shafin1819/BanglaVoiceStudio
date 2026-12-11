package com.banglavoice.studio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiService(rawUrl: String) {
    val base: String = normalize(rawUrl)

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(600, TimeUnit.SECONDS)
        .writeTimeout(600, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json".toMediaType()

    companion object {
        fun normalize(u: String): String {
            val t = u.trim().trimEnd('/')
            if (t.isEmpty()) return ""
            return if (t.startsWith("http://") || t.startsWith("https://")) t else "https://$t"
        }
    }

    private fun builder(path: String): Request.Builder {
        if (base.isEmpty()) throw IOException("Paste the server URL first")
        return Request.Builder().url(base + path)
    }

    private fun parseError(body: String, code: Int): String = try {
        JSONObject(body).optString("detail", "HTTP $code")
    } catch (e: Exception) {
        "HTTP $code"
    }

    private fun call(req: Request): String {
        http.newCall(req).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IOException(parseError(body, r.code))
            return body
        }
    }

    private fun JSONObject.toVoice() = VoiceProfile(
        getString("id"), getString("name"), optDouble("duration", 0.0), optInt("accuracy", 0)
    )

    fun voiceAudioUrl(id: String) = "$base/voices/$id/audio"

    suspend fun health(): String = withContext(Dispatchers.IO) {
        val o = JSONObject(call(builder("/health").build()))
        "Connected - ${o.optInt("voices")}/${o.optInt("max")} voices" + if (o.optBoolean("gpu")) " - GPU" else " - CPU only"
    }

    suspend fun voices(): List<VoiceProfile> = withContext(Dispatchers.IO) {
        val arr = JSONArray(call(builder("/voices").build()))
        List(arr.length()) { i -> arr.getJSONObject(i).toVoice() }
    }

    suspend fun addVoice(name: String, files: List<File>, denoise: Boolean): VoiceProfile = withContext(Dispatchers.IO) {
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("name", name)
            .addFormDataPart("denoise", denoise.toString())
        files.forEach { mb.addFormDataPart("files", it.name, it.asRequestBody("application/octet-stream".toMediaType())) }
        JSONObject(call(builder("/voices").post(mb.build()).build())).toVoice()
    }

    suspend fun deleteVoice(id: String) {
        withContext(Dispatchers.IO) { call(builder("/voices/$id").delete().build()) }
    }

    private suspend fun submit(path: String, body: RequestBody): String = withContext(Dispatchers.IO) {
        JSONObject(call(builder(path).post(body).build())).getString("job_id")
    }

    suspend fun waitJob(jobId: String, onProgress: (Float, String) -> Unit): JSONObject {
        var fails = 0
        while (true) {
            val j: JSONObject? = try {
                withContext(Dispatchers.IO) { JSONObject(call(builder("/jobs/$jobId").build())) }
            } catch (e: IOException) {
                fails++
                if (fails > 8) throw e
                null
            }
            if (j != null) {
                fails = 0
                onProgress(j.optDouble("progress", 0.0).toFloat(), j.optString("message"))
                when (j.optString("status")) {
                    "done" -> return j
                    "error" -> throw IOException(j.optString("error", "Server job failed"))
                }
            }
            delay(1500)
        }
    }

    private suspend fun downloadJobFile(jobId: String, out: File): File = withContext(Dispatchers.IO) {
        http.newCall(builder("/jobs/$jobId/file").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException(parseError(r.body?.string().orEmpty(), r.code))
            val body = r.body ?: throw IOException("Empty response")
            body.byteStream().use { i -> out.outputStream().use { o -> i.copyTo(o) } }
        }
        out
    }

    suspend fun tts(
        voiceId: String, text: String, speed: Float, pitch: Float,
        onProgress: (Float, String) -> Unit, out: File
    ): File {
        val b = JSONObject()
            .put("voice_id", voiceId).put("text", text)
            .put("speed", speed.toDouble()).put("pitch", pitch.toDouble())
            .put("language", "bn")
        val id = submit("/tts", b.toString().toRequestBody(jsonType))
        waitJob(id, onProgress)
        return downloadJobFile(id, out)
    }

    suspend fun analyzeVideo(video: File, onProgress: (Float, String) -> Unit): Pair<String, List<DubSegment>> {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("video", video.name, video.asRequestBody("video/mp4".toMediaType()))
            .build()
        val id = submit("/dub/analyze", body)
        val res = waitJob(id, onProgress).getJSONObject("result")
        val arr = res.getJSONArray("segments")
        val segs = List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            DubSegment(o.getDouble("start"), o.getDouble("end"), o.optString("en"), o.optString("bn"))
        }
        return res.getString("dub_id") to segs
    }

    suspend fun renderDub(
        dubId: String, segs: List<DubSegment>, voiceId: String, voiceVol: Float, bgVol: Float,
        onProgress: (Float, String) -> Unit, out: File
    ): File {
        val arr = JSONArray()
        segs.forEach {
            arr.put(JSONObject().put("start", it.start).put("end", it.end).put("en", it.en).put("bn", it.bn))
        }
        val b = JSONObject()
            .put("dub_id", dubId).put("segments", arr).put("voice_id", voiceId)
            .put("voice_volume", voiceVol.toDouble()).put("bg_volume", bgVol.toDouble())
        val id = submit("/dub/render", b.toString().toRequestBody(jsonType))
        waitJob(id, onProgress)
        return downloadJobFile(id, out)
    }
}
