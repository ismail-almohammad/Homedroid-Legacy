package dev.homedroid

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Brings the server back after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        val boot = action in BOOT_ACTIONS
        if (!boot && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val cfg = Config(ctx)
        val updated = action == Intent.ACTION_MY_PACKAGE_REPLACED && cfg.resumeAfterUpdate
        if (updated) cfg.resumeAfterUpdate = false
        if (cfg.autostart || updated) ServerService.start(ctx)
        if (boot && cfg.autostart && cfg.openOnBoot) {
            runCatching {
                ctx.startActivity(
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            }
        }
    }

    companion object {
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
        )
    }
}
