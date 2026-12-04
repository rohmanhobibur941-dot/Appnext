package com.jubahir.arrowroute

import android.app.Activity
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.appnext.ads.fullscreen.RewardedVideo
import com.appnext.ads.interstitial.Interstitial
import com.appnext.base.Appnext
import com.appnext.core.AppnextAdCreativeType
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.RequestConfiguration
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener
import com.startapp.sdk.adsbase.adlisteners.AdEventListener
import com.unity3d.ads.IUnityAdsInitializationListener
import com.unity3d.ads.IUnityAdsLoadListener
import com.unity3d.ads.IUnityAdsShowListener
import com.unity3d.ads.UnityAds
import com.unity3d.ads.UnityAdsShowOptions
import kotlin.math.min

/**
 * Ad settings for all 4 networks: AdMob, Unity Ads, Appnext, and Start.io.
 * Never click your own live ads.
 */
object AdIds {
    // AdMob
    const val ADMOB_INTERSTITIAL = "ca-app-pub-5693977305113658/8949463213"
    const val ADMOB_REWARDED = "ca-app-pub-5693977305113658/5380260008"
    val ADMOB_TEST_DEVICE_IDS: List<String> = emptyList()

    // Unity Ads
    const val UNITY_GAME_ID = "800005010"
    const val UNITY_REWARDED = "Rewarded_Android"
    const val UNITY_INTERSTITIAL = "Interstitial_Android"
    const val UNITY_TEST_MODE = false

    // Appnext
    const val APPNEXT_PLACEMENT_ID = "68c702ac-c175-4a74-aa59-b3c17809834c"

    // Start.io
    const val STARTIO_APP_ID = "211886323"

    /** How long a tapped ad button waits for an ad to load (slow internet) before giving up. */
    const val WAIT_MS = 10_000L
}

private enum class AdNetwork {
    ADMOB, UNITY, APPNEXT, STARTIO
}

/**
 * 4-Network Ad Mediation (Waterfall + Round-Robin Rotation):
 *  - Order: AdMob -> Unity -> Appnext -> Start.io -> repeat.
 *  - On each ad request, starts from the current rotation pointer:
 *      1st ad starts at AdMob; if AdMob fails -> Unity -> Appnext -> Start.io.
 *      Once an ad is shown (e.g. AdMob), the next request starts at the next network (Unity),
 *      then Appnext, then Start.io, then wraps back to AdMob.
 *  - No Android system Toast is ever shown; failures trigger onUnavailable() so the game's
 *    custom "Ad not ready" toast is displayed.
 */
class AdManager(private val activity: Activity) {
    /** True while a full-screen ad is open; the app covers itself with black so no app UI peeks out
     *  behind the ad's status bar area. */
    var adShowing by mutableStateOf(false)
        private set

    private var admobError = ""
    private var unityError = ""
    private var appnextError = ""
    private var startioError = ""

    /** Last problem of each network. Tap the "Ad not ready" message in the game to see it. */
    val lastError: String
        get() = listOf(admobError, unityError, appnextError, startioError)
            .filter { it.isNotEmpty() }
            .joinToString("\n")

    private val handler = Handler(Looper.getMainLooper())
    private val networks = listOf(AdNetwork.ADMOB, AdNetwork.UNITY, AdNetwork.APPNEXT, AdNetwork.STARTIO)

    // Round-robin starting index (rotates after every successfully shown ad)
    private var nextRewardedStartIdx = 0
    private var nextInterstitialStartIdx = 0

    // ---- AdMob state
    private var admobInitStarted = false
    private var admobReady = false
    private var admobRewarded: RewardedAd? = null
    private var admobInterstitial: InterstitialAd? = null
    private var admobRewardedLoading = false
    private var admobInterstitialLoading = false
    private var admobRewardedFails = 0
    private var admobInterstitialFails = 0

    // ---- Unity state
    private var unityInitStarted = false
    private var unityReady = false
    private var unityRewardedReady = false
    private var unityInterstitialReady = false
    private var unityRewardedLoading = false
    private var unityInterstitialLoading = false
    private var unityRewardedFails = 0
    private var unityInterstitialFails = 0

    // ---- Appnext state
    private var appnextReady = false
    private var appnextRewarded: RewardedVideo? = null
    private var appnextRewardedReady = false
    private var appnextRewardedLoading = false
    private var appnextRewardedFails = 0
    private var appnextInterstitial: Interstitial? = null
    private var appnextInterstitialReady = false
    private var appnextInterstitialLoading = false
    private var appnextInterstitialFails = 0

    // ---- Start.io state
    private var startioReady = false
    private var startioRewarded: StartAppAd? = null
    private var startioRewardedReady = false
    private var startioRewardedLoading = false
    private var startioRewardedFails = 0
    private var startioInterstitial: StartAppAd? = null
    private var startioInterstitialReady = false
    private var startioInterstitialLoading = false
    private var startioInterstitialFails = 0

    private var lastInterstitialAt = 0L

    // Pending rewarded request when no network has an ad loaded yet
    private var pendingReward: (() -> Unit)? = null
    private var pendingUnavailable: (() -> Unit)? = null
    private var pendingWait: ((Boolean) -> Unit)? = null
    private var waitAdmobFailed = false
    private var waitUnityFailed = false
    private var waitAppnextFailed = false
    private var waitStartioFailed = false
    private val timeout = Runnable { finishPending() }

    /** Wait before the next automatic retry: 8s, 16s, 32s, then 60s. Gives up after 6 failed tries. */
    private fun retryDelay(fails: Int): Long = min(60_000L, 8_000L shl min(fails - 1, 3))

    /** Starts all 4 SDKs (once) and preloads ads in the background. */
    fun loadAll() {
        if (admobRewardedFails >= 6) admobRewardedFails = 0
        if (admobInterstitialFails >= 6) admobInterstitialFails = 0
        if (unityRewardedFails >= 6) unityRewardedFails = 0
        if (unityInterstitialFails >= 6) unityInterstitialFails = 0
        if (appnextRewardedFails >= 6) appnextRewardedFails = 0
        if (appnextInterstitialFails >= 6) appnextInterstitialFails = 0
        if (startioRewardedFails >= 6) startioRewardedFails = 0
        if (startioInterstitialFails >= 6) startioInterstitialFails = 0

        initAdmob()
        initUnity()
        initAppnext()
        initStartIo()
        fillRewarded()
        fillInterstitial()
    }

    // =========================================================== init

    private fun initAdmob() {
        if (admobReady || admobInitStarted) return
        admobInitStarted = true
        if (AdIds.ADMOB_TEST_DEVICE_IDS.isNotEmpty()) {
            MobileAds.setRequestConfiguration(
                RequestConfiguration.Builder().setTestDeviceIds(AdIds.ADMOB_TEST_DEVICE_IDS).build()
            )
        }
        MobileAds.initialize(activity) {
            activity.runOnUiThread {
                admobReady = true
                fillRewarded()
                fillInterstitial()
                if (pendingReward != null) loadAdmobRewarded()
            }
        }
    }

    private fun initUnity() {
        if (unityReady || unityInitStarted) return
        unityInitStarted = true
        UnityAds.initialize(
            activity.applicationContext,
            AdIds.UNITY_GAME_ID,
            AdIds.UNITY_TEST_MODE,
            object : IUnityAdsInitializationListener {
                override fun onInitializationComplete() {
                    activity.runOnUiThread {
                        unityReady = true
                        fillRewarded()
                        fillInterstitial()
                        if (pendingReward != null) loadUnityRewarded()
                    }
                }

                override fun onInitializationFailed(error: UnityAds.UnityAdsInitializationError?, message: String?) {
                    activity.runOnUiThread {
                        unityInitStarted = false
                        unityError = "Unity init: $error - $message"
                        waitUnityFailed = true
                        checkPendingFailed()
                    }
                }
            }
        )
    }

    private fun initAppnext() {
        if (appnextReady) return
        try {
            Appnext.init(activity.applicationContext)
            appnextReady = true
        } catch (t: Throwable) {
            appnextError = "Appnext init: ${t.message}"
        }
    }

    private fun initStartIo() {
        if (startioReady) return
        try {
            StartAppSDK.initParams(activity, AdIds.STARTIO_APP_ID)
                .setReturnAdsEnabled(false)
                .init()
            startioReady = true
        } catch (t: Throwable) {
            startioError = "Start.io init: ${t.message}"
        }
    }

    // =========================================================== preload helpers

    private fun rotatedOrder(startIdx: Int): List<AdNetwork> {
        return List(networks.size) { offset -> networks[(startIdx + offset) % networks.size] }
    }

    private fun isRewardedReady(network: AdNetwork): Boolean = when (network) {
        AdNetwork.ADMOB -> admobReady && admobRewarded != null
        AdNetwork.UNITY -> unityReady && unityRewardedReady
        AdNetwork.APPNEXT -> appnextReady && appnextRewardedReady && appnextRewarded != null
        AdNetwork.STARTIO -> startioReady && startioRewardedReady && startioRewarded != null
    }

    private fun isInterstitialReady(network: AdNetwork): Boolean = when (network) {
        AdNetwork.ADMOB -> admobReady && admobInterstitial != null
        AdNetwork.UNITY -> unityReady && unityInterstitialReady
        AdNetwork.APPNEXT -> appnextReady && appnextInterstitialReady && appnextInterstitial != null
        AdNetwork.STARTIO -> startioReady && startioInterstitialReady && startioInterstitial != null
    }

    private fun loadRewardedFor(network: AdNetwork) {
        when (network) {
            AdNetwork.ADMOB -> loadAdmobRewarded()
            AdNetwork.UNITY -> loadUnityRewarded()
            AdNetwork.APPNEXT -> loadAppnextRewarded()
            AdNetwork.STARTIO -> loadStartIoRewarded()
        }
    }

    private fun loadInterstitialFor(network: AdNetwork) {
        when (network) {
            AdNetwork.ADMOB -> loadAdmobInterstitial()
            AdNetwork.UNITY -> loadUnityInterstitial()
            AdNetwork.APPNEXT -> loadAppnextInterstitial()
            AdNetwork.STARTIO -> loadStartIoInterstitial()
        }
    }

    /** Preloads the preferred next network (and fallback if needed). */
    private fun fillRewarded() {
        val preferred = networks[nextRewardedStartIdx]
        if (!isRewardedReady(preferred)) {
            loadRewardedFor(preferred)
        }
        // Also ensure at least one fallback is warm if preferred isn't ready
        if (!isRewardedReady(preferred)) {
            val nextFallback = networks[(nextRewardedStartIdx + 1) % networks.size]
            if (!isRewardedReady(nextFallback)) loadRewardedFor(nextFallback)
        }
    }

    private fun fillInterstitial() {
        val preferred = networks[nextInterstitialStartIdx]
        if (!isInterstitialReady(preferred)) {
            loadInterstitialFor(preferred)
        }
        if (!isInterstitialReady(preferred)) {
            val nextFallback = networks[(nextInterstitialStartIdx + 1) % networks.size]
            if (!isInterstitialReady(nextFallback)) loadInterstitialFor(nextFallback)
        }
    }

    private fun triggerNextRewardedFallback(failed: AdNetwork) {
        val idx = networks.indexOf(failed)
        val next = networks[(idx + 1) % networks.size]
        if (!isRewardedReady(next)) loadRewardedFor(next)
    }

    private fun triggerNextInterstitialFallback(failed: AdNetwork) {
        val idx = networks.indexOf(failed)
        val next = networks[(idx + 1) % networks.size]
        if (!isInterstitialReady(next)) loadInterstitialFor(next)
    }

    // =========================================================== AdMob loading

    private fun loadAdmobRewarded() {
        if (!admobReady || admobRewarded != null || admobRewardedLoading) return
        admobRewardedLoading = true
        RewardedAd.load(activity, AdIds.ADMOB_REWARDED, AdRequest.Builder().build(), object : RewardedAdLoadCallback() {
            override fun onAdLoaded(ad: RewardedAd) {
                activity.runOnUiThread {
                    admobRewarded = ad
                    admobRewardedLoading = false
                    admobRewardedFails = 0
                    servePending()
                }
            }

            override fun onAdFailedToLoad(error: LoadAdError) {
                activity.runOnUiThread {
                    admobRewarded = null
                    admobRewardedLoading = false
                    admobRewardedFails++
                    admobError = "AdMob rewarded: code ${error.code} - ${error.message}"
                    waitAdmobFailed = true
                    triggerNextRewardedFallback(AdNetwork.ADMOB)
                    checkPendingFailed()
                    if (admobRewardedFails < 6) {
                        handler.postDelayed({ loadAdmobRewarded() }, retryDelay(admobRewardedFails))
                    }
                }
            }
        })
    }

    private fun loadAdmobInterstitial() {
        if (!admobReady || admobInterstitial != null || admobInterstitialLoading) return
        admobInterstitialLoading = true
        InterstitialAd.load(activity, AdIds.ADMOB_INTERSTITIAL, AdRequest.Builder().build(), object : InterstitialAdLoadCallback() {
            override fun onAdLoaded(ad: InterstitialAd) {
                activity.runOnUiThread {
                    admobInterstitial = ad
                    admobInterstitialLoading = false
                    admobInterstitialFails = 0
                }
            }

            override fun onAdFailedToLoad(error: LoadAdError) {
                activity.runOnUiThread {
                    admobInterstitial = null
                    admobInterstitialLoading = false
                    admobInterstitialFails++
                    admobError = "AdMob interstitial: code ${error.code} - ${error.message}"
                    triggerNextInterstitialFallback(AdNetwork.ADMOB)
                    if (admobInterstitialFails < 6) {
                        handler.postDelayed({ loadAdmobInterstitial() }, retryDelay(admobInterstitialFails))
                    }
                }
            }
        })
    }

    // =========================================================== Unity loading

    private fun loadUnityRewarded() {
        if (!unityReady || unityRewardedReady || unityRewardedLoading) return
        unityRewardedLoading = true
        UnityAds.load(AdIds.UNITY_REWARDED, object : IUnityAdsLoadListener {
            override fun onUnityAdsAdLoaded(placementId: String?) {
                activity.runOnUiThread {
                    unityRewardedReady = true
                    unityRewardedLoading = false
                    unityRewardedFails = 0
                    servePending()
                }
            }

            override fun onUnityAdsFailedToLoad(placementId: String?, error: UnityAds.UnityAdsLoadError?, message: String?) {
                activity.runOnUiThread {
                    unityRewardedReady = false
                    unityRewardedLoading = false
                    unityRewardedFails++
                    unityError = "Unity rewarded: $error - $message"
                    waitUnityFailed = true
                    triggerNextRewardedFallback(AdNetwork.UNITY)
                    checkPendingFailed()
                    if (unityRewardedFails < 6) {
                        handler.postDelayed({ loadUnityRewarded() }, retryDelay(unityRewardedFails))
                    }
                }
            }
        })
    }

    private fun loadUnityInterstitial() {
        if (!unityReady || unityInterstitialReady || unityInterstitialLoading) return
        unityInterstitialLoading = true
        UnityAds.load(AdIds.UNITY_INTERSTITIAL, object : IUnityAdsLoadListener {
            override fun onUnityAdsAdLoaded(placementId: String?) {
                activity.runOnUiThread {
                    unityInterstitialReady = true
                    unityInterstitialLoading = false
                    unityInterstitialFails = 0
                }
            }

            override fun onUnityAdsFailedToLoad(placementId: String?, error: UnityAds.UnityAdsLoadError?, message: String?) {
                activity.runOnUiThread {
                    unityInterstitialReady = false
                    unityInterstitialLoading = false
                    unityInterstitialFails++
                    unityError = "Unity interstitial: $error - $message"
                    triggerNextInterstitialFallback(AdNetwork.UNITY)
                    if (unityInterstitialFails < 6) {
                        handler.postDelayed({ loadUnityInterstitial() }, retryDelay(unityInterstitialFails))
                    }
                }
            }
        })
    }

    // =========================================================== Appnext loading

    private fun loadAppnextRewarded() {
        if (!appnextReady || appnextRewardedReady || appnextRewardedLoading) return
        appnextRewardedLoading = true
        try {
            val ad = RewardedVideo(activity, AdIds.APPNEXT_PLACEMENT_ID)
            ad.setOnAdLoadedCallback { _: String?, _: AppnextAdCreativeType? ->
                activity.runOnUiThread {
                    appnextRewarded = ad
                    appnextRewardedReady = true
                    appnextRewardedLoading = false
                    appnextRewardedFails = 0
                    servePending()
                }
            }
            ad.setOnAdErrorCallback { err ->
                activity.runOnUiThread {
                    appnextRewarded = null
                    appnextRewardedReady = false
                    appnextRewardedLoading = false
                    appnextRewardedFails++
                    appnextError = "Appnext rewarded: $err"
                    waitAppnextFailed = true
                    triggerNextRewardedFallback(AdNetwork.APPNEXT)
                    checkPendingFailed()
                    if (appnextRewardedFails < 6) {
                        handler.postDelayed({ loadAppnextRewarded() }, retryDelay(appnextRewardedFails))
                    }
                }
            }
            ad.loadAd()
        } catch (t: Throwable) {
            appnextRewardedLoading = false
            appnextRewardedFails++
            appnextError = "Appnext rewarded: ${t.message}"
            waitAppnextFailed = true
            triggerNextRewardedFallback(AdNetwork.APPNEXT)
            checkPendingFailed()
        }
    }

    private fun loadAppnextInterstitial() {
        if (!appnextReady || appnextInterstitialReady || appnextInterstitialLoading) return
        appnextInterstitialLoading = true
        try {
            val ad = Interstitial(activity, AdIds.APPNEXT_PLACEMENT_ID)
            ad.setOnAdLoadedCallback { _: String?, _: AppnextAdCreativeType? ->
                activity.runOnUiThread {
                    appnextInterstitial = ad
                    appnextInterstitialReady = true
                    appnextInterstitialLoading = false
                    appnextInterstitialFails = 0
                }
            }
            ad.setOnAdErrorCallback { err ->
                activity.runOnUiThread {
                    appnextInterstitial = null
                    appnextInterstitialReady = false
                    appnextInterstitialLoading = false
                    appnextInterstitialFails++
                    appnextError = "Appnext interstitial: $err"
                    triggerNextInterstitialFallback(AdNetwork.APPNEXT)
                    if (appnextInterstitialFails < 6) {
                        handler.postDelayed({ loadAppnextInterstitial() }, retryDelay(appnextInterstitialFails))
                    }
                }
            }
            ad.loadAd()
        } catch (t: Throwable) {
            appnextInterstitialLoading = false
            appnextInterstitialFails++
            appnextError = "Appnext interstitial: ${t.message}"
            triggerNextInterstitialFallback(AdNetwork.APPNEXT)
        }
    }

    // =========================================================== Start.io loading

    private fun loadStartIoRewarded() {
        if (!startioReady || startioRewardedReady || startioRewardedLoading) return
        startioRewardedLoading = true
        try {
            val ad = StartAppAd(activity)
            ad.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, object : AdEventListener {
                override fun onReceiveAd(loadedAd: Ad) {
                    activity.runOnUiThread {
                        startioRewarded = ad
                        startioRewardedReady = true
                        startioRewardedLoading = false
                        startioRewardedFails = 0
                        servePending()
                    }
                }

                override fun onFailedToReceiveAd(failedAd: Ad?) {
                    activity.runOnUiThread {
                        startioRewarded = null
                        startioRewardedReady = false
                        startioRewardedLoading = false
                        startioRewardedFails++
                        startioError = "Start.io rewarded: ${failedAd?.errorMessage ?: "No fill"}"
                        waitStartioFailed = true
                        triggerNextRewardedFallback(AdNetwork.STARTIO)
                        checkPendingFailed()
                        if (startioRewardedFails < 6) {
                            handler.postDelayed({ loadStartIoRewarded() }, retryDelay(startioRewardedFails))
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            startioRewardedLoading = false
            startioRewardedFails++
            startioError = "Start.io rewarded: ${t.message}"
            waitStartioFailed = true
            triggerNextRewardedFallback(AdNetwork.STARTIO)
            checkPendingFailed()
        }
    }

    private fun loadStartIoInterstitial() {
        if (!startioReady || startioInterstitialReady || startioInterstitialLoading) return
        startioInterstitialLoading = true
        try {
            val ad = StartAppAd(activity)
            ad.loadAd(StartAppAd.AdMode.AUTOMATIC, object : AdEventListener {
                override fun onReceiveAd(loadedAd: Ad) {
                    activity.runOnUiThread {
                        startioInterstitial = ad
                        startioInterstitialReady = true
                        startioInterstitialLoading = false
                        startioInterstitialFails = 0
                    }
                }

                override fun onFailedToReceiveAd(failedAd: Ad?) {
                    activity.runOnUiThread {
                        startioInterstitial = null
                        startioInterstitialReady = false
                        startioInterstitialLoading = false
                        startioInterstitialFails++
                        startioError = "Start.io interstitial: ${failedAd?.errorMessage ?: "No fill"}"
                        triggerNextInterstitialFallback(AdNetwork.STARTIO)
                        if (startioInterstitialFails < 6) {
                            handler.postDelayed({ loadStartIoInterstitial() }, retryDelay(startioInterstitialFails))
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            startioInterstitialLoading = false
            startioInterstitialFails++
            startioError = "Start.io interstitial: ${t.message}"
            triggerNextInterstitialFallback(AdNetwork.STARTIO)
        }
    }

    // =========================================================== waiting for a rewarded ad

    private fun clearPending() {
        handler.removeCallbacks(timeout)
        pendingReward = null
        pendingUnavailable = null
        pendingWait = null
    }

    /** Gives up the waiting request (timed out, or all 4 networks failed). */
    private fun finishPending() {
        val u = pendingUnavailable
        val w = pendingWait
        clearPending()
        w?.invoke(false)
        u?.invoke()
    }

    private fun checkPendingFailed() {
        if (pendingReward != null && waitAdmobFailed && waitUnityFailed && waitAppnextFailed && waitStartioFailed) {
            finishPending()
        }
    }

    /** An ad just arrived: if a rewarded request is waiting, show it now. */
    private fun servePending() {
        val r = pendingReward
        val u = pendingUnavailable
        val w = pendingWait
        if (r == null || u == null) return
        clearPending()
        w?.invoke(false)
        showRewarded(r, u)
    }

    // =========================================================== show: rewarded

    /**
     * Shows a rewarded ad following the rotated waterfall order:
     *   AdMob -> Unity -> Appnext -> Start.io -> repeat.
     * Whenever a network shows an ad, the next call starts from the following network in the cycle.
     * If none is loaded yet, all 4 networks are requested and the first ad that arrives is shown;
     * if all fail or time out, onUnavailable() triggers the game's custom toast.
     */
    fun showRewarded(onReward: () -> Unit, onUnavailable: () -> Unit, onWait: (Boolean) -> Unit = {}) {
        val order = rotatedOrder(nextRewardedStartIdx)
        if (tryShowRewardedFromList(order, 0, onReward, onUnavailable)) {
            return
        }
        if (pendingReward != null) return   // already waiting for one
        pendingReward = onReward
        pendingUnavailable = onUnavailable
        pendingWait = onWait
        waitAdmobFailed = false
        waitUnityFailed = false
        waitAppnextFailed = false
        waitStartioFailed = false
        onWait(true)
        handler.postDelayed(timeout, AdIds.WAIT_MS)
        loadAll()
        loadAdmobRewarded()
        loadUnityRewarded()
        loadAppnextRewarded()
        loadStartIoRewarded()
    }

    private fun tryShowRewardedFromList(
        order: List<AdNetwork>,
        index: Int,
        onReward: () -> Unit,
        onUnavailable: () -> Unit
    ): Boolean {
        for (i in index until order.size) {
            val network = order[i]
            if (!isRewardedReady(network)) continue
            val onShowFailed = {
                if (!tryShowRewardedFromList(order, i + 1, onReward, onUnavailable)) {
                    onUnavailable()
                }
            }
            when (network) {
                AdNetwork.ADMOB -> {
                    val ad = admobRewarded ?: continue
                    showAdmobRewarded(ad, onReward, onShowFailed)
                    return true
                }
                AdNetwork.UNITY -> {
                    showUnityRewarded(onReward, onShowFailed)
                    return true
                }
                AdNetwork.APPNEXT -> {
                    val ad = appnextRewarded ?: continue
                    showAppnextRewarded(ad, onReward, onShowFailed)
                    return true
                }
                AdNetwork.STARTIO -> {
                    val ad = startioRewarded ?: continue
                    showStartIoRewarded(ad, onReward, onShowFailed)
                    return true
                }
            }
        }
        return false
    }

    private fun advanceRewardedRotation(shown: AdNetwork) {
        nextRewardedStartIdx = (networks.indexOf(shown) + 1) % networks.size
    }

    private fun showAdmobRewarded(ad: RewardedAd, onReward: () -> Unit, onShowFailed: () -> Unit) {
        admobRewarded = null
        var earned = false
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                adShowing = false
                advanceRewardedRotation(AdNetwork.ADMOB)
                fillRewarded()
                if (earned) onReward()
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                adShowing = false
                admobError = "AdMob rewarded show: ${error.code} - ${error.message}"
                fillRewarded()
                onShowFailed()
            }
        }
        adShowing = true
        ad.show(activity) { earned = true }
    }

    private fun showUnityRewarded(onReward: () -> Unit, onShowFailed: () -> Unit) {
        unityRewardedReady = false
        adShowing = true
        UnityAds.show(activity, AdIds.UNITY_REWARDED, UnityAdsShowOptions(), object : IUnityAdsShowListener {
            override fun onUnityAdsShowFailure(placementId: String?, error: UnityAds.UnityAdsShowError?, message: String?) {
                activity.runOnUiThread {
                    adShowing = false
                    unityError = "Unity rewarded show: $error - $message"
                    fillRewarded()
                    onShowFailed()
                }
            }

            override fun onUnityAdsShowStart(placementId: String?) {}
            override fun onUnityAdsShowClick(placementId: String?) {}

            override fun onUnityAdsShowComplete(placementId: String?, state: UnityAds.UnityAdsShowCompletionState?) {
                activity.runOnUiThread {
                    adShowing = false
                    advanceRewardedRotation(AdNetwork.UNITY)
                    fillRewarded()
                    if (state == UnityAds.UnityAdsShowCompletionState.COMPLETED) onReward()
                }
            }
        })
    }

    private fun showAppnextRewarded(ad: RewardedVideo, onReward: () -> Unit, onShowFailed: () -> Unit) {
        appnextRewarded = null
        appnextRewardedReady = false
        var earned = false
        var finished = false
        ad.setOnVideoEndedCallback {
            earned = true
        }
        ad.setOnAdClosedCallback {
            activity.runOnUiThread {
                if (finished) return@runOnUiThread
                finished = true
                adShowing = false
                advanceRewardedRotation(AdNetwork.APPNEXT)
                fillRewarded()
                if (earned) onReward()
            }
        }
        ad.setOnAdErrorCallback { err ->
            activity.runOnUiThread {
                if (finished) return@runOnUiThread
                finished = true
                adShowing = false
                appnextError = "Appnext rewarded show: $err"
                fillRewarded()
                onShowFailed()
            }
        }
        adShowing = true
        try {
            ad.showAd()
        } catch (t: Throwable) {
            finished = true
            adShowing = false
            appnextError = "Appnext rewarded show: ${t.message}"
            fillRewarded()
            onShowFailed()
        }
    }

    private fun showStartIoRewarded(ad: StartAppAd, onReward: () -> Unit, onShowFailed: () -> Unit) {
        startioRewarded = null
        startioRewardedReady = false
        var earned = false
        ad.setVideoListener {
            earned = true
        }
        adShowing = true
        val shown = ad.showAd(object : AdDisplayListener {
            override fun adHidden(hiddenAd: Ad) {
                activity.runOnUiThread {
                    adShowing = false
                    advanceRewardedRotation(AdNetwork.STARTIO)
                    fillRewarded()
                    if (earned) onReward()
                }
            }

            override fun adDisplayed(displayedAd: Ad) {}
            override fun adClicked(clickedAd: Ad) {}

            override fun adNotDisplayed(notDisplayedAd: Ad) {
                activity.runOnUiThread {
                    adShowing = false
                    startioError = "Start.io rewarded show: ${notDisplayedAd.errorMessage ?: "Not displayed"}"
                    fillRewarded()
                    onShowFailed()
                }
            }
        })
        if (!shown) {
            adShowing = false
            startioError = "Start.io rewarded show: failed"
            fillRewarded()
            onShowFailed()
        }
    }

    // =========================================================== show: interstitial

    /**
     * Shows an interstitial following the same rotated waterfall order
     * (AdMob -> Unity -> Appnext -> Start.io -> repeat) if one is ready and
     * at least 60 seconds have passed since the last interstitial. Always calls onDone.
     */
    fun showInterstitial(onDone: () -> Unit) {
        val now = System.currentTimeMillis()
        if (now - lastInterstitialAt < 60_000L) {
            fillInterstitial()
            onDone()
            return
        }
        val order = rotatedOrder(nextInterstitialStartIdx)
        if (!tryShowInterstitialFromList(order, 0, now, onDone)) {
            loadAll()
            onDone()
        }
    }

    private fun tryShowInterstitialFromList(
        order: List<AdNetwork>,
        index: Int,
        now: Long,
        onDone: () -> Unit
    ): Boolean {
        for (i in index until order.size) {
            val network = order[i]
            if (!isInterstitialReady(network)) continue
            val onShowFailed = {
                if (!tryShowInterstitialFromList(order, i + 1, now, onDone)) {
                    onDone()
                }
            }
            when (network) {
                AdNetwork.ADMOB -> {
                    val ad = admobInterstitial ?: continue
                    lastInterstitialAt = now
                    showAdmobInterstitial(ad, onDone, onShowFailed)
                    return true
                }
                AdNetwork.UNITY -> {
                    lastInterstitialAt = now
                    showUnityInterstitial(onDone, onShowFailed)
                    return true
                }
                AdNetwork.APPNEXT -> {
                    val ad = appnextInterstitial ?: continue
                    lastInterstitialAt = now
                    showAppnextInterstitial(ad, onDone, onShowFailed)
                    return true
                }
                AdNetwork.STARTIO -> {
                    val ad = startioInterstitial ?: continue
                    lastInterstitialAt = now
                    showStartIoInterstitial(ad, onDone, onShowFailed)
                    return true
                }
            }
        }
        return false
    }

    private fun advanceInterstitialRotation(shown: AdNetwork) {
        nextInterstitialStartIdx = (networks.indexOf(shown) + 1) % networks.size
    }

    private fun showAdmobInterstitial(ad: InterstitialAd, onDone: () -> Unit, onShowFailed: () -> Unit) {
        admobInterstitial = null
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                adShowing = false
                advanceInterstitialRotation(AdNetwork.ADMOB)
                fillInterstitial()
                onDone()
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                adShowing = false
                admobError = "AdMob interstitial show: ${error.code} - ${error.message}"
                fillInterstitial()
                onShowFailed()
            }
        }
        adShowing = true
        ad.show(activity)
    }

    private fun showUnityInterstitial(onDone: () -> Unit, onShowFailed: () -> Unit) {
        unityInterstitialReady = false
        adShowing = true
        UnityAds.show(activity, AdIds.UNITY_INTERSTITIAL, UnityAdsShowOptions(), object : IUnityAdsShowListener {
            override fun onUnityAdsShowFailure(placementId: String?, error: UnityAds.UnityAdsShowError?, message: String?) {
                activity.runOnUiThread {
                    adShowing = false
                    unityError = "Unity interstitial show: $error - $message"
                    fillInterstitial()
                    onShowFailed()
                }
            }

            override fun onUnityAdsShowStart(placementId: String?) {}
            override fun onUnityAdsShowClick(placementId: String?) {}

            override fun onUnityAdsShowComplete(placementId: String?, state: UnityAds.UnityAdsShowCompletionState?) {
                activity.runOnUiThread {
                    adShowing = false
                    advanceInterstitialRotation(AdNetwork.UNITY)
                    fillInterstitial()
                    onDone()
                }
            }
        })
    }

    private fun showAppnextInterstitial(ad: Interstitial, onDone: () -> Unit, onShowFailed: () -> Unit) {
        appnextInterstitial = null
        appnextInterstitialReady = false
        var finished = false
        ad.setOnAdClosedCallback {
            activity.runOnUiThread {
                if (finished) return@runOnUiThread
                finished = true
                adShowing = false
                advanceInterstitialRotation(AdNetwork.APPNEXT)
                fillInterstitial()
                onDone()
            }
        }
        ad.setOnAdErrorCallback { err ->
            activity.runOnUiThread {
                if (finished) return@runOnUiThread
                finished = true
                adShowing = false
                appnextError = "Appnext interstitial show: $err"
                fillInterstitial()
                onShowFailed()
            }
        }
        adShowing = true
        try {
            ad.showAd()
        } catch (t: Throwable) {
            finished = true
            adShowing = false
            appnextError = "Appnext interstitial show: ${t.message}"
            fillInterstitial()
            onShowFailed()
        }
    }

    private fun showStartIoInterstitial(ad: StartAppAd, onDone: () -> Unit, onShowFailed: () -> Unit) {
        startioInterstitial = null
        startioInterstitialReady = false
        adShowing = true
        val shown = ad.showAd(object : AdDisplayListener {
            override fun adHidden(hiddenAd: Ad) {
                activity.runOnUiThread {
                    adShowing = false
                    advanceInterstitialRotation(AdNetwork.STARTIO)
                    fillInterstitial()
                    onDone()
                }
            }

            override fun adDisplayed(displayedAd: Ad) {}
            override fun adClicked(clickedAd: Ad) {}

            override fun adNotDisplayed(notDisplayedAd: Ad) {
                activity.runOnUiThread {
                    adShowing = false
                    startioError = "Start.io interstitial show: ${notDisplayedAd.errorMessage ?: "Not displayed"}"
                    fillInterstitial()
                    onShowFailed()
                }
            }
        })
        if (!shown) {
            adShowing = false
            startioError = "Start.io interstitial show: failed"
            fillInterstitial()
            onShowFailed()
        }
    }
}
