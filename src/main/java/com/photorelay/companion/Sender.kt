package com.photorelay.companion

import android.content.Context
import android.provider.MediaStore
import java.io.IOException

/** S7로 직접 보낸 결과 */
data class SendResult(
    val sent: Int = 0,
    val sentBytes: Long = 0,
    /** 이번에 못 보내고 남은 사진 */
    val left: Int = 0,
    val failed: Int = 0,
    /** 멈춘 이유 (다 보냈으면 null) */
    val why: Why? = null,
) {
    enum class Why { TRIAL, S7_FULL, NO_WIFI, STOPPED, NETWORK, OLD_S7, NEEDS_PAIRING }

    fun lines(): List<String> = listOfNotNull(
        if (sent > 0) "S7로 ${sent}장 보냄 (${formatSize(sentBytes)})" else null,
        when (why) {
            Why.TRIAL -> "먼저 ${Sender.TRIAL_COUNT}장만 보내고, 구글포토에 올라간 것이 확인되면 나머지 ${left}장을 자동으로 보냅니다"
            Why.S7_FULL -> "S7 공간이 차서 나머지 ${left}장은 정리된 뒤 자동으로 이어서 보냅니다"
            Why.NO_WIFI -> "보낼 사진 ${left}장은 Wi-Fi에 연결되면 보냅니다"
            Why.STOPPED -> "나머지 ${left}장은 다음에 이어서 보냅니다"
            Why.NETWORK -> "연결이 끊겨 나머지 ${left}장은 다음에 이어서 보냅니다"
            Why.OLD_S7 -> "S7 앱을 업데이트해야 사진을 보낼 수 있습니다"
            Why.NEEDS_PAIRING -> "사진을 보내려면 S7과 한 번 다시 연결해야 합니다"
            null -> null
        },
        if (failed > 0) "보내지 못한 사진 ${failed}장은 다음에 다시 시도합니다" else null,
    )
}

/**
 * 구글포토에도 없고 S7이 받은 적도 없는 사진을 S7로 직접 보낸다 (OneDrive 5GB가 차면 업로드가 멈추는 문제를 없앤다).
 * 여기서는 아무것도 지우지 않는다. S7이 받은 뒤 구글포토에 올라간 것이 확인되면 다음 실행의 정리 단계에서 지운다.
 */
class Sender(
    private val ctx: Context,
    private val client: RelayClient,
    private val prefs: CompanionPrefs,
    private val progress: (String) -> Unit,
    private val shouldStop: () -> Boolean,
) {
    fun send(waiting: List<Pair<LocalPhoto, String>>, inCloud: Set<String>): SendResult {
        // 시험으로 보낸 사진 중 하나라도 구글포토에 원본으로 올라갔으면 전체 전송을 시작한다
        if (!prefs.sendVerified && prefs.trialKeys.any { it in inCloud }) prefs.sendVerified = true
        val limit = trialLimit(prefs.sendVerified, prefs.trialKeys.size)
        val queue = order(waiting)
        if (queue.isEmpty()) return SendResult()
        if (limit == 0) return SendResult(left = queue.size, why = SendResult.Why.TRIAL)
        // 사진은 크기가 커서 모바일 데이터로는 보내지 않는다
        if (Net.wifiAddress(ctx) == null) return SendResult(left = queue.size, why = SendResult.Why.NO_WIFI)
        if (!client.verifies) return SendResult(left = queue.size, why = SendResult.Why.NEEDS_PAIRING)

        var r = SendResult()
        var budget = try {
            client.uploadReady()
        } catch (e: RelayClient.RelayException) {
            if (e.code == 404) return SendResult(left = queue.size, why = SendResult.Why.OLD_S7) else throw e
        } catch (e: RelayClient.BadSignature) {
            throw e
        } catch (e: IOException) {
            // 정리는 이미 끝났으므로 실행 전체를 실패로 만들지 않는다
            return SendResult(left = queue.size, why = SendResult.Why.NETWORK)
        }
        var inARow = 0
        val started = System.currentTimeMillis()
        for ((i, item) in queue.withIndex()) {
            val (p, key) = item
            val left = queue.size - i
            fun end(why: SendResult.Why) = r.copy(left = left, why = why)
            if (r.sent >= limit) return end(SendResult.Why.TRIAL)
            if (shouldStop() || System.currentTimeMillis() - started > MAX_RUN_MS) return end(SendResult.Why.STOPPED)
            if (Net.wifiAddress(ctx) == null) return end(SendResult.Why.NO_WIFI)
            if (p.size > budget) {
                // 보내는 동안 S7이 정리했을 수 있으니 한 번 더 물어본다. 그래도 모자라면 다음 회차에 이어서.
                budget = runCatching { client.uploadReady() }.getOrElse { return end(SendResult.Why.NETWORK) }
                if (p.size > budget) return end(SendResult.Why.S7_FULL)
            }
            progress("사진 보내는 중 (${i + 1}/${queue.size}) · ${formatSize(p.size)}")
            try {
                val status = client.upload(p, key, shouldStop) {
                    ctx.contentResolver.openInputStream(MediaStore.setRequireOriginal(p.uri)) ?: throw IOException("파일을 열 수 없음")
                }
                inARow = 0
                when (status) {
                    "saved", "have" -> {
                        if (status == "saved") { r = r.copy(sent = r.sent + 1, sentBytes = r.sentBytes + p.size); budget -= p.size }
                        if (!prefs.sendVerified) prefs.trialKeys = prefs.trialKeys + key
                    }
                    "full" -> return end(SendResult.Why.S7_FULL)
                    else -> r = r.copy(failed = r.failed + 1)
                }
            } catch (e: RelayClient.RelayException) {
                if (e.code == 401) throw e
                // 이 파일만의 문제 (보내는 사이 편집됨 등)
                r = r.copy(failed = r.failed + 1)
                if (++inARow >= GIVE_UP_AFTER) return end(SendResult.Why.STOPPED)
            } catch (e: Exception) {
                if (shouldStop()) return end(SendResult.Why.STOPPED)
                r = r.copy(failed = r.failed + 1)
                if (++inARow >= GIVE_UP_AFTER) return end(SendResult.Why.NETWORK)
                Thread.sleep(3_000)
            }
        }
        return r
    }

    companion object {
        /** 처음 켰을 때 시험으로 보내는 장수 */
        const val TRIAL_COUNT = 5
        private const val GIVE_UP_AFTER = 3
        /** 한 번에 최대 3시간. 남으면 다음 회차에 이어서 (그 사이 정리도 돌게) */
        private const val MAX_RUN_MS = 3 * 60 * 60 * 1000L

        /** 이번 실행에서 보낼 수 있는 장수 */
        fun trialLimit(verified: Boolean, trialSent: Int) = if (verified) Int.MAX_VALUE else (TRIAL_COUNT - trialSent).coerceAtLeast(0)

        /** 최근 사진부터, 같은 내용은 한 번만 */
        fun order(waiting: List<Pair<LocalPhoto, String>>) = waiting.filter { it.first.size > 0 }.sortedByDescending { it.first.takenMs }.distinctBy { it.second }

        /** 구글포토에도 S7에도 없는 사진 */
        fun <P> waiting(keys: Map<P, String>, inCloud: Set<String>, relayed: Set<String>): List<Pair<P, String>> =
            keys.entries.filter { it.value !in inCloud && it.value !in relayed }.map { it.key to it.value }
    }
}
