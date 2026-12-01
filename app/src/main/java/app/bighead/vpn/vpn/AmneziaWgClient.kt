package app.bighead.vpn.vpn

import android.content.Context
import android.net.VpnService
import android.os.Build
import android.system.OsConstants
import app.bighead.vpn.core.AmneziaPremiumClient
import app.bighead.vpn.core.ProfileStore
import app.bighead.vpn.core.Protocol
import app.bighead.vpn.core.VpnProfile
import org.amnezia.awg.GoBackend
import org.amnezia.awg.config.Config
import java.io.Closeable

class AmneziaWgClient(
    private val service: VpnService,
    private val selectedPackages: Set<String>,
    private val profile: VpnProfile,
) : Closeable {
    @Volatile
    private var tunnelHandle = -1

    fun start() {
        val confText = resolveConfText()
        val config = Config.parse(confText.reader().buffered())

        for (peer in config.peers) {
            val endpoint = peer.endpoint.orElse(null) ?: continue
            if (endpoint.resolved.orElse(null) == null) {
                error("Не удалось резолвить ${endpoint.host}")
            }
        }

        val goConfig = config.toAwgUserspaceString()
        val builder = service.Builder().setSession(profile.name.ifBlank { "Big Head AWG" })

        if (selectedPackages.isNotEmpty()) {
            selectedPackages.forEach { pkg ->
                runCatching { builder.addAllowedApplication(pkg) }
            }
            runCatching { builder.addAllowedApplication(service.packageName) }
        }

        val iface = config.getInterface()
        iface.addresses.forEach { addr ->
            builder.addAddress(addr.address, addr.mask)
        }

        val dnsServers = iface.dnsServers
        if (dnsServers.isNotEmpty()) {
            dnsServers.forEach { dns ->
                dns.hostAddress?.let { builder.addDnsServer(it) }
            }
        } else {
            builder.addDnsServer("1.1.1.1")
            builder.addDnsServer("8.8.8.8")
        }

        iface.dnsSearchDomains.forEach { domain ->
            builder.addSearchDomain(domain)
        }

        var sawDefaultRoute = false
        config.peers.forEach { peer ->
            peer.allowedIps.forEach { net ->
                if (net.mask == 0) sawDefaultRoute = true
                builder.addRoute(net.address, net.mask)
            }
        }

        if (!(sawDefaultRoute && config.peers.size == 1)) {
            builder.allowFamily(OsConstants.AF_INET)
            builder.allowFamily(OsConstants.AF_INET6)
        }

        builder.setMtu(iface.mtu.orElse(1280))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        builder.setBlocking(true)

        val tun = builder.establish() ?: error("Android VPN permission was revoked")
        val tunFd = tun.use { it.detachFd() }

        DebugLog.append(service, "starting amneziawg (${GoBackend.awgVersion()})")
        val handle = GoBackend.awgTurnOn(profile.name.ifBlank { "awg0" }, tunFd, goConfig)
        if (handle < 0) {
            error("AmneziaWG не запустился (код $handle)")
        }
        tunnelHandle = handle

        val sockV4 = GoBackend.awgGetSocketV4(handle)
        if (sockV4 >= 0) service.protect(sockV4)
        val sockV6 = GoBackend.awgGetSocketV6(handle)
        if (sockV6 >= 0) service.protect(sockV6)
    }

    override fun close() {
        val handle = tunnelHandle
        tunnelHandle = -1
        if (handle >= 0) {
            runCatching { GoBackend.awgTurnOff(handle) }
                .onFailure { DebugLog.append(service, "amneziawg stop failed", it) }
        }
    }

    private fun resolveConfText(): String {
        if (!Protocol.isAwgPremiumUri(profile.uri)) {
            return Protocol.decodeAwgConf(profile.uri)
        }
        return prefetchPremiumConfig(service, ProfileStore(service), profile)
    }

    companion object {
        init {
            System.loadLibrary("wg-go")
        }

        fun prefetchPremiumConfig(
            context: Context,
            store: ProfileStore,
            profile: VpnProfile,
        ): String {
            val (countryCode, declaredCountryCode) = Protocol.parseAwgPremiumUri(profile.uri)
                ?: return Protocol.decodeAwgConf(profile.uri)
            val vpnKey = store.subscriptionGroups
                .firstOrNull { it.id == profile.subscriptionId }
                ?.url
                ?: error("Ключ Amnezia Premium не найден")

            DebugLog.append(context, "amneziawg: downloading config for $countryCode")
            val conf = AmneziaPremiumClient.downloadCountryConfig(
                context = context,
                vpnKey = vpnKey,
                countryCode = countryCode,
                declaredCountryCode = declaredCountryCode,
            )
            store.saveProfile(profile.copy(uri = Protocol.encodeAwgUri(conf, profile.name)))
            return conf
        }
    }
}
