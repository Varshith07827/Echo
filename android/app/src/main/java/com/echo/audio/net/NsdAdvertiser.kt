package com.echo.audio.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.echo.audio.core.EchoConfig
import com.echo.audio.core.EchoLog

/**
 * Advertises Echo over mDNS/Bonjour so the phone is discoverable as
 * `Echo._echo-audio._tcp.local` instead of a bare IP address.
 *
 * This is a convenience layer, never a requirement: the QR code and the printed
 * IP address remain the primary path because mDNS is unreliable on networks
 * with client isolation or multicast filtering enabled, which is common on
 * mesh and ISP-supplied routers. A failure here is logged and otherwise
 * ignored — it must never prevent streaming from starting.
 */
class NsdAdvertiser(context: Context) {

    private companion object {
        const val TAG = "Nsd"
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private var listener: NsdManager.RegistrationListener? = null

    fun register() {
        val manager = nsdManager ?: return
        if (listener != null) return

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = EchoConfig.NSD_SERVICE_NAME
            serviceType = EchoConfig.NSD_SERVICE_TYPE
            port = EchoConfig.HTTP_PORT
        }

        val registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                // Android may rename on collision (e.g. "Echo (2)"); log what
                // stuck. serviceType comes back null in the registration
                // callback on some versions, so fall back to what we asked for
                // rather than printing "Echonull".
                val type = info.serviceType ?: EchoConfig.NSD_SERVICE_TYPE
                EchoLog.i(TAG, "Registered as ${info.serviceName}.$type")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                EchoLog.w(TAG, "Registration failed (code=$errorCode); discovery unavailable")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                EchoLog.i(TAG, "Unregistered")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                EchoLog.w(TAG, "Unregistration failed (code=$errorCode)")
            }
        }

        runCatching { manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener) }
            .onSuccess { listener = registrationListener }
            .onFailure { EchoLog.w(TAG, "Could not start mDNS advertising", it) }
    }

    fun unregister() {
        val manager = nsdManager ?: return
        val current = listener ?: return
        listener = null
        runCatching { manager.unregisterService(current) }
            .onFailure { EchoLog.w(TAG, "Could not stop mDNS advertising", it) }
    }
}
