package org.unifiedhub.truly_device

import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import android.provider.Telephony
import android.telecom.TelecomManager

/**
 * Whether this app is the phone's default phone app or default SMS app: the
 * one place every Truly app asks (the user asked, 2026-10-29: "WE CANNOT
 * ACCESS PHONE LOGS IF WE ARE NOT THE DEFAULT PHONE APP ... WE MUST
 * GUARANTEE OUR APPS ARE DOING NOTHING THAT PEOPLE WILL CONSIDER
 * COMPROMISING").
 *
 * Google Play lets an app use the call log only as the default phone app,
 * and texts only as the default SMS app, and stop the moment it no longer
 * is. So every read of the call log ([isPhoneApp]) or of texts
 * ([isSmsApp]), and every request for those permissions, checks here first,
 * whatever Android has granted: a permission granted earlier, while the app
 * was the default, stays granted after the user picks another app.
 *
 * On Android 10+ the role is what the prompt grants, so the role is asked
 * about; before that, the default package.
 */
object DefaultRoles {
    fun isPhoneApp(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true
        } else {
            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage == context.packageName
        }

    fun isSmsApp(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = context.getSystemService(RoleManager::class.java)
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_SMS)) {
                return roles.isRoleHeld(RoleManager.ROLE_SMS)
            }
        }
        return Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
    }
}
