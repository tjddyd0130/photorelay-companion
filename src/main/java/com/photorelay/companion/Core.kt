package com.photorelay.companion

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 구글포토 dedup_key = base64url(SHA-1(파일)), 패딩 없음. S7 PhotoRelay와 같은 규칙. */
object DedupKey {
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun of(input: InputStream): String {
        val d = MessageDigest.getInstance("SHA-1")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            d.update(buf, 0, n)
        }
        return encoder.encodeToString(d.digest())
    }
}

class CompanionPrefs(context: Context) {
    private val p = context.getSharedPreferences("companion", Context.MODE_PRIVATE)

    var host: String get() = p.getString("host", "")!!; set(v) = p.edit().putString("host", v).apply()
    var port: Int get() = p.getInt("port", 47321); set(v) = p.edit().putInt("port", v).apply()
    var token: String get() = p.getString("token", "")!!; set(v) = p.edit().putString("token", v).apply()
    /** 짝짓기 때 S7이 준 응답 서명 비밀값. 요청에는 절대 싣지 않으므로 가짜 서버는 알 수 없다 (없으면 예전 짝짓기) */
    var secret: String get() = p.getString("secret", "")!!; set(v) = p.edit().putString("secret", v).apply()
    var serverName: String get() = p.getString("serverName", "")!!; set(v) = p.edit().putString("serverName", v).apply()
    val paired: Boolean get() = token.isNotBlank()
    /** S7이 지금까지 쓴 주소들 (집·회사처럼 Wi-Fi가 바뀌면 주소도 바뀐다) */
    var knownHosts: Set<String> get() = p.getStringSet("knownHosts", emptySet())!!.toSet(); set(v) = p.edit().putStringSet("knownHosts", v).apply()

    /** 최근 N일 사진은 메인폰에 남긴다 */
    var keepDays: Int get() = p.getInt("keepDays", 3); set(v) = p.edit().putInt("keepDays", v).apply()
    /** 꺼져 있으면 지울 대상만 계산 (첫 실행은 미리보기) */
    var realDelete: Boolean get() = p.getBoolean("realDelete", false); set(v) = p.edit().putBoolean("realDelete", v).apply()
    var autoEnabled: Boolean get() = p.getBoolean("autoEnabled", true); set(v) = p.edit().putBoolean("autoEnabled", v).apply()

    /** 모바일 데이터에서도 자동 정리 (집 밖에서 S7에 닿으려면 Tailscale 같은 VPN이 켜져 있어야 한다) */
    var useMobile: Boolean get() = p.getBoolean("useMobile", false); set(v) = p.edit().putBoolean("useMobile", v).apply()

    /** OneDrive 없이 S7로 직접 보내기 */
    var directSend: Boolean get() = p.getBoolean("directSend", false); set(v) = p.edit().putBoolean("directSend", v).apply()
    /** 시험으로 보낸 사진이 구글포토에 올라간 것을 확인했는지 (확인되면 전체 전송) */
    var sendVerified: Boolean get() = p.getBoolean("sendVerified", false); set(v) = p.edit().putBoolean("sendVerified", v).apply()
    var trialKeys: Set<String> get() = p.getStringSet("trialKeys", emptySet())!!.toSet(); set(v) = p.edit().putStringSet("trialKeys", v).apply()

    /** 정리할 앨범 (MediaStore RELATIVE_PATH, 예: "DCIM/Camera/"). 비어 있으면 아무것도 지우지 않는다. */
    var albums: Set<String> get() = p.getStringSet("albums", emptySet())!!.toSet(); set(v) = p.edit().putStringSet("albums", v).apply()
    /** OneDrive를 거쳐 S7이 직접 받은 사진만 지운다 (다른 경로로 구글포토에 있는 사진은 건드리지 않음) */
    var onlyRelayed: Boolean get() = p.getBoolean("onlyRelayed", true); set(v) = p.edit().putBoolean("onlyRelayed", v).apply()

    var lastResult: String get() = p.getString("lastResult", "")!!; set(v) = p.edit().putString("lastResult", v).apply()
    var lastRunMs: Long get() = p.getLong("lastRunMs", 0); set(v) = p.edit().putLong("lastRunMs", v).apply()
    var totalDeleted: Long get() = p.getLong("totalDeleted", 0); set(v) = p.edit().putLong("totalDeleted", v).apply()
    /** S7 하트비트를 읽을 ntfy 주소 (짝지은 S7이 서명된 응답으로 알려 줌) */
    var heartbeatUrl: String get() = p.getString("heartbeatUrl", "")!!; set(v) = p.edit().putString("heartbeatUrl", v).apply()
    var lastHeartbeatMs: Long get() = p.getLong("lastHeartbeatMs", 0); set(v) = p.edit().putLong("lastHeartbeatMs", v).apply()
    var s7Down: Boolean get() = p.getBoolean("s7Down", false); set(v) = p.edit().putBoolean("s7Down", v).apply()
    var s7AlertedAt: Long get() = p.getLong("s7AlertedAt", 0); set(v) = p.edit().putLong("s7AlertedAt", v).apply()

    /** 마지막 실행의 종류: ok, away(집 밖), noreply(집 Wi-Fi인데 S7 무응답), auth(연결 끊김), badsig, perm, error */
    var lastKind: String get() = p.getString("lastKind", "")!!; set(v) = p.edit().putString("lastKind", v).apply()
    /** 마지막으로 성공한 결과 (집 밖에서 건너뛴 실행이 덮어쓰지 않게 따로 둔다) */
    var lastGood: String get() = p.getString("lastGood", "")!!; set(v) = p.edit().putString("lastGood", v).apply()
    var lastGoodMs: Long get() = p.getLong("lastGoodMs", 0); set(v) = p.edit().putLong("lastGoodMs", v).apply()
    /** 마지막 미리보기에서 지울 수 있던 양 (실제 삭제를 켤 때 보여 준다) */
    var previewCount: Int get() = p.getInt("previewCount", -1); set(v) = p.edit().putInt("previewCount", v).apply()
    var previewBytes: Long get() = p.getLong("previewBytes", 0); set(v) = p.edit().putLong("previewBytes", v).apply()
    var updateCheckedMs: Long get() = p.getLong("updateCheckedMs", 0); set(v) = p.edit().putLong("updateCheckedMs", v).apply()
    /** 업데이트를 기다리는 새 버전 이름 (없으면 빈 값) */
    var updatePending: String get() = p.getString("updatePending", "")!!; set(v) = p.edit().putString("updatePending", v).apply()

    /** 마지막 업데이트 확인 결과 */
    var updateStatus: String get() = p.getString("updateStatus", "")!!; set(v) = p.edit().putString("updateStatus", v).apply()
    var totalFreed: Long get() = p.getLong("totalFreed", 0); set(v) = p.edit().putLong("totalFreed", v).apply()

    /** 연결 해제: 다음에 다른 S7과 연결돼도 바로 지우지 않도록 실제 삭제도 끈다 */
    fun unpair() = p.edit().remove("token").remove("secret").remove("serverName").putBoolean("realDelete", false).apply()
}

/** 응답 서명: S7이 HMAC-SHA256(secret, 응답 본문)을 X-Signature 헤더로 보내고, 메인폰이 같은 값을 계산해 비교한다 */
object Sig {
    fun hmacHex(secret: String, body: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** 길이와 내용이 모두 같아야 (타이밍 차이로 새지 않게 상수 시간 비교) */
    fun matches(expected: String, actual: String?): Boolean {
        if (actual == null || actual.length != expected.length) return false
        var diff = 0
        for (i in expected.indices) diff = diff or (expected[i].code xor actual[i].code)
        return diff == 0
    }
}

/** 지금 이 폰이 어디에 연결돼 있는지. SSID를 읽으려면 위치 권한이 필요하므로, S7 주소와 같은 대역인지로 집 Wi-Fi를 판단한다 */
object Net {
    enum class Place { HOME_WIFI, OTHER_WIFI, MOBILE, OFFLINE }

    /** Wi-Fi 자체의 주소 (VPN이 켜져 있으면 activeNetwork는 VPN이라 따로 찾는다) */
    @Suppress("DEPRECATION")
    fun wifiAddress(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.firstNotNullOfOrNull { n ->
            val c = cm.getNetworkCapabilities(n)
            if (c == null || !c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) null
            else cm.getLinkProperties(n)?.linkAddresses?.map { it.address }?.filterIsInstance<java.net.Inet4Address>()?.firstOrNull()?.hostAddress
        }
    }

    fun place(ctx: Context, s7Hosts: Collection<String>): Place {
        val online = ctx.getSystemService(ConnectivityManager::class.java).activeNetwork != null
        return placeOf(wifiAddress(ctx), online, s7Hosts)
    }

    fun placeOf(wifiIp: String?, online: Boolean, s7Hosts: Collection<String>): Place = when {
        wifiIp != null && s7Hosts.any { sameSubnet(wifiIp, it) } -> Place.HOME_WIFI
        wifiIp != null -> Place.OTHER_WIFI
        online -> Place.MOBILE
        else -> Place.OFFLINE
    }

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    fun sameSubnet(a: String, b: String) = IPV4.matches(a) && IPV4.matches(b) && a.substringBeforeLast('.') == b.substringBeforeLast('.')
}

/** S7을 못 찾음. 어디에서 못 찾았는지에 따라 화면 문구가 달라진다 */
class S7NotFound(val place: Net.Place, detail: String) : java.io.IOException("S7을 찾지 못함 [$place] $detail")

/** S7 PhotoRelay 짝짓기 서버와 통신 (집 Wi-Fi 안쪽 HTTP) */
class RelayClient(private val host: String, private val port: Int, private val token: String? = null, private val secret: String = "") {
    class RelayException(val code: Int, message: String) : Exception(message)
    class BadSignature : java.io.IOException("S7 응답 서명이 맞지 않음 (가짜 서버?)")

    private val base get() = "http://$host:$port"

    /** 주소 확인용: 엉뚱한 기기가 포트만 열어 두고 답을 안 하면 금방 포기한다 */
    fun info(): JSONObject = call("GET", "/api/info", null, quick).first

    /** S7이 있을 가능성이 큰 주소용: S7의 Wi-Fi가 절전 중이면 첫 연결만 몇 초 걸린다 (2026-12-25 실측 최대 2.5초, 이후 0.02초) */
    fun infoPatient(): JSONObject = call("GET", "/api/info", null, patient).first

    data class Paired(val token: String, val name: String, val secret: String)

    fun pair(code: String, device: String): Paired {
        val (o, _) = call("POST", "/api/pair", JSONObject().put("code", code).put("device", device))
        return Paired(o.getString("token"), o.optString("name"), o.optString("secret"))
    }

    /** inCloud: 구글포토에 원본 화질로 있는 지문, relayed: S7이 OneDrive에서 받은 기록이 있는 지문 */
    /** relayedKnown: S7이 "S7이 받은 사진" 정보를 줬는지 (예전 S7 앱은 안 줌) */
    data class CheckResult(val inCloud: Set<String>, val relayed: Set<String>, val heartbeatUrl: String = "", val relayedKnown: Boolean = true)

    /** onProgress(확인한 수, 전체, 다시 시도 중이면 몇 번째인지) */
    fun check(keys: List<String>, onProgress: (Int, Int, Int?) -> Unit = { _, _, _ -> }): CheckResult {
        val inCloud = mutableSetOf<String>()
        val relayed = mutableSetOf<String>()
        var heartbeat = ""
        var relayedKnown = true
        var done = 0
        keys.chunked(BATCH).forEach { batch ->
            val (o, sig) = withRetry({ attempt -> onProgress(done, keys.size, attempt) }) {
                call("POST", "/api/check", JSONObject().put("keys", JSONArray(batch)))
            }
            // 서명 비밀값이 있으면 답이 정말 짝지은 S7에서 왔는지 확인한다 (같은 Wi-Fi의 다른 기기가 "다 지워도 됨"이라고 속이지 못하게)
            if (secret.isNotEmpty() && !Sig.matches(Sig.hmacHex(secret, sig.second), sig.first)) throw BadSignature()
            done += batch.size
            onProgress(done, keys.size, null)
            o.getJSONArray("inCloud").let { a -> for (i in 0 until a.length()) inCloud += a.getString(i) }
            // 예전 S7 앱은 relayed를 주지 않는다 → 비어 있으면 "S7이 받은 사진만" 조건에서 아무것도 지우지 않게 됨 (안전한 쪽)
            val ra = o.optJSONArray("relayed")
            if (ra == null) relayedKnown = false else for (i in 0 until ra.length()) relayed += ra.getString(i)
            // 서명된 응답에서만 받아들인다 (가짜 서버가 엉뚱한 주소를 심지 못하게)
            if (secret.isNotEmpty()) o.optString("heartbeat").takeIf { it.startsWith("https://") }?.let { heartbeat = it }
        }
        return CheckResult(inCloud, relayed, heartbeat, relayedKnown)
    }

    /** 사진을 보내기 전에 진짜 S7인지 확인하고(서명 + 매번 다른 nonce), 더 받을 수 있는 크기를 돌려받는다 */
    fun uploadReady(): Long {
        val nonce = java.util.UUID.randomUUID().toString()
        val (o, sig) = withRetry { call("POST", "/api/upload/ready", JSONObject().put("nonce", nonce), patient) }
        if (secret.isEmpty() || !Sig.matches(Sig.hmacHex(secret, sig.second), sig.first) || o.optString("nonce") != nonce) throw BadSignature()
        return o.getLong("budget")
    }

    /** 원본 바이트를 그대로 보낸다. S7이 지문과 같은지 확인하고 저장한다. 반환: saved, have, full, busy */
    fun upload(p: LocalPhoto, key: String, shouldStop: () -> Boolean, open: () -> InputStream): String {
        val url = "$base/api/upload".toHttpUrl().newBuilder()
            .addQueryParameter("key", key).addQueryParameter("name", p.name).addQueryParameter("mime", p.mime)
            .addQueryParameter("taken", p.dateTakenMs.toString()).addQueryParameter("modified", (p.modified * 1000).toString()).build()
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = p.size
            // 중간에 끊겨도 조용히 두 번 보내지 않는다 (다음 회차에 다시)
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                open().use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (shouldStop()) throw java.io.IOException("중단")
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                    }
                }
            }
        }
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").post(body).build()
        sendHttp.newCall(req).execute().use { r ->
            val o = runCatching { JSONObject(r.body?.string().orEmpty()) }.getOrElse { JSONObject() }
            if (!r.isSuccessful) throw RelayException(r.code, o.optString("error").ifEmpty { "S7 응답 ${r.code}" })
            return o.optString("status")
        }
    }

    fun report(text: String) = runCatching { call("POST", "/api/report", JSONObject().put("text", text)) }

    /** 서명 확인이 켜져 있는지 (예전 짝짓기에는 비밀값이 없다) */
    val verifies get() = secret.isNotEmpty()

    /** 네트워크 오류(S7 Wi-Fi 끊김, 시간 초과)는 3번까지 다시 시도. 인증 실패 같은 응답 오류는 바로 실패. */
    private fun <T> withRetry(onRetry: (Int) -> Unit = {}, block: () -> T): T {
        var last: Exception? = null
        for (attempt in 0 until 3) {
            try {
                return block()
            } catch (e: BadSignature) {
                throw e
            } catch (e: java.io.IOException) {
                last = e
                onRetry(attempt + 1)
                Thread.sleep(listOf(3_000L, 10_000L, 20_000L)[attempt])
            }
        }
        throw last!!
    }

    /** 응답 JSON과 (X-Signature 헤더, 원문) */
    private fun call(method: String, path: String, body: JSONObject?, client: OkHttpClient = http): Pair<JSONObject, Pair<String?, String>> {
        val req = Request.Builder().url(base + path).apply {
            if (token != null) header("Authorization", "Bearer $token")
            if (body != null) method(method, body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        }.build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val o = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (!r.isSuccessful) throw RelayException(r.code, o.optString("error").ifEmpty { "S7 응답 ${r.code}" })
            return o to (r.header("X-Signature") to text)
        }
    }

    companion object {
        const val BATCH = 500
        // 첫 확인은 S7이 구글포토 DB를 복사하느라 수십 초 걸릴 수 있다 (S7이 다른 작업 중이면 더)
        private val http = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(300, TimeUnit.SECONDS).build()
        // 큰 영상도 보내는 시간 자체에는 제한을 두지 않고, 30초 동안 한 바이트도 못 보내면 끊긴 것으로 본다
        private val sendHttp = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS).build()
        private val quick = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
        private val patient = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    }
}

/** mDNS로 집 안의 S7(_photorelay._tcp) 찾기 */
object Discovery {
    data class Found(val name: String, val host: String, val port: Int)

    fun find(context: Context, timeoutMs: Long = 5000): List<Found> {
        // 화면이 꺼져 있으면 Wi-Fi가 멀티캐스트(mDNS 응답)를 걸러 버린다
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mlock = wifi.createMulticastLock("PhotoRelayCompanion:nsd").apply { setReferenceCounted(false); acquire() }
        try {
            return findLocked(context, timeoutMs)
        } finally {
            runCatching { mlock.release() }
        }
    }

    private fun findLocked(context: Context, timeoutMs: Long): List<Found> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = java.util.concurrent.CopyOnWriteArrayList<Found>()
        val pending = java.util.concurrent.CopyOnWriteArrayList<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { pending += info }
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onStartDiscoveryFailed(t: String, e: Int) = Unit
            override fun onStopDiscoveryFailed(t: String, e: Int) = Unit
        }
        nsd.discoverServices("_photorelay._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        Thread.sleep(timeoutMs)
        runCatching { nsd.stopServiceDiscovery(listener) }
        // resolve는 한 번에 하나씩
        for (info in pending) {
            val latch = CountDownLatch(1)
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) { latch.countDown() }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    i.host?.hostAddress?.let { found += Found(i.serviceName, it, i.port) }
                    latch.countDown()
                }
            })
            latch.await(3, TimeUnit.SECONDS)
        }
        return found.distinctBy { it.host to it.port }
    }

    /**
     * mDNS가 막힌 공유기용 마지막 수단: 지금 Wi-Fi 대역(/24)의 모든 주소에 짝짓기 포트로 접속해 본다.
     * 열린 곳만 /api/info로 PhotoRelay인지 확인한다. 254개를 병렬로 확인해 몇 초면 끝난다.
     * 절전 중인 S7은 첫 연결에 1초 넘게 걸리므로 넉넉히 기다리고, 없으면 한 번 더 본다.
     */
    fun scanSubnet(context: Context, port: Int): List<Found> {
        val me = Net.wifiAddress(context) ?: return emptyList()
        return scanOnce(me, port).ifEmpty { scanOnce(me, port) }
    }

    private fun scanOnce(me: String, port: Int): List<Found> {
        val prefix = me.substringBeforeLast('.') + "."
        val pool = java.util.concurrent.Executors.newFixedThreadPool(64)
        try {
            val open = (1..254).map { "$prefix$it" }.filter { it != me }.map { ip ->
                pool.submit<String?> {
                    runCatching { java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress(ip, port), 1500) }; ip }.getOrNull()
                }
            }.mapNotNull { runCatching { it.get(10, TimeUnit.SECONDS) }.getOrNull() }
            return open.mapNotNull { ip ->
                runCatching { RelayClient(ip, port).infoPatient() }.getOrNull()
                    ?.takeIf { it.optString("app") == "PhotoRelay" }
                    ?.let { Found(it.optString("name"), ip, port) }
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
