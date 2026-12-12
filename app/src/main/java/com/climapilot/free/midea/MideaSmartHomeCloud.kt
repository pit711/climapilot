package com.climapilot.free.midea

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * EN: The SmartHome cloud said no. The codes users actually hit get their own meaning, so the app can
 *     tell "wrong password" apart from "this unit isn't in your account".
 * DE: Die SmartHome-Cloud hat abgelehnt. Die Codes, auf die Nutzer tatsächlich stoßen, bekommen eine
 *     eigene Bedeutung, damit die App „falsches Passwort" von „Anlage nicht in deinem Konto" trennen kann.
 */
class MideaCloudAccountError(val code: Int, msg: String) : Exception("SmartHome $code: $msg") {
    /** EN: 3101/3102/3106 = account unknown or password wrong. DE: Konto unbekannt oder Passwort falsch. */
    val isWrongLogin: Boolean get() = code in setOf(3101, 3102, 3106)

    /** EN: 3201 = signed in, but the unit is not bound to this account. DE: Angemeldet, aber die Anlage gehört nicht zu diesem Konto. */
    val isNotInAccount: Boolean get() = code == 3201
}

/**
 * EN: Midea SmartHome cloud (the backend of the MSmartHome app), signed in with the USER'S OWN account.
 *     Port of msmart-ng `SmartHomeCloud` (cloud.py 2026.9.0) plus the `applianceCodes` field from
 *     msmart PR #288; same as the iOS app's MideaSmartHomeCloud.swift.
 *
 *     Why: since late August 2026 the NetHome Plus `getToken` answers every request with
 *     `9999 system error` (msmart issue #290), so the bundled demo accounts no longer hand out
 *     tokens. The SmartHome cloud still does, but only for units bound to the signed-in account; the
 *     shared demo account gets `3201 You have no permissions`. The password is used for this one
 *     request and never stored.
 *
 * DE: Midea-SmartHome-Cloud (das Backend der MSmartHome-App), angemeldet mit dem EIGENEN Konto des
 *     Nutzers. Portierung von msmart-ng `SmartHomeCloud` plus `applianceCodes` aus msmart PR #288.
 *     Grund: Seit Ende August 2026 beantwortet NetHome Plus jedes `getToken` mit `9999 system error`.
 *     Die SmartHome-Cloud liefert Tokens nur für Anlagen im angemeldeten Konto. Das Passwort wird nur
 *     für diese eine Anfrage benutzt und nie gespeichert.
 */
class MideaSmartHomeCloud(account: String, private val password: String) {
    private val account = account.trim()
    private val deviceId = randomHex(8)
    private var loginId: String? = null
    private var accessToken = ""

    /**
     * EN: Fetch token + key (hex) for a device's udpid. [applianceId] is the unit's numeric id; the
     *     cloud refuses getToken without it (`3004 value is illegal`).
     *     Throws [MideaCloudAccountError] on a cloud refusal, IOException when Midea is unreachable.
     * DE: Token + Schlüssel (Hex) für die udpid eines Geräts holen. Ohne [applianceId] lehnt die Cloud
     *     mit `3004 value is illegal` ab.
     */
    suspend fun getToken(udpidHex: String, applianceId: Long): Pair<String, String> = withContext(Dispatchers.IO) {
        login()
        val data = apiRequest(
            "/v1/iot/secure/getToken",
            requestBody(mapOf("udpid" to udpidHex, "applianceCodes" to applianceId.toString())),
        )
        val list = data.optJSONArray("tokenlist") ?: throw MideaCloudError("no tokenlist")
        for (i in 0 until list.length()) {
            val t = list.getJSONObject(i)
            if (t.optString("udpId").equals(udpidHex, ignoreCase = true)) {
                return@withContext t.getString("token") to t.getString("key")
            }
        }
        throw MideaCloudError("no token/key for udpid")
    }

    private fun login() {
        if (accessToken.isNotEmpty()) return
        val lid = loginId ?: apiRequest("/v1/user/login/id/get", requestBody(mapOf("loginAccount" to account)))
            .getString("loginId").also { loginId = it }
        val body = JSONObject()
            .put("data", JSONObject().put("platform", FORMAT).put("deviceId", deviceId))
            .put(
                "iotData", JSONObject()
                    .put("appId", APP_ID).put("src", APP_ID).put("clientType", CLIENT_TYPE)
                    .put("loginAccount", account)
                    .put("iampwd", encryptIamPassword(lid, password))
                    .put("password", encryptPassword(lid, password))
                    .put("pushToken", randomHex(90))
                    .put("stamp", timestamp()).put("reqId", randomHex(16)),
            )
        val at = apiRequest("/mj/user/login", body).optJSONObject("mdata")?.optString("accessToken").orEmpty()
        if (at.isEmpty()) throw MideaCloudError("no accessToken")
        accessToken = at
    }

    private fun requestBody(extra: Map<String, String>): JSONObject {
        val b = JSONObject()
            .put("appId", APP_ID).put("src", APP_ID).put("format", FORMAT).put("clientType", CLIENT_TYPE)
            .put("language", "en_US").put("deviceId", deviceId).put("stamp", timestamp()).put("reqId", randomHex(16))
        extra.forEach { (k, v) -> b.put(k, v) }
        return b
    }

    private fun apiRequest(endpoint: String, body: JSONObject): JSONObject {
        val contents = body.toString()
        val random = randomHex(16)
        val conn = (URL("$BASE_URL/mas/v5/app/proxy?alias=$endpoint").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("secretVersion", "1")
            setRequestProperty("sign", sign(contents, random))
            setRequestProperty("random", random)
            setRequestProperty("accessToken", accessToken)
            connectTimeout = 10000
            readTimeout = 10000
            doOutput = true
        }
        conn.outputStream.use { it.write(contents.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) throw MideaCloudError("HTTP $code: $text")
        val json = JSONObject(text)
        // EN: `code` arrives as "0" or 0 depending on the endpoint. DE: `code` kommt je nach Endpunkt als "0" oder 0.
        val apiCode = json.optString("code", "-1").toIntOrNull() ?: -1
        if (apiCode != 0) throw MideaCloudAccountError(apiCode, json.optString("msg"))
        return json.optJSONObject("data") ?: JSONObject()
    }

    companion object {
        private const val BASE_URL = "https://mp-prod.appsmb.com"
        private const val APP_ID = "1010"
        private const val CLIENT_TYPE = 1   // EN: Android / DE: Android
        private const val FORMAT = 2        // EN: JSON / DE: JSON
        // EN: Constants of the MSmartHome app, from msmart-ng cloud.py SmartHomeCloud._Security (non-China server).
        // DE: Konstanten der MSmartHome-App, aus msmart-ng cloud.py SmartHomeCloud._Security (Nicht-China-Server).
        private const val HMAC_KEY = "PROD_VnoClJI9aikS8dyy"
        private const val IOT_KEY = "meicloud"
        private const val LOGIN_KEY = "ac21b9f9cbfe4ca5a88562ef25e2b768"

        /** EN: HMAC-SHA256(iotKey + body + random). DE: HMAC-SHA256(iotKey + Body + random). */
        internal fun sign(contents: String, random: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(HMAC_KEY.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
            return hex(mac.doFinal((IOT_KEY + contents + random).toByteArray(Charsets.UTF_8)))
        }

        internal fun encryptPassword(loginId: String, pw: String): String {
            val m1 = hex(digest("SHA-256", pw))
            return hex(digest("SHA-256", loginId + m1 + LOGIN_KEY))
        }

        internal fun encryptIamPassword(loginId: String, pw: String): String {
            val m2 = hex(digest("MD5", hex(digest("MD5", pw))))
            return hex(digest("SHA-256", loginId + m2 + LOGIN_KEY))
        }

        private fun digest(alg: String, s: String) = MessageDigest.getInstance(alg).digest(s.toByteArray(Charsets.UTF_8))

        private fun timestamp(): String =
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

        private fun randomHex(bytes: Int): String = hex(ByteArray(bytes).also { SecureRandom().nextBytes(it) })

        private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    }
}
