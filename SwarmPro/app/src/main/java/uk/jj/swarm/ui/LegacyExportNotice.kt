// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.jj.swarm.Store

/** Old copies did not have private ownership receipts. Never remove a public
 * file on the strength of its name alone. */
@Composable
internal fun LegacyExportNotice() {
    var count by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var expanded by remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(refresh) {
        count = withContext(Dispatchers.IO) {
            listOf("video.mp4", "audio.mp3", "image.jpg", "file.pdf").map { Store.galleryDir(it) }
                .distinct().sumOf { dir ->
                    runCatching {
                        dir.listFiles { file ->
                            file.name.startsWith(".") && file.name.endsWith(".swarm-part") &&
                                !file.name.startsWith(".swarm-export-") && file.isFile
                        }?.size ?: 0
                    }.getOrDefault(0)
                }
        }
    }
    if (count > 0) {
        ValueRow("Review interrupted exports", count.toString(),
            "Possible fragments from an earlier version were found in shared storage. Tap to review.") { expanded = true }
        if (expanded) ChoiceDialog("Review shared folders", "Close", "Check again", { expanded = false }, {
            expanded = false
            refresh++
        }) {
            Text("In your file manager, show hidden files. Look in the Swarm Pro folders under Movies, Music, Pictures and Download for names ending in .swarm-part. Delete only fragments you recognise. These older files have no ownership record, so Swarm Pro keeps them for your review.")
        }
    }
}
