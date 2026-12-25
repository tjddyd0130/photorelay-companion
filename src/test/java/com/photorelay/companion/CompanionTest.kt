package com.photorelay.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionTest {
    @Test
    fun dedupKeyMatchesS7Rule() =
        assertEquals("qZk-NkcGgWq6PiVxeFDCbJzQ2J0", DedupKey.of("abc".byteInputStream()))

    @Test
    fun keepRecentDays() {
        val day = 86_400_000L
        val now = 100 * day
        assertFalse(Cleaner.isOldEnough(takenMs = now - 2 * day, nowMs = now, keepDays = 3))
        assertTrue(Cleaner.isOldEnough(takenMs = now - 3 * day, nowMs = now, keepDays = 3))
        assertTrue(Cleaner.isOldEnough(takenMs = now, nowMs = now, keepDays = 0))
    }

    @Test
    fun onlyRelayedKeepsPhotosThatDidNotComeThroughS7() {
        val keys = mapOf("a.jpg" to "K1", "b.jpg" to "K2", "c.jpg" to "K3")
        val inCloud = setOf("K1", "K2")
        val relayed = setOf("K1")
        assertEquals(setOf("a.jpg"), Cleaner.selectTargets(keys, inCloud, relayed, onlyRelayed = true).keys)
        assertEquals(setOf("a.jpg", "b.jpg"), Cleaner.selectTargets(keys, inCloud, relayed, onlyRelayed = false).keys)
        // 예전 S7 앱처럼 relayed가 비어 오면 조건이 켜진 상태에서는 아무것도 지우지 않는다
        assertTrue(Cleaner.selectTargets(keys, inCloud, emptySet(), onlyRelayed = true).isEmpty())
    }

    @Test
    fun albumLabels() {
        assertEquals("카메라", Cleaner.albumLabel("DCIM/Camera/"))
        assertEquals("스크린샷", Cleaner.albumLabel("DCIM/Screenshots/"))
        assertEquals("KakaoTalk", Cleaner.albumLabel("Pictures/KakaoTalk/"))
    }

    @Test
    fun noAlbumsMessage() = assertEquals("정리할 앨범을 먼저 고르세요", CleanResult(noAlbums = true).text())

    @Test
    fun resultText() {
        val preview = CleanResult(inGooglePhotos = 10, inGooglePhotosBytes = 2L * 1073741824, notYetBackedUp = 4, preview = true)
        assertEquals("지울 수 있는 사진 10장 · 2.0GB (아직 지우지 않음) · 구글포토에 아직 없는 사진 4장은 백업되면 다음에 정리", preview.text())
        val real = CleanResult(deleted = 9, freedBytes = 1073741824, notYetBackedUp = 1, preview = false, timedOut = true)
        assertEquals("9장 정리 · 1.0GB 확보 · 구글포토에 아직 없는 사진 1장은 백업되면 다음에 정리 · 사진이 많아 나머지는 다음에 이어서 확인", real.text())
        assertEquals("350MB", formatSize(350L * 1048576))
        assertEquals("0MB", formatSize(0))
    }

    @Test
    fun releaseAssetName() {
        assertEquals(7, Updater.assetVersionCode("photorelay-companion-vc7.apk"))
        assertEquals(123, Updater.assetVersionCode("photorelay-companion-vc123.apk"))
        assertEquals(null, Updater.assetVersionCode("photorelay-companion-vc7.apk.sha1"))
        assertEquals(null, Updater.assetVersionCode("other-vc7.apk"))
    }

    @Test
    fun latestJsonGivesTheDownloadUrl() {
        val r = Updater.parseLatest("""{"versionCode":13,"versionName":"0.8.1"}""")!!
        assertEquals(13, r.versionCode)
        assertEquals("https://github.com/tjddyd0130/photorelay-companion/releases/download/v0.8.1/photorelay-companion-vc13.apk", r.url)
        assertEquals(null, Updater.parseLatest("<html>Not Found</html>"))
        assertEquals(null, Updater.parseLatest("""{"versionCode":13,"versionName":"../x"}"""))
        assertTrue(Updater.failureText(Updater.RateLimited()).contains("한도"))
    }

    @Test
    fun keepDaysUsesLaterOfTakenAndAdded() {
        val day = 86_400_000L
        val now = 100 * day
        // 촬영일은 오래됐지만 오늘 폰에 들어온 사진은 "최근"으로 본다
        assertEquals(now, Cleaner.recentOf(now - 50 * day, now))
        // 촬영일이 없으면(0) 추가 시각
        assertEquals(now - 5 * day, Cleaner.recentOf(0, now - 5 * day))
        assertTrue(Cleaner.isOldEnough(Cleaner.recentOf(now - 50 * day, now - 10 * day), now, 3))
        assertTrue(!Cleaner.isOldEnough(Cleaner.recentOf(now - 50 * day, now), now, 3))
    }

    @Test
    fun onlySendsWhatNeitherGooglePhotosNorS7Has() {
        val keys = mapOf("a" to "K1", "b" to "K2", "c" to "K3")
        assertEquals(listOf("c" to "K3"), Sender.waiting(keys, inCloud = setOf("K1"), relayed = setOf("K2")))
    }

    @Test
    fun trialFirstThenEverything() {
        assertEquals(5, Sender.trialLimit(verified = false, trialSent = 0))
        assertEquals(2, Sender.trialLimit(verified = false, trialSent = 3))
        assertEquals(0, Sender.trialLimit(verified = false, trialSent = 5))
        assertEquals(Int.MAX_VALUE, Sender.trialLimit(verified = true, trialSent = 5))
    }

    @Test
    fun sendText() {
        val t = CleanResult(preview = false, notYetBackedUp = 9, onS7 = 5, send = SendResult(sent = 5, sentBytes = 40L * 1048576, left = 1600, why = SendResult.Why.TRIAL)).text()
        assertTrue(t, t.contains("S7로 5장 보냄 (40MB)") && t.contains("나머지 1600장") && !t.contains("구글포토에 아직 없는"))
        // S7이 실패로 오해하지 않도록 보고 문구에 " 오류: "가 들어가면 안 된다
        SendResult.Why.entries.forEach { w -> assertFalse(SendResult(1, 1, 1, 1, w).lines().joinToString().contains(" 오류: ")) }
    }

    @Test
    fun placeIsJudgedByS7Subnet() {
        val s7 = setOf("10.0.1.91", "10.0.2.25")
        assertEquals(Net.Place.HOME_WIFI, Net.placeOf("10.0.1.40", true, s7))
        assertEquals(Net.Place.HOME_WIFI, Net.placeOf("10.0.2.7", true, s7))
        assertEquals(Net.Place.OTHER_WIFI, Net.placeOf("10.0.11.40", true, s7))
        assertEquals(Net.Place.MOBILE, Net.placeOf(null, true, s7))
        assertEquals(Net.Place.OFFLINE, Net.placeOf(null, false, s7))
        assertFalse(Net.sameSubnet("s7.local", "s7.lan"))
    }

    @Test
    fun skipReasonTellsHomeFromAway() {
        fun kind(e: Throwable) = CleanWorker.friendlyError(e)
        assertEquals("noreply", kind(S7NotFound(Net.Place.HOME_WIFI, "")).first)
        assertTrue(kind(S7NotFound(Net.Place.HOME_WIFI, "")).second.contains("S7이 응답하지"))
        assertEquals("away", kind(S7NotFound(Net.Place.OTHER_WIFI, "")).first)
        assertEquals("away", kind(S7NotFound(Net.Place.MOBILE, "")).first)
        assertEquals("noreply", kind(java.net.SocketTimeoutException("x")).first)
        // 서명 오류도 IOException이지만 따로 다룬다
        assertEquals("badsig", kind(RelayClient.BadSignature()).first)
    }

    @Test
    fun signatureMatchesKnownVector() {
        // RFC 4231 test case 2: key "Jefe", data "what do ya want for nothing?"
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", Sig.hmacHex("Jefe", "what do ya want for nothing?"))
        assertTrue(Sig.matches("abcd", "abcd"))
        assertTrue(!Sig.matches("abcd", "abce"))
        assertTrue(!Sig.matches("abcd", null))
        assertTrue(!Sig.matches("abcd", "abc"))
    }

    @Test
    fun s7WatchDecisions() {
        val h = 3_600_000L
        val now = 100 * h
        // 최근 하트비트: 조용
        assertEquals(null, S7Watch.decide(now - h, now, false, 0).notify)
        // 4시간째 없음: 알림, down
        val d1 = S7Watch.decide(now - 4 * h, now, false, 0)
        assertTrue(d1.notify!!.contains("4시간째") && d1.down)
        // 이미 알렸으면 12시간 안에는 다시 안 알림
        assertEquals(null, S7Watch.decide(now - 5 * h, now + h, true, now).notify)
        // 12시간이 지나면 다시 알림
        assertTrue(S7Watch.decide(now - 20 * h, now + 13 * h, true, now).notify != null)
        // 돌아오면 정상 알림
        val back = S7Watch.decide(now - 10 * 60_000, now, true, now - h)
        assertTrue(back.notify!!.contains("정상") && !back.down)
        // ntfy에 아무것도 없으면(12시간 넘게) 알림
        assertTrue(S7Watch.decide(null, now, false, 0).notify!!.contains("12시간"))
    }
}
