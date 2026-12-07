package dev.homedroid

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Message
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.widget.TextView

/**
 * Android 7.0 (API 24) to Android 16 (API 36) compatibility helpers, keeping targetSdk modern
 * while safely guarding every API added in API 25–36.
 */
object Compat {
    const val IMPORTANCE_LOW = 2
    const val IMPORTANCE_DEFAULT = 3
    const val IMPORTANCE_HIGH = 4

    @Volatile
    private var cachedLowRam: Boolean? = null

    fun isLowRamDevice(ctx: Context): Boolean {
        cachedLowRam?.let { return it }
        val mem = ActivityManager.MemoryInfo()
        val am = ctx.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        am?.getMemoryInfo(mem)
        val totalMb = mem.totalMem shr 20
        val low = LegacyProfileCore.isLowRam(totalMb) || am?.isLowRamDevice == true
        cachedLowRam = low
        return low
    }

    fun startForegroundService(ctx: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
        else ctx.startService(intent)
    }

    fun foregroundServicePendingIntent(ctx: Context, requestCode: Int, intent: Intent, flags: Int): PendingIntent =
        if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(ctx, requestCode, intent, flags)
        else PendingIntent.getService(ctx, requestCode, intent, flags)

    fun mutableFlag(): Int = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0

    @Suppress("DEPRECATION")
    fun notificationBuilder(
        ctx: Context,
        channelId: String,
        channelName: String,
        importance: Int = IMPORTANCE_LOW,
        silent: Boolean = false,
        description: String? = null,
    ): Notification.Builder {
        if (Build.VERSION.SDK_INT >= 26) {
            val channelImportance = when {
                importance >= IMPORTANCE_HIGH -> NotificationManager.IMPORTANCE_HIGH
                importance <= IMPORTANCE_LOW -> NotificationManager.IMPORTANCE_LOW
                else -> NotificationManager.IMPORTANCE_DEFAULT
            }
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel(channelId, channelName, channelImportance).apply {
                if (description != null) this.description = description
                if (silent) {
                    setSound(null, null)
                    enableVibration(false)
                }
            })
            return Notification.Builder(ctx, channelId)
        }
        return Notification.Builder(ctx).apply {
            setPriority(
                when {
                    importance >= IMPORTANCE_HIGH -> Notification.PRIORITY_HIGH
                    importance <= IMPORTANCE_LOW -> Notification.PRIORITY_LOW
                    else -> Notification.PRIORITY_DEFAULT
                }
            )
            if (silent) {
                setSound(null)
                setVibrate(null)
            }
        }
    }

    fun setTimeoutAfter(builder: Notification.Builder, timeoutMs: Long): Notification.Builder {
        if (Build.VERSION.SDK_INT >= 26) builder.setTimeoutAfter(timeoutMs)
        return builder
    }

    fun typeface(base: Typeface, weight: Int, italic: Boolean = false): Typeface {
        if (Build.VERSION.SDK_INT >= 28) return Typeface.create(base, weight, italic)
        val style = when {
            weight >= 600 && italic -> Typeface.BOLD_ITALIC
            weight >= 600 -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        if (base === Typeface.SANS_SERIF || base === Typeface.DEFAULT) {
            return when {
                weight <= 300 -> Typeface.create("sans-serif-light", if (italic) Typeface.ITALIC else Typeface.NORMAL)
                weight in 450..599 -> Typeface.create("sans-serif-medium", if (italic) Typeface.ITALIC else Typeface.NORMAL)
                else -> Typeface.create(base, style)
            }
        }
        return Typeface.create(base, style)
    }

    fun setHeading(view: View, heading: Boolean = true) {
        if (Build.VERSION.SDK_INT >= 28) view.isAccessibilityHeading = heading
    }

    fun setTooltip(view: View, text: CharSequence?) {
        if (Build.VERSION.SDK_INT >= 26 && view.tooltipText != text) view.tooltipText = text
    }

    fun disableAutofill(view: View) {
        if (Build.VERSION.SDK_INT >= 26) view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    fun setLineHeight(view: TextView, px: Int) {
        if (Build.VERSION.SDK_INT >= 28) {
            view.lineHeight = px
        } else {
            val fontHeight = view.paint.getFontMetricsInt(null)
            if (px > fontHeight) view.setLineSpacing((px - fontHeight).toFloat(), 1f)
        }
    }

    fun setShadowColor(view: View, color: Int) {
        if (Build.VERSION.SDK_INT >= 28) {
            view.outlineSpotShadowColor = color
            view.outlineAmbientShadowColor = color
        }
    }

    fun setAutoSizeText(view: TextView, minSp: Int, maxSp: Int, stepSp: Int, fallbackSp: Float) {
        if (Build.VERSION.SDK_INT >= 26) {
            view.setAutoSizeTextTypeUniformWithConfiguration(minSp, maxSp, stepSp, TypedValue.COMPLEX_UNIT_SP)
        } else {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fallbackSp)
        }
    }

    /** Returns safe display-cutout insets [left, top, right, bottom]; all zeroes on API < 28. */
    fun displayCutoutInsets(insets: WindowInsets): IntArray {
        if (Build.VERSION.SDK_INT >= 28) {
            val c = insets.displayCutout
            if (c != null) return intArrayOf(c.safeInsetLeft, c.safeInsetTop, c.safeInsetRight, c.safeInsetBottom)
        }
        return intArrayOf(0, 0, 0, 0)
    }

    fun animatorsEnabled(): Boolean =
        if (Build.VERSION.SDK_INT >= 26) ValueAnimator.areAnimatorsEnabled() else true

    fun lightNavBarFlag(): Int =
        if (Build.VERSION.SDK_INT >= 26) @Suppress("DEPRECATION") View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0

    fun deviceName(ctx: Context): String {
        val setting = if (Build.VERSION.SDK_INT >= 25) {
            runCatching { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        } else null
        return setting?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
    }

    @Suppress("DEPRECATION")
    fun setShowWhenLocked(activity: Activity, on: Boolean) {
        if (Build.VERSION.SDK_INT >= 27) activity.setShowWhenLocked(on)
        else if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
    }

    @Suppress("DEPRECATION")
    fun setTurnScreenOn(activity: Activity, on: Boolean) {
        if (Build.VERSION.SDK_INT >= 27) activity.setTurnScreenOn(on)
        else if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
    }

    @Suppress("DEPRECATION")
    fun requestDismissKeyguard(activity: Activity, then: () -> Unit) {
        val km = activity.getSystemService(KeyguardManager::class.java)
        if (km?.isKeyguardLocked != true) return then()
        if (Build.VERSION.SDK_INT >= 26) {
            km.requestDismissKeyguard(activity, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = then()
            })
        } else {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
            then()
        }
    }

    fun webViewMajorVersion(ctx: Context): Int? {
        if (Build.VERSION.SDK_INT >= 26) {
            return WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull()
        }
        val candidates = buildList {
            runCatching { Settings.Global.getString(ctx.contentResolver, "webview_provider") }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let(::add)
            add("com.android.chrome")
            add("com.google.android.webview")
            add("com.android.webview")
        }
        for (pkg in candidates.distinct()) {
            val ver = runCatching {
                ctx.packageManager.getPackageInfo(pkg, 0).versionName?.substringBefore('.')?.toIntOrNull()
            }.getOrNull()
            if (ver != null) return ver
        }
        return null
    }

    @Suppress("DEPRECATION")
    fun longVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    fun packageSigningFlags(forArchive: Boolean = false): Int = when {
        Build.VERSION.SDK_INT >= 28 && forArchive ->
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        Build.VERSION.SDK_INT >= 28 -> PackageManager.GET_SIGNING_CERTIFICATES
        else -> PackageManager.GET_SIGNATURES
    }

    @Suppress("DEPRECATION")
    fun signingCertStrings(info: PackageInfo): Set<String> {
        val signers = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners ?: info.signatures
        } else {
            info.signatures
        }
        return signers.orEmpty().map { it.toCharsString() }.toSet()
    }

    @Suppress("DEPRECATION")
    fun canRequestPackageInstalls(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) ctx.packageManager.canRequestPackageInstalls()
        else runCatching { Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1 }
            .getOrDefault(true)

    /** API 1+ replacement for Handler.postDelayed(Runnable, Object token, long delayMillis) (API 28). */
    @SuppressLint("NewApi")
    fun postDelayedWithToken(handler: Handler, runnable: Runnable, token: Any, delayMs: Long) {
        val msg = Message.obtain(handler, runnable)
        msg.obj = token
        handler.sendMessageDelayed(msg, delayMs)
    }
}
