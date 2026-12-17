package com.localdownloader.app

import android.content.Context
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SignedPhoneSession(
    val fullPhone: String,
    val countryCode: String,
    val countryName: String,
    val dialCode: String,
    val nationalNumber: String,
    val flag: String,
    val timestampMs: Long
)

object PhoneSignupStore {
    const val ADMIN_SECRET_PIN = "152643"
    private const val PREFS_NAME = "phone_signup_prefs"
    private const val KEY_ACTIVE_USER = "active_user_json"
    private const val KEY_ADMIN_LIST = "admin_signup_records_json"

    fun isAdminPhone(rawOrFull: String?): Boolean {
        if (rawOrFull.isNullOrBlank()) return false
        val digits = rawOrFull.replace(Regex("[^0-9]"), "")
        return digits == "01332756124" ||
            digits == "1332756124" ||
            digits == "8801332756124" ||
            digits == "88001332756124"
    }

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun getSignedUser(context: Context): SignedPhoneSession? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_USER, null) ?: return null
        return parseRecord(raw)
    }

    fun signOut(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ACTIVE_USER)
            .apply()
    }

    fun getLocalAdminRecords(context: Context): List<SignedPhoneSession> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ADMIN_LIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<SignedPhoneSession>()
            for (i in 0 until arr.length()) {
                parseRecord(arr.getJSONObject(i).toString())?.let { list.add(it) }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun registerPhone(
        context: Context,
        country: CountryOption,
        rawNumber: String
    ): SignedPhoneSession {
        val cleanNational = rawNumber.replace(Regex("[^0-9]"), "").take(16)
        if (cleanNational.length < 4) {
            throw IllegalArgumentException("Enter at least 4 digits.")
        }
        val cleanDialDigits = country.dialCode.replace(Regex("[^0-9-]"), "").take(7).ifBlank { "1" }
        val cleanDial = "+$cleanDialDigits"
        val fullDigits = (cleanDialDigits.replace("-", "") + cleanNational).take(20)
        val fullPhone = "+$fullDigits"
        val now = System.currentTimeMillis()

        val session = SignedPhoneSession(
            fullPhone = fullPhone,
            countryCode = country.code.uppercase().take(3),
            countryName = country.name.take(80),
            dialCode = cleanDial,
            nationalNumber = cleanNational,
            flag = country.flag,
            timestampMs = now
        )

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_ACTIVE_USER, toJson(session).toString()).apply()

        // Append locally for immediate admin list visibility
        val existing = getLocalAdminRecords(context).filter { it.fullPhone != fullPhone }.toMutableList()
        existing.add(0, session)
        val arr = JSONArray()
        for (item in existing.take(200)) {
            arr.put(toJson(item))
        }
        prefs.edit().putString(KEY_ADMIN_LIST, arr.toString()).apply()

        // Sync to Firebase Firestore database (fire-and-forget on background thread)
        pushToFirestore(context.applicationContext, session)
        return session
    }

    private fun pushToFirestore(context: Context, session: SignedPhoneSession) {
        Thread {
            try {
                val projectId = context.getString(R.string.firebase_project_id)
                val dbId = context.getString(R.string.firebase_database_id)
                val apiKey = context.getString(R.string.firebase_web_api_key)
                if (projectId.isBlank() || dbId.isBlank() || apiKey.isBlank()) return@Thread

                val docId = "signup_${System.currentTimeMillis()}_${(1000..9999).random()}"
                val docName = "projects/$projectId/databases/$dbId/documents/phoneSignups/$docId"
                val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(80).ifBlank { "Android" }

                val fields = JSONObject().apply {
                    put("fullPhone", JSONObject().put("stringValue", session.fullPhone))
                    put("countryCode", JSONObject().put("stringValue", session.countryCode))
                    put("countryName", JSONObject().put("stringValue", session.countryName))
                    put("dialCode", JSONObject().put("stringValue", session.dialCode))
                    put("nationalNumber", JSONObject().put("stringValue", session.nationalNumber))
                    put("platform", JSONObject().put("stringValue", "android"))
                    put("deviceLabel", JSONObject().put("stringValue", deviceLabel))
                }

                val writeObj = JSONObject().apply {
                    put("update", JSONObject().apply {
                        put("name", docName)
                        put("fields", fields)
                    })
                    put("currentDocument", JSONObject().put("exists", false))
                    put("updateTransforms", JSONArray().apply {
                        put(JSONObject().apply {
                            put("fieldPath", "createdAt")
                            put("setToServerValue", "REQUEST_TIME")
                        })
                    })
                }

                val bodyJson = JSONObject().put("writes", JSONArray().put(writeObj))
                val reqUrl = "https://firestore.googleapis.com/v1/projects/$projectId/databases/$dbId/documents:commit?key=$apiKey"
                val request = Request.Builder()
                    .url(reqUrl)
                    .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                client.newCall(request).execute().use { _ -> }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun toJson(s: SignedPhoneSession): JSONObject = JSONObject().apply {
        put("fullPhone", s.fullPhone)
        put("countryCode", s.countryCode)
        put("countryName", s.countryName)
        put("dialCode", s.dialCode)
        put("nationalNumber", s.nationalNumber)
        put("flag", s.flag)
        put("timestampMs", s.timestampMs)
    }

    private fun parseRecord(raw: String): SignedPhoneSession? {
        return try {
            val o = JSONObject(raw)
            SignedPhoneSession(
                fullPhone = o.optString("fullPhone"),
                countryCode = o.optString("countryCode"),
                countryName = o.optString("countryName"),
                dialCode = o.optString("dialCode"),
                nationalNumber = o.optString("nationalNumber"),
                flag = o.optString("flag"),
                timestampMs = o.optLong("timestampMs", 0L)
            )
        } catch (_: Exception) {
            null
        }
    }
}
