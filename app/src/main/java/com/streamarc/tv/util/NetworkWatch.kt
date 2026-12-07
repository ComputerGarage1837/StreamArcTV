package com.streamarc.tv.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.streamarc.tv.BuildConfig

/**
 * Retries a screen by itself once the box is back online with a believable clock.
 *
 * Right after a box restarts, its network can take a minute or two to come up and its clock starts on an old date
 * until it is set from the internet (and secure connections fail until then). Screens that failed during that time
 * used to stay on their error until the box was restarted again.
 */
object NetworkWatch {
    private const val TAG = "Network"
    private const val FALLBACK_RETRY_MS = 20_000L

    /** True when the box's date is clearly in the past (before this app was built). */
    fun clockWrong(): Boolean = System.currentTimeMillis() < BuildConfig.BUILD_TIME - 24 * 3_600_000L

    private fun online(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= 23) {
            val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION") cm.activeNetworkInfo?.isConnected == true
        }
    } catch (_: Exception) { true }

    /**
     * Runs [retry] once, on the main thread, as soon as the network is back and the clock looks right, checking on
     * every network or clock change and every 20 seconds besides. Stops when it has run or when [activity] is destroyed.
     */
    fun retryWhenBack(activity: ComponentActivity, why: String, retry: () -> Unit) {
        val app = activity.applicationContext
        val main = Handler(Looper.getMainLooper())
        var done = false
        var callback: ConnectivityManager.NetworkCallback? = null
        var receiver: BroadcastReceiver? = null
        lateinit var tick: Runnable
        lateinit var observer: DefaultLifecycleObserver

        fun stop() {
            done = true
            main.removeCallbacks(tick)
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            callback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
            receiver?.let { try { app.unregisterReceiver(it) } catch (_: Exception) {} }
            activity.lifecycle.removeObserver(observer)
        }

        fun check(trigger: String) {
            main.post {
                if (done) return@post
                if (!online(app)) return@post
                if (clockWrong()) {
                    AppLog.i(TAG, "online ($trigger) but the box's clock is still wrong; waiting for it to be set")
                    return@post
                }
                AppLog.i(TAG, "back online ($trigger); retrying: $why")
                stop()
                retry()
            }
        }

        tick = Runnable { check("timer"); if (!done) main.postDelayed(tick, FALLBACK_RETRY_MS) }
        observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { if (!done) stop() }
        }
        activity.lifecycle.addObserver(observer)

        try {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = check("network up")
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) check("network ready")
                }
            }
            if (Build.VERSION.SDK_INT >= 24) cm.registerDefaultNetworkCallback(cb)
            else cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
            callback = cb
        } catch (e: Exception) {
            AppLog.w(TAG, "network callback unavailable: ${e.message}")
        }
        try {
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) = check("clock set")
            }
            androidx.core.content.ContextCompat.registerReceiver(app, r, IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        } catch (e: Exception) {
            AppLog.w(TAG, "clock watch unavailable: ${e.message}")
        }
        AppLog.i(TAG, "waiting for the connection${if (clockWrong()) " and the clock" else ""} to retry: $why")
        main.postDelayed(tick, FALLBACK_RETRY_MS)
    }
}
