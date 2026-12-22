// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

/** Keep ongoing downloads independent of a locked window. Never keep a private media session. */
object PrivacyHooks {
    fun onLock() {
        Ui.pendingExport.value = null
        Ui.viewImage.value = null
        MediaPrivacy.onLock()
    }
    fun onErase() {
        Ui.incoming.value = null
        Ui.message.value = null
        Ui.messageOpens = null
        Ui.hit = null
        Ui.hitEnglish = null
        Ui.openHash.value = null
        Ui.browserUrl = null
        Ui.pendingExport.value = null
        Ui.viewImage.value = null
        Ui.go.value = null
        Ui.sealNotice.value = false
        Ui.tab.value = 0
        uk.jj.swarm.ui.SearchState.reset()
        MediaPrivacy.onErase()
    }
}
