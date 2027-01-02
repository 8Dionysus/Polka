package work.maister.polka

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.coroutines.executeAsync

/** Ноутбук ответил, но отказал: текст уже написан для человека. */
class Refused(val code: Int, message: String) : IOException(message)

/** Связь с ноутбуком. Адрес в сети может меняться, а имя «polka» и отпечаток ключа остаются. */
object Link {
    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("link", Context.MODE_PRIVATE) }

    @Volatile private var ip = ""
    @Volatile private var remote = ""
    private val connectivity by lazy { app.getSystemService(ConnectivityManager::class.java) }
    val metered get() = connectivity.isActiveNetworkMetered
    val network = MutableStateFlow<Pair<Network?, Boolean>>(null to false)
    val wifi = MutableStateFlow<Network?>(null)
    val viaVpn = MutableStateFlow(false)
    @Volatile private var port = 27600
    @Volatile private var print = ""
    val laptopId get() = print
    val paired = MutableStateFlow(false)
    val online = MutableStateFlow(true)

    lateinit var quick: OkHttpClient; private set
    /** Для больших файлов отдельное соединение HTTP/1.1: поток не делит окно с мелкими запросами. */
    lateinit var bulk: OkHttpClient; private set

    fun start(context: Context) {
        if (::app.isInitialized) return
        app = context
        ip = prefs.getString("ip", "")!!
        remote = prefs.getString("tailscale", "")!!
        port = prefs.getInt("port", 27600)
        print = prefs.getString("print", "")!!
        paired.value = prefs.getBoolean("paired", false)
        val trust = Pinned()
        val tls = SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(ChipKey), arrayOf(trust), null) }
        quick = OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, trust)
            // Имя не проверяем: точный отпечаток сертификата строже любого имени.
            .hostnameVerifier { _, _ -> true }
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val active = connectivity.activeNetwork
                    val caps = connectivity.getNetworkCapabilities(active)
                    val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                        connectivity.getLinkProperties(active)?.linkAddresses.orEmpty().any { it.address.isTailAddress() }
                    return routes(ip, remote, vpn, cellularOnly(caps))
                }
            })
            .addNetworkInterceptor { chain ->
                val peer = chain.connection()?.route()?.socketAddress?.address?.hostAddress
                chain.proceed(chain.request()).also { viaVpn.value = peer == remote }
            }
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS)
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 32 })
            .build()
        bulk = quick.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).pingInterval(0, TimeUnit.SECONDS)
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 8 }).build()
        val active = connectivity.activeNetwork
        network.value = active to cellularOnly(connectivity.getNetworkCapabilities(active))
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            // При смене Wi-Fi на LTE сам VPN может остаться той же сетью.
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                changed(n, cellularOnly(caps))
                wifi.value = n.takeIf {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                }
            }
            override fun onLost(n: Network) {
                if (wifi.value == n) wifi.value = null
                if (network.value.first == n) changed(null, false)
            }
            private fun changed(n: Network?, cellular: Boolean) {
                val next = n to cellular
                if (network.value == next) return
                quick.connectionPool.evictAll()
                network.value = next
            }
        })
    }

    private fun cellularOnly(c: NetworkCapabilities?) =
        c?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true && !c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)

    fun url(what: String, vararg q: Pair<String, String>): HttpUrl =
        HttpUrl.Builder().scheme("https").host("polka").port(port).addPathSegments("v1/$what")
            .apply { q.forEach { addQueryParameter(it.first, it.second) } }.build()

    fun thumb(e: Entry, addr: String, px: Int) = url("thumb", "p" to addr, "s" to "$px", "v" to "${e.mtime}-${e.size}").toString()

    /** Запрос; если ноутбук не нашёлся по старому адресу, ищем его в сети и пробуем ещё раз. */
    suspend fun ask(client: OkHttpClient, request: Request): Response {
        val r = try { client.newCall(request).executeAsync() } catch (e: IOException) {
            // Команду, которая могла дойти, вслепую не повторяем: иначе файл переместится дважды.
            val safe = request.method == "GET" || e is java.net.ConnectException || e is java.net.NoRouteToHostException || e is java.net.SocketTimeoutException && e.message?.contains("connect") == true
            if (!safe || !locate()) { online.value = false; throw e }
            try { client.newCall(request).executeAsync() } catch (e: IOException) { online.value = false; throw e }
        }
        online.value = true
        if (r.isSuccessful) return r
        val text = withContext(Dispatchers.IO) { r.use { it.body.string() } }
        if (r.code == 401) { paired.value = false; prefs.edit { putBoolean("paired", false) } }
        throw Refused(r.code, text.ifBlank { "Ноутбук отказал (${r.code})" })
    }

    private suspend inline fun <reified T> get(url: HttpUrl): T {
        val started = android.os.SystemClock.elapsedRealtimeNanos()
        val r = ask(quick, Request(url))
        val result = withContext(Dispatchers.IO) { ProtoBuf.decodeFromByteArray<T>(r.use { it.body.bytes() }) }
        AppMetrics.observe(url.pathSegments.last(), started)
        return result
    }

    suspend fun roots(): Roots {
        val owner = print
        val r = get<Roots>(url("roots"))
        // Запоминаем только ответ знакомого ноутбука, не объявление из чужой сети.
        if (owner == print && r.tailscale != remote && tailAddress(r.tailscale) != null) {
            remote = r.tailscale
            prefs.edit { putString("tailscale", remote) }
        }
        return r
    }
    suspend fun list(addr: String): Listing = get(url("list", "p" to addr))
    suspend fun find(addr: String, q: String): Listing = get(url("find", "p" to addr, "q" to q))
    suspend fun semanticFind(addr: String, q: String): SemanticListing = get(url("semantic-find", "p" to addr, "q" to q))
    suspend fun op(op: String, addr: String, to: String = "", expected: String? = null): String {
        val r = ask(quick, Request.Builder().url(url("op", "op" to op, "p" to addr, "to" to to).newBuilder().apply { expected?.let { addQueryParameter("expected",it) } }.build()).post(ByteArray(0).toRequestBody()).build())
        return withContext(Dispatchers.IO) { r.use { it.body.string() } }
    }
    /** Долгое дело на ноутбуке: по пути сообщает, сколько сделано, в конце отдаёт итог. */
    suspend fun haul(op: String, addr: String, to: String, expected: String? = null, step: (Long, Long) -> Unit): String {
        val r = ask(quick, Request.Builder().url(url("haul", "op" to op, "p" to addr, "to" to to).newBuilder().apply { expected?.let { addQueryParameter("expected",it) } }.build()).post(ByteArray(0).toRequestBody()).build())
        return withContext(Dispatchers.IO) { r.use {
            val src = it.body.source()
            while (true) {
                val l = src.readUtf8Line() ?: break
                when {
                    l.startsWith("ok ") -> return@use l.drop(3)
                    l.startsWith("no ") -> throw Refused(500, l.drop(3))
                    l.startsWith("p ") -> l.split(' ').let { x -> step(x[1].toLong(), x[2].toLong()) }
                }
            }
            throw IOException("Связь прервалась, ноутбук доделает сам")
        } }
    }
    suspend fun put(dir: String, name: String, mtime: Long, size: Long?, sha256: String, body: RequestBody): String {
        val q = buildList { add("sha256" to sha256); add("p" to dir); add("name" to name); add("mtime" to "$mtime"); size?.let { add("size" to "$it") } }
        val r = ask(bulk, Request.Builder().url(url("file", *q.toTypedArray())).put(body).build())
        return withContext(Dispatchers.IO) { r.use { it.body.string() } }
    }

    /** Сигнал каждый раз, когда в папке что-то изменилось. Первый приходит сразу после подключения. */
    fun watch(addr: String): Flow<Unit> = flow {
        ask(quick, Request(url("watch", "p" to addr))).use { r ->
            val src = r.body.source()
            emit(Unit)
            while (!src.exhausted()) if (src.readByte() == '!'.code.toByte()) emit(Unit)
        }
        throw IOException("наблюдение прервалось")
    }.flowOn(Dispatchers.IO)

    suspend fun pair(host: String, code: String, token: String) {
        val print = runCatching { android.util.Base64.decode(code, android.util.Base64.URL_SAFE) }.getOrNull()?.takeIf { it.size == 32 } ?: throw Refused(400, "Это не код Полки")
        val fp = print.joinToString("") { "%02x".format(it) }
        val was = Triple(ip, port, this.print)
        val priorRemote = remote
        val newPort = host.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: throw Refused(400, "Это не код Полки")
        remote = ""
        fun use(a: String, p: Int, f: String) { ip = a; port = p; Link.print = f; quick.connectionPool.evictAll(); bulk.connectionPool.evictAll() }
        use(host.substringBeforeLast(':'), newPort, fp)
        try { ask(quick, Request.Builder().url(url("pair", "token" to token, "name" to "${Build.MANUFACTURER} ${Build.MODEL}")).post(ByteArray(0).toRequestBody()).build()).close() }
        catch (e: Throwable) { remote = priorRemote; use(was.first, was.second, was.third); throw e }
        prefs.edit { putString("ip", ip); remove("tailscale"); putInt("port", port); putString("print", fp); putBoolean("paired", true) }
        paired.value = true
    }
    suspend fun pair(u: android.net.Uri) = pair(u.getQueryParameter("h") ?: "", u.getQueryParameter("f") ?: "", u.getQueryParameter("t") ?: "")

    private val searching = Mutex()
    private var lastSearch = 0L

    /** Ищет ноутбук в домашней сети по его объявлению. true — адрес есть, стоит пробовать снова. */
    private suspend fun locate(): Boolean {
        if (cellularOnly(connectivity.getNetworkCapabilities(connectivity.activeNetwork))) return false
        val asked = System.nanoTime()
        return searching.withLock {
            // Пока ждали очереди, другой запрос мог уже найти.
            if (lastSearch > asked) return@withLock online.value
            val nsd = app.getSystemService(NsdManager::class.java)
            val found = withTimeoutOrNull(4000) { suspendCancellableCoroutine { c -> Search(nsd, print.take(16), c).begin() } }
            lastSearch = System.nanoTime()
            if (found == null) return@withLock false
            if (found != ip) { ip = found; prefs.edit { putString("ip", found) }; quick.connectionPool.evictAll() }
            true
        }
    }

    private class Search(val nsd: NsdManager, val id: String, val c: CancellableContinuation<String>) : NsdManager.DiscoveryListener {
        private val resolver = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(s: NsdServiceInfo) {
                val v4 = s.hostAddresses.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isTailAddress() }?.hostAddress ?: return
                if (c.isActive) c.resume(v4)
                stop()
            }
            override fun onServiceLost() {}
            override fun onServiceInfoCallbackRegistrationFailed(e: Int) {}
            override fun onServiceInfoCallbackUnregistered() {}
        }
        private var resolving = false
        private var stopped = false
        fun begin() {
            c.invokeOnCancellation { stop() }
            nsd.discoverServices("_polka._tcp", NsdManager.PROTOCOL_DNS_SD, this)
        }
        @Synchronized private fun stop() {
            if (stopped) return
            stopped = true
            runCatching { nsd.stopServiceDiscovery(this) }
            if (resolving) runCatching { nsd.unregisterServiceInfoCallback(resolver) }
        }
        @Synchronized override fun onServiceFound(s: NsdServiceInfo) {
            if (s.serviceName != id || resolving || stopped) return
            resolving = true
            nsd.registerServiceInfoCallback(s, Runnable::run, resolver)
        }
        override fun onServiceLost(s: NsdServiceInfo) {}
        override fun onDiscoveryStarted(t: String) {}
        override fun onDiscoveryStopped(t: String) {}
        override fun onStartDiscoveryFailed(t: String, e: Int) { if (c.isActive) c.cancel() }
        override fun onStopDiscoveryFailed(t: String, e: Int) {}
    }

    private class Pinned : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
            val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString("") { "%02x".format(it) }
            if (got != print) throw CertificateException("Это не тот ноутбук")
        }
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = throw CertificateException()
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    /** Ключ телефона создаётся внутри защищённого чипа и наружу не выдаётся: подписывает сам чип. */
    private object ChipKey : X509ExtendedKeyManager() {
        private val store by lazy {
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (!containsAlias("polka")) KeyPairGenerator.getInstance("EC", "AndroidKeyStore").run {
                    initialize(KeyGenParameterSpec.Builder("polka", KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                        .setCertificateSubject(X500Principal("CN=polka-phone"))
                        .setCertificateSerialNumber(BigInteger.ONE)
                        .setCertificateNotBefore(Date(0)).setCertificateNotAfter(Date(4102444800000))
                        .build())
                    generateKeyPair()
                }
            }
        }
        private val key by lazy { store.getKey("polka", null) as PrivateKey }
        private val chain by lazy { arrayOf(store.getCertificate("polka") as X509Certificate) }
        override fun chooseClientAlias(t: Array<String>?, i: Array<Principal>?, s: Socket?) = "polka"
        override fun chooseEngineClientAlias(t: Array<String>?, i: Array<Principal>?, e: javax.net.ssl.SSLEngine?) = "polka"
        override fun getCertificateChain(a: String?) = chain
        override fun getPrivateKey(a: String?) = key
        override fun getClientAliases(t: String?, i: Array<Principal>?) = arrayOf("polka")
        override fun getServerAliases(t: String?, i: Array<Principal>?) = null
        override fun chooseServerAlias(t: String?, i: Array<Principal>?, s: Socket?) = null
    }

    /** Последний виденный состав папки: экран показывает его сразу, не дожидаясь сети. */
    object Memory {
        private fun file(addr: String) = File(app.cacheDir, "lists/$laptopId/" + MessageDigest.getInstance("SHA-1").digest(addr.toByteArray()).joinToString("") { "%02x".format(it) })
        fun time(addr: String) = file(addr).lastModified()
        fun load(addr: String): Listing? = runCatching { ProtoBuf.decodeFromByteArray<Listing>(file(addr).readBytes()) }.getOrNull()
        fun save(addr: String, l: Listing) { runCatching { file(addr).apply { parentFile!!.mkdirs() }.writeBytes(ProtoBuf.encodeToByteArray(Listing.serializer(), l)) } }
        fun roots(): Roots? = runCatching { ProtoBuf.decodeFromByteArray<Roots>(file("//").readBytes()) }.getOrNull()
        fun roots(r: Roots) { runCatching { file("//").apply { parentFile!!.mkdirs() }.writeBytes(ProtoBuf.encodeToByteArray(Roots.serializer(), r)) } }
    }
}
