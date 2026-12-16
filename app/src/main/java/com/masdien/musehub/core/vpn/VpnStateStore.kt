package com.masdien.musehub.core.vpn

import android.content.Context
import android.content.Intent
import com.masdien.musehub.core.store.AtomicJsonStore
import org.json.JSONObject

/**
 * Penyimpanan setting + keadaan VPN Psiphon (v1.0.37) di filesDir
 * lewat [AtomicJsonStore] — terlihat proses utama dan tiap `:acc_*`.
 * Config Psiphon tidak pernah dicatat ke log.
 */
object VpnStateStore {

    const val ACTION_VPN_CHANGED = "com.masdien.musehub.VPN_CHANGED"

    private const val DIR = "vpn"
    private const val SETTINGS_FILE = "settings.json"
    private const val STATE_FILE = "state.json"

    fun loadSettings(context: Context): VpnSettings {
        val raw = AtomicJsonStore.read(AtomicJsonStore.file(context, DIR, SETTINGS_FILE))
            ?: return VpnSettings()
        return decodeSettings(raw) ?: VpnSettings()
    }

    fun saveSettings(context: Context, settings: VpnSettings): Boolean =
        AtomicJsonStore.writeAtomic(
            AtomicJsonStore.file(context, DIR, SETTINGS_FILE),
            encodeSettings(settings),
        )

    fun loadState(context: Context): VpnState {
        val raw = AtomicJsonStore.read(AtomicJsonStore.file(context, DIR, STATE_FILE))
            ?: return VpnState.OFF
        return decodeState(raw) ?: VpnState.OFF
    }

    /** Simpan keadaan + broadcast supaya tab akun memasang ulang rute. */
    fun saveState(context: Context, state: VpnState): Boolean {
        val ok = AtomicJsonStore.writeAtomic(
            AtomicJsonStore.file(context, DIR, STATE_FILE),
            encodeState(state.copy(updatedAtMs = System.currentTimeMillis())),
        )
        if (ok) {
            context.sendBroadcast(
                Intent(ACTION_VPN_CHANGED).setPackage(context.packageName),
            )
        }
        return ok
    }

    // Encode/decode murni — di-unit-test di JVM.

    fun encodeSettings(s: VpnSettings): String = JSONObject().apply {
        put("region", s.region)
        put("propagationChannelId", s.propagationChannelId.trim())
        put("sponsorId", s.sponsorId.trim())
        put("remoteServerListUrlsJson", s.remoteServerListUrlsJson.trim())
        put(
            "remoteServerListSignaturePublicKey",
            s.remoteServerListSignaturePublicKey.trim(),
        )
        put("embeddedServerEntries", s.embeddedServerEntries.trim())
    }.toString()

    fun decodeSettings(raw: String): VpnSettings? = try {
        val o = JSONObject(raw)
        VpnSettings(
            region = o.optString("region", "US").ifBlank { "US" },
            propagationChannelId = o.optString("propagationChannelId", ""),
            sponsorId = o.optString("sponsorId", ""),
            remoteServerListUrlsJson = o.optString("remoteServerListUrlsJson", ""),
            remoteServerListSignaturePublicKey =
                o.optString("remoteServerListSignaturePublicKey", ""),
            embeddedServerEntries = o.optString("embeddedServerEntries", ""),
        )
    } catch (e: Exception) {
        null
    }

    fun encodeState(s: VpnState): String = JSONObject().apply {
        put("desiredOn", s.desiredOn)
        put("status", s.status.name)
        put("localHttpPort", s.localHttpPort)
        put("connectedRegion", s.connectedRegion)
        put("error", s.error)
        put("updatedAtMs", s.updatedAtMs)
    }.toString()

    fun decodeState(raw: String): VpnState? = try {
        val o = JSONObject(raw)
        VpnState(
            desiredOn = o.optBoolean("desiredOn", false),
            status = try {
                VpnStatus.valueOf(o.optString("status", "OFF"))
            } catch (e: Exception) {
                VpnStatus.OFF
            },
            localHttpPort = o.optInt("localHttpPort", 0),
            connectedRegion = o.optString("connectedRegion", ""),
            error = o.optString("error", ""),
            updatedAtMs = o.optLong("updatedAtMs", 0L),
        )
    } catch (e: Exception) {
        null
    }
}
