package com.bilitv.app.player

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.bilitv.app.Prefs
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

    /** 探測線路用：幾秒內讀不到資料就當作連不上 */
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

    /** 探測時實際讀的資料量：只確認「能回應」不夠，有些節點握手成功但資料傳不出來 */
    private const val PROBE_BYTES = 32 * 1024

    /** 這次開 App 期間播放失敗過的節點，排到最後 */
    private val badHosts = mutableSetOf<String>()

    private fun isPcdn(url: String) = url.contains("mcdn.bilivideo") || url.contains(".szbdyd.com")

    private fun host(url: String) = url.toHttpUrlOrNull()?.host ?: url

    /** 播放器實際播放成功：記住這個節點，之後的影片優先用它 */
    fun markGood(url: String) {
        val h = url.toHttpUrlOrNull()?.host ?: return
        badHosts -= h
        if (!isPcdn(url) && Prefs.cdnHost != h) Prefs.cdnHost = h
    }

    /** 播放器用這個節點失敗：這次開 App 期間排到最後，也不再優先使用 */
    fun markBad(url: String) {
        val h = url.toHttpUrlOrNull()?.host ?: return
        badHosts += h
        if (Prefs.cdnHost == h) Prefs.cdnHost = ""
    }

    /** 播放錯誤是哪個網址造成的（拿不到就回傳 null） */
    fun failedUrl(error: PlaybackException): String? {
        var c: Throwable? = error.cause
        while (c != null) {
            if (c is HttpDataSource.HttpDataSourceException) return c.dataSpec.uri.toString()
            c = c.cause
        }
        return null
    }

    /**
     * 一個串流的所有候選線路，依偏好排序：
     * 上次播放成功的節點 → API 給的一般節點 → 同路徑換到備用節點 → PCDN（常常很慢）
     * → 這次播放失敗過的節點。
     */
    fun candidates(urls: List<String>): List<String> {
        val (pcdn, normal) = urls.filter { it.isNotEmpty() }.partition(::isPcdn)
        val template = (normal + pcdn).firstNotNullOfOrNull { u ->
            u.toHttpUrlOrNull()?.takeIf { it.encodedPath.startsWith("/upgcxcode/") }
        }
        fun onHost(h: String) = template?.newBuilder()?.scheme("https")?.host(h)?.port(443)?.build()?.toString()
        val preferred = Prefs.cdnHost.takeIf { it.isNotEmpty() }?.let(::onHost)
        val rewritten = FALLBACK_HOSTS.mapNotNull(::onHost)
        val all = (listOfNotNull(preferred) + normal + rewritten + pcdn).distinctBy(::host)
        val (bad, good) = all.partition { host(it) in badHosts }
        return good + bad
    }

    /**
     * 試連一條線路，可以連就回傳 null，否則回傳原因。
     * 送出和播放器完全相同的請求（不帶 Range、不壓縮），並實際讀一段資料。
     */
    suspend fun probe(url: String, referer: String): String? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url)
                .header("User-Agent", Http.UA)
                .header("Referer", referer)
                .header("Accept-Encoding", "identity")
                .build()
            probeClient.newCall(req).execute().use { r ->
                if (r.code !in 200..299) return@use "HTTP ${r.code}（${host(url)}）"
                val source = r.body?.source() ?: return@use "沒有資料（${host(url)}）"
                // 檔案比 PROBE_BYTES 小也算成功
                if (!source.request(PROBE_BYTES.toLong()) && source.buffer.size == 0L) {
                    "沒有資料（${host(url)}）"
                } else {
                    null
                }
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
