package com.streamarc.tv.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Turns a failure into a plain sentence a customer can act on: no network, no internet, the
 * provider's server unreachable, an expired or disabled account, wrong password, and so on.
 */
object Diagnose {

    /** Best-effort explanation without touching the network (safe on the main thread). */
    fun quick(context: Context, e: Throwable): String {
        (e as? XtreamApi.AccountException)?.let { return it.message ?: "Account problem." }
        val root = rootCause(e)
        return when {
            e is XtreamApi.HttpException -> http(e.code)
            e is XtreamApi.BadResponseException -> "The service sent back a web page instead of data. That usually means a block page, a maintenance page or a wrong address. Try again in a few minutes."
            !hasNetwork(context) -> "This device is not connected to any network. Check the Wi-Fi or the Ethernet cable."
            root is UnknownHostException -> "Can't find the service's server. The internet may be down, or your internet provider may be blocking it; a VPN or a different DNS often fixes that."
            isCertTrust(e) -> CERT_TRUST_MESSAGE
            hasCause<SSLException>(e) -> "Secure connection to the service failed. Check that the device's date and time are correct, then try again."
            root is SocketTimeoutException -> "The service's server is not answering. It may be down or overloaded, or your internet provider may be blocking it. Try again shortly."
            root is ConnectException -> "Can't connect to the service's server. It may be down, or your connection may be blocking it."
            e is XtreamApi.NetworkException -> "Network problem: ${root.message ?: "connection failed"}."
            else -> e.message ?: "Something went wrong."
        }
    }

    /**
     * Like [quick], but for network failures it also checks whether the internet itself works,
     * so "no internet" and "the provider is down" are told apart. Runs a short probe off the UI thread.
     */
    suspend fun explain(context: Context, e: Throwable): String {
        val verdict = explainInner(context, e)
        com.streamarc.tv.util.AppLog.w("Diagnose", "verdict: $verdict | error: ${chain(e)} | network: ${describeNetwork(context)}")
        return verdict
    }

    /** True for failures that a returning connection (or a corrected clock) can fix: worth retrying by itself. */
    fun isNetworkish(e: Throwable): Boolean {
        val root = rootCause(e)
        return e is XtreamApi.NetworkException || root is UnknownHostException || root is SocketTimeoutException ||
            root is ConnectException || hasCause<SSLException>(e) || isCertTrust(e)
    }

    private fun clockMessage(): String =
        "The box's date is wrong (it shows ${java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.US).format(java.util.Date())}), " +
            "so secure connections fail. Boxes set the date from the internet shortly after starting up; if it doesn't correct " +
            "itself, set it in the box's Settings under Date & time."

    private suspend fun explainInner(context: Context, e: Throwable): String {
        val root = rootCause(e)
        // Right after a restart the clock can be months behind until it is set from the internet.
        if (com.streamarc.tv.util.NetworkWatch.clockWrong() && hasNetwork(context) && isNetworkish(e)) return clockMessage()
        // A certificate the device doesn't trust is not a network problem: say so before probing the internet.
        if (isCertTrust(e)) return CERT_TRUST_MESSAGE
        val networkish = e is XtreamApi.NetworkException || root is UnknownHostException || root is SocketTimeoutException ||
            root is ConnectException || hasCause<SSLException>(e)
        if (!networkish) return quick(context, e)
        if (!hasNetwork(context)) return "This device is not connected to any network. Check the Wi-Fi or the Ethernet cable."
        val internet = withContext(Dispatchers.IO) { internetReachable() }
        com.streamarc.tv.util.AppLog.i("Diagnose", "internet probe: ${if (internet) "reachable" else "NOT reachable"}")
        return if (!internet) {
            "Connected to the network, but there is no internet access. Restart the router or check with your internet provider."
        } else when (root) {
            is UnknownHostException -> "The internet works, but the service's server can't be found. Your internet provider may be blocking it (a VPN or a different DNS such as 1.1.1.1 usually fixes that), or the service's address has changed."
            else -> if (hasCause<SSLException>(e)) "The internet works, but the secure connection to the service failed. Check the device's date and time, then try again." else "The internet works, but the service's server is not answering. It may be down or overloaded, or your internet provider may be blocking it. Try again in a few minutes, or try a VPN."
        }
    }

    private const val CERT_TRUST_MESSAGE =
        "This device doesn't trust the service's security certificate. Its built-in list of trusted certificates is out of date " +
            "(common on Android 6 and older), or the device's date and time are wrong. Check the date and time first; if they are right, " +
            "the device needs a newer Android version or a system update."

    private inline fun <reified T : Throwable> hasCause(e: Throwable): Boolean {
        var t: Throwable? = e
        var n = 0
        while (t != null && n++ < 10) { if (t is T) return true; t = if (t.cause === t) null else t.cause }
        return false
    }

    /** True when the chain contains a certificate-trust failure ("Trust anchor for certification path not found" and the like). */
    private fun isCertTrust(e: Throwable): Boolean {
        var t: Throwable? = e
        var n = 0
        while (t != null && n++ < 10) {
            if (t is java.security.cert.CertPathValidatorException || t is java.security.cert.CertificateException) return true
            t = if (t.cause === t) null else t.cause
        }
        return false
    }

    private fun http(code: Int): String = when (code) {
        401, 403 -> "The service refused the sign-in. Check the username and password, or ask your provider whether the account is active."
        404 -> "The service's address was not found (HTTP 404). The service may have moved."
        429, 458, 509 -> "Too many connections on this account at once (HTTP $code). Close the app on other devices and try again."
        in 500..599 -> "The service's server has a problem right now (HTTP $code). Try again in a few minutes."
        else -> "The service returned an error (HTTP $code)."
    }

    fun hasNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private val probeClient by lazy {
        com.streamarc.tv.util.Tls.withExtraRoots(OkHttpClient.Builder()).connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
    }

    /** True if a well-known public endpoint answers; false when the box has a network but no way out. */
    fun internetReachable(): Boolean {
        val urls = listOf("https://connectivitycheck.gstatic.com/generate_204", "https://www.cloudflare.com/cdn-cgi/trace")
        for (u in urls) {
            try {
                probeClient.newCall(Request.Builder().url(u).header("User-Agent", XtreamApi.USER_AGENT).build()).execute().use { r ->
                    if (r.code in 200..399) return true
                }
            } catch (_: Exception) {}
        }
        return false
    }

    /** "NetworkException: … <- UnknownHostException: …" for the log. */
    private val connectTarget = Regex("""([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,})/(\d{1,3}(?:\.\d{1,3}){3}):\d+""")

    /**
     * "server.example → 192.168.4.1" when a connection failed because the server's public name was answered with a
     * private (home network) address. That is a router or DNS filter blocking the server (it answers with its own
     * address), not the provider being down. Null for any other failure.
     */
    fun privateRedirect(e: Throwable): String? {
        var t: Throwable? = e
        var n = 0
        while (t != null && n++ < 10) {
            connectTarget.find(t.message ?: "")?.let { m ->
                val ip = m.groupValues[2]
                if (isPrivateIp(ip)) return "${m.groupValues[1]} → $ip"
            }
            t = if (t.cause === t) null else t.cause
        }
        return null
    }

    private fun isPrivateIp(ip: String): Boolean {
        val o = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (o.size != 4) return false
        return o[0] == 10 || o[0] == 127 || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && o[1] in 16..31) ||
            (o[0] == 169 && o[1] == 254) || o[0] == 0
    }

    fun chain(e: Throwable): String {
        val parts = ArrayList<String>()
        var t: Throwable? = e
        while (t != null && parts.size < 6) { parts.add("${t.javaClass.simpleName}: ${t.message}"); t = if (t.cause === t) null else t.cause }
        return parts.joinToString(" <- ")
    }

    /** Transports and flags of the active network, for the log. */
    fun describeNetwork(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "unknown"
        val n = cm.activeNetwork ?: return "no active network"
        val c = cm.getNetworkCapabilities(n) ?: return "no capabilities"
        val t = ArrayList<String>()
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) t.add("wifi")
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) t.add("ethernet")
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) t.add("cellular")
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) t.add("vpn")
        val flags = ArrayList<String>()
        if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) flags.add("internet")
        if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) flags.add("validated")
        if (android.os.Build.VERSION.SDK_INT >= 23 && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) flags.add("captive-portal")
        return "${t.joinToString("+").ifEmpty { "other" }} [${flags.joinToString(",")}]"
    }

    private fun rootCause(e: Throwable): Throwable {
        var t = e
        while (t.cause != null && t.cause !== t) t = t.cause!!
        return t
    }
}
