package com.bilitv.app.player

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.bilitv.app.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** 播放器共用的網路設定 */
@OptIn(UnstableApi::class)
object MediaNet {
    /**
     * B 站影片 CDN 的備用節點。API 給的網址常是海外節點（akamaized、*ov）或 PCDN，
     * 在部分地區／網路會回 403 或連不上；同一個 /upgcxcode/ 路徑換到這些節點通常可以播。
     */
    private val FALLBACK_HOSTS = listOf(
        "upos-sz-mirrorcos.bilivideo.com",
        "upos-sz-mirrorali.bilivideo.com",
        "upos-sz-mirrorhw.bilivideo.com",
        "upos-sz-mirror08c.bilivideo.com",
        "upos-sz-mirroraliov.bilivideo.com",
        "upos-sz-mirrorcosov.bilivideo.com",
    )

    /** 探測線路用：只抓 2 個 byte，幾秒內沒回應就當作連不上 */
    private val probeClient: OkHttpClient by lazy {
        Http.mediaClient.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    }

    /** 影片／直播串流：走和 API 相同的 OkHttp，帶上 B 站要求的 UA 與 Referer */
    fun dataSourceFactory(referer: String): DataSource.Factory =
        OkHttpDataSource.Factory(Http.mediaClient)
            .setUserAgent(Http.UA)
            .setDefaultRequestProperties(mapOf("Referer" to referer))

    /** 是不是網路／連線類錯誤（換線路有機會救回來） */
    fun isNetworkError(error: PlaybackException) = error.errorCode / 1000 == 2

    /** 把播放錯誤翻成看得懂的原因，方便回報問題 */
    fun describe(error: PlaybackException): String = describeCause(error.cause) ?: error.errorCodeName

    private fun describeCause(t: Throwable?): String? {
        var c = t
        while (c != null) {
            when (c) {
                is HttpDataSource.InvalidResponseCodeException ->
                    return "HTTP ${c.responseCode}（${c.dataSpec.uri.host}）"
                is SSLException -> return "安全連線失敗：${c.javaClass.simpleName}"
                is UnknownHostException -> return "找不到伺服器（DNS）：${c.message}"
                is SocketTimeoutException -> return "連線逾時"
            }
            c = c.cause
        }
        return null
    }

    private fun isPcdn(url: String) = url.contains("mcdn.bilivideo") || url.contains(".szbdyd.com")

    private fun host(url: String) = url.toHttpUrlOrNull()?.host ?: url

    /**
     * 一個串流的所有候選線路，依偏好排序：
     * API 給的一般節點 → 同路徑換到備用節點 → PCDN（常常很慢，放最後）。
     */
    fun candidates(urls: List<String>): List<String> {
        val (pcdn, normal) = urls.filter { it.isNotEmpty() }.partition(::isPcdn)
        val template = (normal + pcdn).firstNotNullOfOrNull { u ->
            u.toHttpUrlOrNull()?.takeIf { it.encodedPath.startsWith("/upgcxcode/") }
        }
        val rewritten = template?.let { t ->
            FALLBACK_HOSTS.map { h -> t.newBuilder().scheme("https").host(h).port(443).build().toString() }
        }.orEmpty()
        return (normal + rewritten + pcdn).distinctBy(::host)
    }

    /** 試連一條線路，可以連就回傳 null，否則回傳原因 */
    suspend fun probe(url: String, referer: String): String? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url)
                .header("User-Agent", Http.UA)
                .header("Referer", referer)
                .header("Range", "bytes=0-1")
                .build()
            probeClient.newCall(req).execute().use { r ->
                if (r.code in 200..299) null else "HTTP ${r.code}（${host(url)}）"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            (describeCause(e) ?: e.javaClass.simpleName) + "（${host(url)}）"
        }
    }

    /**
     * @param urls 可以連的排前面，其餘照原順序接在後面（播放中途失敗還能再試）
     * @param error 全部都連不上時的原因（第一條線路的錯誤）
     */
    class Lines(val urls: List<String>, val error: String?)

    /** 先試第一條線路，失敗才同時試其他線路，挑可以連的 */
    suspend fun rank(urls: List<String>, referer: String): Lines = coroutineScope {
        val all = candidates(urls)
        if (all.isEmpty()) return@coroutineScope Lines(emptyList(), "沒有播放網址")
        val firstError = probe(all[0], referer) ?: return@coroutineScope Lines(all, null)
        val rest = all.drop(1).map { u -> async { u to probe(u, referer) } }.awaitAll()
        val ok = rest.filter { it.second == null }.map { it.first }
        if (ok.isEmpty()) Lines(all, firstError) else Lines(ok + (all - ok.toSet()), null)
    }
}
