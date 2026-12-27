// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.util.Log
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 1.9.4: hands the torrent engine the certificate authorities Android trusts for this app, read afresh each time it
 * starts. Without them it refuses every https tracker and web link. See native/swarm_trust.cpp.
 */
internal object TrustedRoots {
    @JvmStatic private external fun install(certificates: Array<ByteArray>): Int

    /** Call once the engine's library is loaded and before its session starts. If this fails, https stays refused. */
    fun start() {
        if (Crypto.testRun) return
        try {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val roots = factory.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.asList() }
            check(install(roots.map { it.encoded }.toTypedArray()) > 0)
        } catch (t: Throwable) { Log.w("SwarmPro", "Trusted certificates unavailable") }
    }
}
