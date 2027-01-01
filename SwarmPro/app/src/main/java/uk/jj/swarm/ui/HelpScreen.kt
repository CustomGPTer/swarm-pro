// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import uk.jj.swarm.Ui

/** One piece of a help topic. */
sealed class HelpBit {
    data class P(val text: String) : HelpBit()                       // a paragraph
    data class H(val text: String) : HelpBit()                       // a small heading inside a topic
    data class Steps(val items: List<String>) : HelpBit()            // numbered steps
    data class Points(val items: List<Pair<String, String>>) : HelpBit()   // a word or name, then what it means
    data class Example(val label: String, val text: String) : HelpBit()    // something to type, shown in a box
    data class Tip(val text: String) : HelpBit()
    data class Go(val label: String, val route: String, val tab: Int = -1) : HelpBit()   // a button that opens the screen being described
}

data class HelpTopic(val id: String, val icon: ImageVector, val title: String, val summary: String, val bits: List<HelpBit>) {
    /** Everything in the topic as plain text, for the search box. */
    val text: String by lazy {
        (listOf(title, summary) + bits.flatMap { b ->
            when (b) {
                is HelpBit.P -> listOf(b.text); is HelpBit.H -> listOf(b.text); is HelpBit.Steps -> b.items
                is HelpBit.Points -> b.items.flatMap { listOf(it.first, it.second) }
                is HelpBit.Example -> listOf(b.label, b.text); is HelpBit.Tip -> listOf(b.text); is HelpBit.Go -> listOf(b.label)
            }
        }).joinToString(" ").lowercase()
    }
}

/** The whole of the in-app help. Written to be read by someone who has never used a torrent app. */
object Help {
    private fun p(t: String) = HelpBit.P(t)
    private fun h(t: String) = HelpBit.H(t)
    private fun steps(vararg s: String) = HelpBit.Steps(s.toList())
    private fun points(vararg s: Pair<String, String>) = HelpBit.Points(s.toList())
    private fun ex(label: String, t: String) = HelpBit.Example(label, t)
    private fun tip(t: String) = HelpBit.Tip(t)
    private fun go(label: String, route: String, tab: Int = -1) = HelpBit.Go(label, route, tab)

    val topics: List<HelpTopic> = listOf(
        HelpTopic("basics", Icons.Filled.School, "The basics, in two minutes", "What a torrent is, and the words you will see", listOf(
            p("A torrent is a way of downloading a file from lots of ordinary people at once, not from one website. Everyone who is downloading the file also passes on the bits they already have. The more people sharing, the faster it goes."),
            points(
                "Torrent" to "The file, or set of files, you are downloading. Also the small file (ending .torrent) that describes it.",
                "Magnet link" to "A link that starts with magnet: and points at a torrent. Tap one anywhere on your phone and Swarm Pro offers to open it.",
                "Seeders (▲ green)" to "People who have the whole thing and are sharing it. This is the number that matters. No seeders usually means it will never finish.",
                "Leechers (▼ red)" to "People who are still downloading it, like you. They share the parts they have so far.",
                "Peers" to "Seeders and leechers together: everyone you are connected to for that torrent.",
                "Swarm Pro" to "All the people sharing one torrent. It is where the app gets its name.",
                "Tracker" to "A server that keeps a list of who is sharing a torrent, so people can find each other.",
                "DHT" to "A way of finding other people without a tracker. See the topic called The DHT tab.",
                "Seeding" to "Carrying on sharing a torrent after your download has finished. It is how you give back.",
                "Ratio" to "How much you have uploaded compared with how much you downloaded. 1.0 means you gave back the same amount you took.",
            ),
            tip("Only download and share things you have the right to. Swarm Pro cannot tell what is free to share and what is not. That part is up to you."),
        )),

        HelpTopic("add", Icons.Filled.AddLink, "Getting a torrent into Swarm Pro", "Five ways to start a download", listOf(
            h("1. Search for it"),
            p("Go to the Search tab, type a few words and tap the magnifying glass. Tap the green arrow beside a result and it starts downloading."),
            go("Open the Search tab", "home", 1),
            h("2. Paste a link"),
            steps("Copy the magnet link (press and hold it, then Copy link).", "Open the Torrents tab and tap the link icon with a plus, at the top.", "Tap Paste from clipboard, then Add."),
            p("You can also paste an HTTPS link to a .torrent file or a 40-character info-hash."),
            h("3. Tap a link in another app"),
            p("Choose Swarm Pro when opening a magnet link or .torrent file. Unlock the app if needed, review the request and tap Add or Cancel. Cancel any transfer you did not request."),
            h("4. Scan a QR code"),
            p("On the Torrents tab tap the link icon with a plus, then Scan QR, and point the camera at a magnet QR code. Someone else with Swarm Pro can show you one: on their torrent's page, tap the three dots, then Show QR code."),
            h("5. Use Swarm Pro's browser"),
            p("Open Browser from the side menu. Tap a magnet or .torrent link on an HTTPS site and check the source before you choose Add or Cancel."),
            go("Open the browser", "browser"),
        )),

        HelpTopic("torrents", Icons.Filled.CloudDownload, "The Torrents tab", "Watching, pausing, playing and deleting your downloads", listOf(
            p("This is your list. All shows everything, Downloading shows what is still coming, Complete shows what has finished."),
            points(
                "The round button on each row" to "Pauses or resumes that one torrent.",
                "Pause All / Resume All" to "Does the same for the whole list.",
                "The magnifying glass" to "Filters your own list by name. It does not search the internet. That is the Search tab.",
                "The tick-list icon" to "Lets you tick several torrents, then share or delete them together. Pressing and holding a row does the same.",
            ),
            h("What the words under a torrent mean"),
            points(
                "Finding details…" to "Swarm Pro has the link and is asking other people for the file list. If it stays like this for a long time, nobody is sharing it right now.",
                "Queued" to "Waiting its turn. You set how many download at once in Settings, under Active Torrent Limit.",
                "Seeding" to "Finished, and now sharing with others.",
                "Complete" to "Finished, and no longer sharing.",
                "Paused" to "Stopped until you resume it.",
            ),
            h("Tap a torrent to open its page"),
            points(
                "Info" to "Progress, speed, how many people are connected, where it is saved.",
                "Files" to "Everything inside the torrent. Untick a file to skip it. Tap a finished file to open it. Press and hold to open it in another app. See below for filtering and changing many files at once.",
                "Peers" to "The people you are connected to right now.",
                "Trackers" to "The servers helping this torrent find people. They come from the magnet link or .torrent file, and Swarm Pro adds public ones to torrents that aren't private. You can add another.",
                "Play now" to "Starts a video before it has finished. Swarm Pro fetches the parts the player needs first: the start, a small index at the very end of the file, then on from wherever you are watching. Under the spinner it says what it is waiting for. A few seconds is normal, and so is a short wait each time you jump to a new place.",
                "The three dots" to "Copy the magnet link, show a QR code (a private torrent's link leaves out your tracker key, so others need to get it from the tracker's own site), set speed limits for this torrent only, move it up or down the queue, ask the trackers again, re-check the files, or delete.",
            ),
            h("The Files tab: finding and changing files"),
            points(
                "Status" to "All, Downloading, Done, Skipped or Not started. The number on each says how many files it would show. Tap it again to go back to All.",
                "Type" to "Video, Music, Pictures, Books, Archives or Other, for the types this torrent has. Status and type work together, for example Pictures that are Skipped.",
                "Search files" to "Type part of a name or folder. Every word has to match, in any order.",
                "Sort" to "Torrent order (as the uploader laid it out), name, size, % downloaded or type. Tap the one in use again to reverse it. Names sort the way you read them: Episode 2 comes before Episode 10.",
                "Download all and Skip all" to "Change every file the list is showing. With no filter on, that is the whole torrent; with a filter on, only the files it shows. Skipping a finished file keeps it on your phone until you delete it.",
                "Select" to "The tick-list button. Tap files to pick them by hand (or Select all), then Download, Skip or First (download them before the rest).",
                "Sealed in vault, Deleted" to "A file you sealed into the vault, or deleted, says so. Download all leaves these out; tick one to download it again, and Swarm Pro asks first.",
            ),
            h("Background transfers and restarting"),
            p("When closing Swarm Pro, Keep downloading lets transfers continue under your current VPN and network rules. Exit and stop everything stops transfers until you reopen Swarm Pro. Locking the app alone does not stop downloads."),
            p("In Privacy and safety, Resume downloads after restart allows unfinished downloads to resume after you restart and unlock your phone. Paused downloads and an explicit stop stay stopped. Android may limit background activity."),
            h("Deleting"),
            p("When you delete, Swarm Pro asks whether to delete the downloaded files too. Leave the box unticked to keep the files and just remove the torrent from the list."),
            p("Ticking the box asks Swarm Pro to remove the downloaded files, including public files. Check the result before assuming deletion succeeded."),
            p("When it has finished, Swarm Pro tells you what it deleted. If a file couldn't be deleted (for example because All files access was turned off), it names the file instead of saying it has gone."),
            p("Swarm Pro revokes access, removes associated playback and duplicate records and checks the result. If the vault is locked, protected history is filtered when you next unlock. Secure deletion of a new protected file destroys its individual key. Overwriting older files cannot guarantee physical removal from flash storage."),
            p("Delete unwanted copies separately from your gallery, backups, cloud services and any apps you shared them with."),
            go("Open the Torrents tab", "home", 0),
        )),

        HelpTopic("search", Icons.Filled.Search, "The Search tab", "Finding torrents by keyword, and reading the results", listOf(
            steps("Type a few words in the box at the top.", "Tap the magnifying glass to send your query to enabled search sources.", "Results appear as each source answers."),
            h("Reading a result"),
            points(
                "The coloured dot" to "Green means plenty of people are sharing it. Amber means only a few. Red means nobody is. Grey means Swarm Pro could not find out.",
                "▲ and a number" to "Seeders. Higher is better and faster.",
                "▼ and a number" to "Leechers: people still downloading.",
                "Web seeded" to "The file is also kept on an ordinary web server, so it downloads even with no seeders. Internet Archive results are like this.",
                "The size and the age" to "How big the download is, and how long ago it was put up.",
                "The name underneath" to "Which source the result came from.",
            ),
            h("Narrowing it down"),
            points(
                "Filters, then All, Video, Audio and the rest" to "The type chips show only that kind of thing. Filters opens more: size, age, seeders, video quality and words to leave out. See the topic called Filters.",
                "The sort button (it says Seeders to start with)" to "Tap it to choose Most seeders, Newest first, Biggest first or Smallest first.",
                "The bell" to "Watches this search for you, with the filters you have on. See the topic called Feeds and the watchlist.",
                "EN under a title" to "An English translation of a Russian, Chinese or Japanese name. See the topic called Translating foreign titles.",
                "Risky or Check before downloading" to "The safety checks found something odd about the result. Tap it to see why. Swarm Pro asks before downloading anything marked Risky.",
            ),
            h("Before you download"),
            p("Tap a result to see its source and any warnings. For public results, opening the details may contact trackers, the DHT and peers to get live counts or a file list. See Privacy and staying safe. Custom sources skip these live previews."),
            h("Getting only some of the files"),
            p("When a file list is available, tap Choose files, untick any you want to skip, then tap Download. You can also change file priorities on the Torrents tab."),
            tip("If nothing useful comes back, try fewer words, check which sources are switched on, or try the DHT tab."),
            go("Open the Search tab", "home", 1),
        )),

        HelpTopic("filters", Icons.Filled.Tune, "Filters", "Showing only the results you want, on the Search and DHT tabs", listOf(
            p("Both the Search tab and the DHT tab have the same filters, just under the search box. Each tab remembers its own, even after Swarm Pro is closed."),
            h("The type chips"),
            points(
                "Video, Audio, Images, Books" to "Films and TV, music, pictures, and books, comics and documents.",
                "Software, Games" to "Programs and apps, and games of any kind.",
                "Archives" to "Zip, rar and similar packed files, where Swarm Pro can't see what is inside.",
                "Other" to "Anything else.",
                "All" to "Everything, which is how it starts.",
            ),
            p("In the DHT tab the type comes from the files inside each torrent, so it is usually right. On the Search tab it comes from what the source says, or from the name when the source says nothing, so now and then a result lands in the wrong type."),
            h("The Filters button"),
            points(
                "Size" to "Slide the two ends to set the smallest and biggest you want.",
                "Age" to "Only results from the last day, week, month or year.",
                "Seeders" to "Only results with at least that many people sharing. Web-seeded results always count.",
                "Video quality" to "SD, 720p, 1080p or 4K, read from the name.",
                "Leave out" to "Words that hide a result if they are in its name, for example cam, sample or trailer.",
            ),
            p("The Filters button shows how many of these are on. Reset clears them all. If a source doesn't say something, such as a result's age, that result is hidden while that filter is on."),
            tip("Saving a search with the bell keeps the filters with it, so the watchlist only tells you about results that match."),
            go("Open the Search tab", "home", 1),
        )),

        HelpTopic("translate", Icons.Filled.Translate, "Translating foreign titles", "Russian, Chinese and Japanese names in English", listOf(
            p("Lots of torrents have Russian, Chinese or Japanese names. Swarm Pro can put an English translation under each one, marked EN."),
            h("Switching it on"),
            steps(
                "Settings, then Translation.",
                "Turn on Show foreign titles in English.",
                "Tap Download beside each language you want. Russian is about 35 MB, Chinese and Japanese about 52 MB each. Each one downloads once.",
            ),
            h("What it does"),
            points(
                "Search tab" to "Foreign titles get their English line a moment after the results appear.",
                "DHT tab" to "Swarm Pro works through your whole index in the background, then each new find as the crawler adds it. You can then type English words in the DHT tab's search box to find foreign entries.",
                "Your privacy" to "Translation runs on your phone. Downloading a language pack contacts Mozilla. The app checks the pack before use.",
                "Battery" to "It works slowly in the background and waits while Battery Saver is on, unless the phone is charging.",
            ),
            tip("Machine translation of short torrent names is rough. It tells you what something is, but it won't be perfect English."),
            go("Open Settings", "settings"),
        )),

        HelpTopic("sources", Icons.Filled.Dns, "Search sources: where Search looks", "The built-in sources, the health dots, and saving your sources to a file", listOf(
            p("Search sends your words to the enabled, available sources and combines their replies. To search the index on your phone, use the DHT tab."),
            h("Built in"),
            points(
                "Internet Archive" to "A huge free library: old films, music, books and software that are in the public domain or freely licensed.",
                "Linux Tracker" to "Linux and other free, open-source system downloads.",
            ),
            p("Each has a switch, so you can turn it off."),
            h("The health dots"),
            p("Tap Check sources to send the word ubuntu to each enabled source. The dots show the last result."),
            points(
                "Green" to "Working: results came back.",
                "Amber" to "It answers but is slow, or gave nothing Swarm Pro could read. It is still searched.",
                "Red" to "No answer. It is left out of searches until a later check finds it working, so a dead site never slows your searches down.",
            ),
            p("When adding a source, use Test to check it before saving. Saving enables it for searches."),
            p("Checks can continue after you leave the screen. Wait for them to finish before retrying."),
            h("Adding your own"),
            p("There are two kinds you can add, and each has its own topic below:"),
            points(
                "A website" to "The easy one. You show Swarm Pro the site's search results page and it reads that page for you.",
                "A Torznab or Jackett address" to "For people who run a program called Jackett or Prowlarr on a computer. More setting up, but it can search many sites at once.",
            ),
            h("Saving your sources for a new install"),
            p("CSV is plain text. Save as CSV includes only eligible HTTPS website search templates. Anyone who can open it can read the site names and addresses. Use the encrypted backup in About for private sources, Torznab and API keys."),
            steps(
                "Open the side menu and tap Search sources.",
                "Under Back up your sources, check how many sources qualify, tap Save as CSV and pick a private location.",
                "On the new install, open Search sources and tap Load a CSV, then pick that file.",
            ),
            p("Import files only from someone you trust. The importer skips duplicate addresses and rejects insecure links. A source marked on can receive future searches."),
            points(
                "Creating a CSV" to "The columns are name, type, address, api_key and on. For a website use website, an HTTPS template with {query}, a blank key and yes or no. Check names and addresses before sharing.",
                "Older CSV files" to "Older files may include readable API keys. Keep them private. After moving your sources to an encrypted backup, remove unnecessary copies.",
            ),
            tip("Any source you add is your choice. Many sites list things that are not free to share. Only download what you have the right to."),
            go("Open Search sources", "sources"),
        )),

        HelpTopic("website", Icons.Filled.Language, "How to add a website as a source", "Step by step, with an example", listOf(
            p("You are going to search the website once yourself, for the word test, and give Swarm Pro the address of the page that comes up. Swarm Pro then knows where the search word goes."),
            steps(
                "Open the website in your normal browser (Chrome, Samsung Internet).",
                "Use the website's own search box. Type the word test and search.",
                "Copy the HTTPS address of the results page. Leave out any login details, session IDs or private tokens.",
                "Come back to Swarm Pro. Open the side menu (three lines, top left) and tap Search sources.",
                "Tap + at the top, or Add a source.",
                "Tap Website.",
                "Paste the address into Results page address. Give it a name if you like.",
                "Tap Test. Swarm Pro tries a search and tells you how many results it could read.",
                "Tap Save.",
            ),
            ex("What a results address looks like", "https://example.org/search?q=test"),
            p("Swarm Pro swaps the word test for whatever you search for. In your list of sources you will see it written with {query} where test was. That is normal."),
            h("What Test can tell you"),
            points(
                "Working: 25 results came back" to "All good.",
                "…keeps its download links on each result's own page" to "Tap Download to request the result page. If Swarm Pro opens the browser, tap the download link there and review the transfer before adding it.",
                "It answered but gave no results Swarm Pro could read" to "Check you copied the results page, not the home page, and that the address has the word test in it.",
                "Could not reach it" to "Check the HTTPS address, certificate and connection. The VPN guard or proxy may be waiting.",
            ),
            h("If a site still shows nothing"),
            steps(
                "Try the HTTPS site in Browser to check whether the page is available.",
                "Search uses a separate session. Signing in through Browser does not sign Search in. A site that requires an account or an interactive check may not work as a source.",
                "Check the address and try Test in Search sources. If the site provides a Torznab feed, use that instead.",
            ),
            tip("Results from a website may show Seeders not known. That only means the site did not show the number in a way Swarm Pro could read."),
            go("Open Search sources", "sources"),
        )),

        HelpTopic("torznab", Icons.Filled.SettingsEthernet, "Torznab and Jackett: what they are and how to set them up", "For searching many sites at once, using a computer at home", listOf(
            h("What they are"),
            points(
                "Jackett" to "A free program that runs on a computer (Windows, Mac or Linux), not on your phone. You tell it which torrent sites you use. It then searches all of them for you and hands back one tidy list.",
                "Prowlarr" to "Another free program that does the same job. Use either one.",
                "Torznab" to "The name of the language those programs speak. A Torznab address is just the web address Swarm Pro uses to talk to Jackett or Prowlarr.",
                "API key" to "A long password made of letters and numbers. Jackett shows it to you. Swarm Pro needs it to be allowed in.",
            ),
            p("You do not need any of this to use Swarm Pro. It is an extra for people who want to search a lot of sites in one go. If that sounds like too much, add a website instead (see the topic above)."),
            h("Where to get Jackett"),
            steps(
                "On your computer, search the web for Jackett GitHub. The project lives at github.com/Jackett/Jackett.",
                "Open its Releases page and download the installer for your computer. On Windows it is the file ending Installer.Windows.exe.",
                "Install it and start it. It opens a page in your computer's browser, called the dashboard.",
            ),
            h("Setting Jackett up"),
            steps(
                "On the dashboard, click Add indexer. Indexer is Jackett's word for a torrent site.",
                "Pick the sites you want from the list and click the plus beside each.",
                "Each site you added now has a row with a button called Copy Torznab Feed. That is the address Swarm Pro needs.",
                "The API key is in the top right corner of the dashboard.",
            ),
            h("Putting it into Swarm Pro"),
            steps(
                "Set up a private HTTPS endpoint for the Torznab feed. Use a certificate your phone trusts and a hostname it can reach. Keep the dashboard off the public internet.",
                "In Swarm Pro, open Search sources, tap + and select Torznab / Jackett.",
                "Paste the HTTPS feed address. Leave the API key out of the address.",
                "In API key, type the key from the top right of the dashboard.",
                "Tap Test, then Save.",
            ),
            ex("One site through Jackett", "https://indexer.example.org/api/v2.0/indexers/NAME-OF-SITE/results/torznab/"),
            ex("Every site you added to Jackett, in one go", "https://indexer.example.org/api/v2.0/indexers/all/results/torznab/"),
            ex("One site through Prowlarr (the number is that site's number in Prowlarr)", "https://indexer.example.org/1/api"),
            p("Replace indexer.example.org with your own server name. In Prowlarr the API key is under Settings, then General."),
            h("Things that catch people out"),
            points(
                "127.0.0.1 or localhost does not work" to "Use the HTTPS hostname of your computer. On a phone, localhost refers to the phone.",
                "Private servers" to "The phone needs a route to the server. Check whether your VPN or proxy can reach it.",
                "Could not reach it" to "Check the hostname, certificate and feed path. Swarm Pro blocks plain HTTP even on home Wi-Fi.",
                "It answered but gave no results" to "Check your API key and the indexers enabled on your server.",
            ),
            go("Open Search sources", "sources"),
        )),

        HelpTopic("dht", Icons.Filled.Hub, "The DHT tab", "What the DHT is, and how Swarm Pro builds its own list from it", listOf(
            h("What the DHT is"),
            p("DHT stands for distributed hash table. Forget the name. Think of it as a giant phone book that no one company owns. Every torrent app in the world holds a few pages of it. When your app wants to find people sharing a torrent, it asks other apps, who pass it along until someone has the answer."),
            p("The DHT is how torrents keep working with no website and no tracker. But it has one big gap: you cannot search it by name. It only answers the question who is sharing torrent number such-and-such."),
            h("What Swarm Pro does about that"),
            p("Switch on the optional crawler to ask DHT nodes which torrents they know about. It requests names and file lists from peers and saves an index on this phone. Other nodes can see the address used for those requests."),
            points(
                "It only fetches names and file lists" to "The crawler fetches metadata. You choose which files to download separately.",
                "The index is yours" to "Searching the index by name happens on your phone. Opening a result can request live details from the network.",
                "It starts empty" to "The index grows when the crawler is enabled and its power, connection and VPN requirements are met.",
                "Nobody has checked it" to "The DHT is everything everyone is sharing, good and bad. Titles that look adult are left out unless you change that. A torrent being in the index does not mean you have the right to download it.",
            ),
            h("Using the tab"),
            points(
                "The switch" to "Turns the crawler on or off.",
                "The line under the count" to "Crawling means it is working, and shows how many it has added. Waiting means your settings are holding it back, for example Wi-Fi only while you are on mobile data. The crawler slows right down while you are downloading, and pauses while a video plays, so it never gets in their way.",
                "The search box" to "Searches the index by name. Type words and tap the magnifying glass.",
                "Newest, Seeders, Biggest" to "Changes the order of the list.",
            ),
            h("Settings for it"),
            p("In Settings, under DHT index: choose when the crawler runs (off, charging and open, only while open, or always), set how many DHT nodes it works with, set the most torrents the index may hold, hide adult content, or clear the index and start again."),
            points(
                "DHT nodes" to "A slider from Light to Maximum. Nodes are the other apps on the DHT that the crawler asks. More nodes means it hears of more torrents, so the index grows faster. It also uses more data and battery. Normal is what Swarm Pro has always used. Try More or Lots on Wi-Fi while charging.",
            ),
            tip("The count is not going up? Check Swarm Pro is allowed to run in the background (Android Settings, Apps, Swarm Pro, Battery, Unrestricted) and that you are on Wi-Fi."),
            go("Open the DHT tab", "home", 2),
        )),

        HelpTopic("media", Icons.Filled.OndemandVideo, "Video and Music tabs", "Playing what you have downloaded", listOf(
            p("The Video tab lists the videos you downloaded with Swarm Pro. The Music tab lists the music on your phone, plus the audio you downloaded. Tap one to play it in Swarm Pro's own player."),
            p("Videos still downloading are at the top of the Video tab, under Downloading now. Tap one to start watching straight away. You do not have to wait for it to finish."),
            h("Private, or in your gallery"),
            p("Downloads stay in Swarm Pro’s own storage, outside your gallery. New private downloads are encrypted as they arrive. Sealing adds vault protection and stops seeding those files. A copy you export, share or cast leaves the app."),
            points(
                "⋮ then Copy out to Gallery" to "Asks for your PIN, password or fingerprint (if the app lock is on), then puts a normal copy in Movies/Swarm Pro. Swarm Pro keeps its private copy.",
                "⋮ then Move out to Gallery" to "Saves a public copy and removes the private original. Moving a private file stops seeding it.",
                "⋮ then Seal into vault" to "Encrypts it into the vault, checks the sealed copy and removes the original. It stops sharing, because a torrent can't seed from the vault. Needs the app lock.",
                "Sealed by itself" to "With the app lock on, Swarm Pro can seal finished private downloads while locked. Legacy downloads can remain unencrypted until sealing and cleanup succeed. See Seal downloads into the vault in Settings.",
                "⋮ then Make private" to "Takes a gallery video out of your gallery and back into Swarm Pro.",
                "⋮ then Share" to "For videos in your gallery: sends one to another app. Private videos can't be shared until you copy or move them out.",
                "⋮ then Delete" to "Removes the file from this phone if access permits. Check the result and remove any separate copies yourself.",
            ),
            p("Other files in a torrent work the same way: press and hold one in the torrent's Files tab for Copy out, Move out or Seal into vault."),
            h("Pictures"),
            p("Pictures open in Swarm Pro's own viewer, never in another app. Open Pictures from the menu to see every picture you downloaded (and, with the vault open, the ones sealed in it), or tap the grid button on a torrent's Files tab for that torrent's pictures."),
            points(
                "Look closer" to "Pinch to zoom, or double-tap. Drag to move around a zoomed picture; double-tap again to fit it back.",
                "Next and previous" to "Swipe left or right to go through the other pictures in the same torrent, list or vault. Tap the picture to hide or show the name at the top.",
                "Not finished yet" to "A picture still downloading says how far along it is, with a Download first button. It opens once it has finished.",
                "Press and hold" to "On the Pictures screen: Copy out, Move out, Seal into vault, Share (gallery pictures) or Delete.",
                "Private and safe" to "The viewer reads pictures into memory. Locking Swarm Pro closes the viewer and clears its previews. With the app lock on, the viewer blocks screenshots.",
            ),
            p("Private downloads, and the vault, are deleted if you uninstall Swarm Pro, so copy or move out anything you want to keep first."),
            h("The vault"),
            p("Open Vault from the menu. Sealed files are encrypted and tied to this installation. Play them inside Swarm Pro or use ⋮ to manage them. Copy out, Move out and Share ask you to verify your identity again. Empty the vault before turning the app lock off. A settings backup cannot recover vault files."),
            h("Many vault files at once"),
            p("Press and hold to select a file. Tap more, or choose Select all for everything showing. Review the files before confirming. Moving out or sharing a selection needs a fresh identity check, just like exporting one file."),
            points(
                "Delete" to "Removes the selected sealed files. Check the result for failures. Deleting from the vault cannot remove copies you exported or shared.",
                "Move out" to "Puts them in your gallery (Movies, Music, Pictures or Download) as normal files, and takes them out of the vault. Other apps can see them there.",
                "To folder" to "Sorts them into a vault folder, or a new one you name. Folders only tidy the vault: the files stay sealed. Tap a folder at the top to see just its files. A folder goes when nothing is left in it.",
                "Share" to "The receiving app gets read access to the selected files for up to 30 minutes. Deleting the item, locking or restarting Swarm Pro or sharing again ends access earlier. The sealed originals stay in the vault. A recipient can keep or forward any data it already read.",
            ),
            p("Press the back button, or the arrow at the top, to stop picking."),
            points(
                "Video player" to "Tap the screen for the controls. It remembers where you stopped.",
                "Video formats" to "Swarm Pro has two built-in players, and changes to the other one by itself if the first can't show the picture. The second one needs a little time to get ready the first time it is used. Some files may be unsupported.",
                "Music player" to "Background playback depends on your settings. Locking Swarm Pro can stop playback of protected media.",
                "Open in another app" to "Use this only for files you want to make available outside Swarm Pro. Copy a private file out first.",
            ),
            p("The first time, Swarm Pro asks for permission to see the music on your phone. Without it the Music tab only shows what you downloaded."),
        )),

        HelpTopic("seeding", Icons.Filled.Upload, "Seeding: giving back", "What Swarm Pro uploads, and how to control it", listOf(
            p("Torrents only work because people share. While you download, Swarm Pro passes on the parts you already have. After a download finishes, it keeps sharing for a while. That is seeding."),
            p("Out of the box, Swarm Pro seeds until it has given back the same amount it downloaded (a ratio of 1.0), and only on Wi-Fi. Then it stops by itself."),
            h("To change it"),
            p("Settings, under Seeding:"),
            points(
                "After a download finishes" to "Seed to ratio, stop straight away, or keep seeding until you pause it.",
                "Ratio to seed to" to "Half, the same amount, twice or three times what you downloaded.",
                "Stop seeding after" to "An optional time limit, from an hour to a week. Seeding stops when the time is up or the ratio is reached, whichever comes first. With Keep seeding, it stops when the time is up.",
                "Upload on Wi-Fi only" to "Leave this on unless you have unlimited mobile data.",
            ),
            go("Open Settings", "settings"),
        )),

        HelpTopic("privacy", Icons.Filled.Security, "Privacy and staying safe", "What other people can see, VPNs, and fake files", listOf(
            h("What others can see"),
            p("Peers, trackers, DHT nodes and any web links in a torrent can see the address you connect from. Web links that lead to your home network are ignored. Search sites see your query and the address used for that request. A public IP can identify your connection."),
            h("VPN"),
            p("A VPN is a separate service. Check that your VPN provider includes Swarm Pro in its tunnel. In Settings, open Privacy and safety and choose VPN guard."),
            points(
                "Automatic" to "Before a VPN is detected, traffic can go directly to the internet. Swarm Pro warns you. After Android detects a VPN, the app remembers it and pauses supported connections if it drops.",
                "Strict" to "Requires a VPN from the start. Choose this before searching or downloading if you always need a VPN.",
                "Detection limits" to "Android can tell Swarm Pro that a VPN is present. It cannot tell whether the service hides your IP or covers every destination.",
            ),
            h("If your VPN drops"),
            p("Reconnect the VPN and check the status on Torrents. For extra protection, use Android’s Always-on VPN and Block connections without VPN where available. Network changes and split tunnelling can affect what your provider routes."),
            h("When Swarm Pro is waiting"),
            p("In Automatic, Continue without VPN allows a temporary exception. I no longer use a VPN stops waiting on future launches until a VPN is detected again. Both can expose your IP address. Review the warning and verify your identity if the app lock is on."),
            h("Search, feeds and the browser"),
            p("The VPN guard also applies to searches, saved searches, feed checks and the built-in browser. A route change can interrupt a request. Check your connection and try again. Browser may stay paused when it cannot apply the proxy, including proxies requiring a username and password."),
            h("Check public IP"),
            p("Automatic VPN detection uses Android’s network status on this phone. Android can report an ad blocker or firewall as a VPN. If you choose Check public IP and confirm, ipinfo.io receives the outgoing IP for that one web request. The result cannot tell you which address torrent peers see."),
            h("Looking at a torrent's details"),
            p("For eligible public results, a live lookup may send the torrent identifier to the DHT and enabled trackers. Fetching a file list can also reveal your address to peers. With no VPN, choose Show anyway to proceed. Selecting Don’t ask again allows future lookups without that warning."),
            h("Local discovery and port mapping"),
            p("This needs approval on trusted, unmetered Wi-Fi without a VPN or proxy. Local peers may see your torrent activity. UPnP or NAT-PMP can open a port on your router. Approval expires when you change networks or restart Swarm Pro."),
            h("HTTPS for websites and sources"),
            p("Use HTTPS for websites, feeds, blocklists and .torrent links. Plain HTTP sources are blocked, even on your home network. Remove old entries and add their HTTPS addresses. HTTPS protects the connection to the site. The site still receives the request."),
            h("Encryption"),
            p("This scrambles torrent traffic so simple network filters do not recognise it. It does not hide your address, and it is not a VPN. Prefer is the usual choice. Require is there if you want it: only peers that encrypt are used, which can mean fewer peers and slower downloads."),
            h("Fake and harmful files"),
            p("Files from torrents come from strangers. With Safety checks on, Swarm Pro warns you about results that look fake and refuses to open program files (.exe, .apk and the like). A video is never a program. If a film turns out to be an .exe, delete it."),
            points(
                "Risky (red) in a list" to "Something is clearly wrong, for example a program inside what claims to be a film, or a file with a double ending like .mkv.exe. Swarm Pro asks before downloading it.",
                "Check before downloading (amber)" to "Something is a bit odd, for example a 1080p film that is only a few megabytes. Tap the result to read why.",
            ),
            h("IP blocklist"),
            p("To block a list of addresses, enter a trusted HTTPS list address under Settings, Privacy and safety, IP blocklist."),
            go("Open Settings", "settings"),
        )),

        HelpTopic("settings", Icons.Filled.Settings, "Settings explained", "Every setting, in plain words", listOf(
            h("Theme"),
            p("Light, Dark, or follow whatever your phone is set to."),
            h("Bandwidth"),
            points(
                "Wifi Networks Only" to "On: nothing downloads or uploads on mobile data. Turn it off only if you have plenty of data.",
                "Mobile data limit" to "Shows when Wifi Networks Only is off. Pick a monthly amount, from 500 MB to 20 GB. Swarm Pro counts what it uses on mobile data and waits for Wi-Fi once it reaches the limit. The count starts again on the 1st of each month, or tap Reset this month's count. Off to start with.",
                "Download speed / Upload speed" to "Slide to set the fastest Swarm Pro may go, from 50 KB/s up to 50 MB/s. Slide right to the end for No limit. Useful if Swarm Pro makes everything else on your Wi-Fi slow.",
                "Active Torrent Limit" to "How many torrents download at the same time. The rest wait in a queue.",
                "Connection limit" to "The most people Swarm Pro talks to at once. Lower it if your Wi-Fi struggles.",
            ),
            h("Others"),
            points(
                "Downloads stay private" to "Files stay in app storage until you export them. Use the vault for additional protection after completion.",
                "Hide older private downloads from USB" to "Shows only if you have private downloads from before version 1.2, which were kept in a folder a computer can see over USB. Moves them into Swarm Pro's internal storage.",
                "Review older downloads" to "Old transfers outside private storage are paused. Copy them inside before resuming. A magnet that had no files yet is set up again instead. Check the originals separately as they remain in their old locations.",
                "Review shared storage" to "Checks previous locations for existing items and removes empty standard Swarm Pro folders. Custom folders and files are left alone.",
                "Sort into folders" to "Puts downloads into Movies, TV, Music, Books, Pictures, Software, Games, Archives or Other, going by the files inside.",
                "Incoming Port" to "Leave at 0 unless you know you need a particular one.",
            ),
            h("Video"),
            points(
                "Play video while in background" to "Keeps the sound going when you leave the player.",
                "Resume music queue after video" to "Goes back to your music when a video ends.",
            ),
            h("Pro Setting"),
            points(
                "Auto-Shutdown" to "Closes Swarm Pro when every download has finished.",
                "Battery Saver" to "Pauses everything when the battery drops below the level you pick, unless the phone is charging.",
                "Only while charging" to "Downloads wait until the phone is plugged in.",
                "Scheduled hours" to "Only download between two times, for example 1 in the morning to 7.",
            ),
            h("Downloads"),
            points(
                "Download in order" to "Downloads from start to finish so video can play sooner. A little slower overall.",
                "Add public trackers" to "Adds trackers to eligible public torrents. Each tracker can see the torrent identifier and your connection address. Disable this if you do not want extra trackers.",
                "Tracker list" to "One address per line. Enabled trackers can also receive live count requests for public results.",
            ),
            h("Translation"),
            p("Puts English under Russian, Chinese and Japanese titles. See the topic called Translating foreign titles."),
            h("Seeding, Privacy and safety, DHT index"),
            p("Each of these has its own topic in this help."),
            go("Open Settings", "settings"),
        )),

        HelpTopic("more", Icons.Filled.MoreHoriz, "Feeds, the watchlist and the other tools", "Everything else in the side menu", listOf(
            p("Open the side menu with the three lines at the top left."),
            h("Watchlist"),
            p("Tap the bell on Search or DHT to save a query and its filters. Background checks can send the words to enabled sources, even if you saved them from DHT. When a new match appears you can get a notification."),
            h("RSS feeds"),
            p("Add a trusted HTTPS feed. Background checks contact the site about once an hour when the connection allows. The feed address may contain a private token. Keep it private."),
            points(
                "Filter" to "Words that must be in the title. Put a minus sign in front of a word to leave things out, for example ubuntu -beta.",
                "Download matches automatically" to "A matching new item can start a transfer without a separate prompt. Use this only with feeds you trust.",
            ),
            h("Create a torrent"),
            p("Share something of your own. Pick a file or folder, tap Create and seed, and Swarm Pro gives you a magnet link to send to people. The original stays where it is. Swarm Pro shares a private encrypted copy and saves the .torrent inside the app. Use Copy .torrent out to Downloads if needed. Your phone has to be on, with Swarm Pro running, for others to download it from you. Check the tracker addresses first. The new .torrent file may contain a private tracker key. The magnet link leaves keys out."),
            h("Browser"),
            p("Enter an HTTPS address or search using DuckDuckGo. The house icon saves the current address as your start page. Avoid saving addresses with private tokens. Review each browser transfer and tap Add or Cancel."),
            h("About and backup"),
            points(
                "Save encrypted backup" to "Choose a destination and set a separate password of 12 to 128 characters. Keep it safe. The .swpbackup file holds torrent links, sources, API keys, feeds, watchlist and selected settings. Private torrents are saved without their trackers, so add those again from their .torrent files. Downloaded files, the vault, app lock and proxy credentials are excluded.",
                "Restore encrypted backup" to "Pick your file, enter its password, review the contents and tap Import. Restoring can start transfers and background checks. Saving and restoring require fresh identity verification when app lock is on.",
                "Import older JSON" to "Use only a backup you made. Old files can expose API keys and links. Legacy import skips torrents and feeds, and leaves newly added sources disabled. Review the watchlist and remove old copies you no longer need.",
                "Check for updates" to "Contacts torusapps.com to check for a new release.",
                "Last crash report" to "View the limited diagnostic information kept on this phone. Review any details before sharing them.",
            ),
        )),

        HelpTopic("pro", Icons.Filled.WorkspacePremium, "Swarm Pro extras", "App lock, VPN guard, casting, stats and the rest", listOf(
            p("Use Settings to choose your privacy, download and playback options."),
            h("Privacy (Settings, Privacy and safety)"),
            points(
                "App lock" to "Fresh installs require setup. Updating preserves your previous lock choice. When enabled, Swarm Pro locks five seconds after the app goes out of sight and hides screenshots and recent-app previews. Downloads can continue. Keep your PIN or password safe. Clearing app data removes private files, settings and vault access.",
                "Wrong tries" to "From the 4th wrong PIN or password in a row, each try makes you wait longer (30 seconds, then 1, 5, 15, 30 and 60 minutes, then 3 hours), and restarting the phone doesn't cut the wait short.",
                "Erase all private data" to "Review both confirmations before erasing your private downloads, vault, private records, DHT index and settings. Public files, manually saved backups and external copies remain.",
                "Erase after 10 wrong tries" to "Optional. Ten consecutive wrong attempts trigger deletion of the vault, private downloads, history, feeds, sources, credentials, the DHT index and most settings. Public files remain. After cleanup, tap Acknowledge and close. Reopen Swarm Pro, review network protections and reconfigure any proxy before reconnecting.",
                "Change PIN or password" to "Verify your identity, then choose a new PIN or password. Your sealed files stay in the vault.",
                "Unlock with fingerprint" to "Needs a strong fingerprint or face unlock. It releases the same vault key as the PIN or password. Adding a new fingerprint to the phone turns it off until you turn it on again. Not available while the fingerprint step is on.",
                "Fingerprint step on unlock" to "This extra step requires Android authentication as well as your PIN or password. Removing or resetting the phone’s screen lock can delete the key needed to open the vault. Only enable it if you intend to keep your device lock.",
                "Seal downloads into the vault" to "Choose when sealing starts. Sealing stops the torrent from sharing the sealed files. After seeding ends leaves the files unsealed while seeding. Off requires manual sealing. Keep free space available and check for any pending cleanup.",
                "Strength meter" to "Use the estimate as a guide. Choose a long, unique password and keep it safe.",
                "Recovery" to "If protected settings cannot be read, transfers are blocked. Restart and try again before considering any reset. Clearing Android app data permanently removes your private files and vault access.",
                "History and settings" to "Swarm Pro encrypts settings and private records on the phone. With app lock enabled, search and play history also require an unlock. Hardware protection depends on your phone. Check Settings for warnings.",
                "VPN guard" to "Automatic warns when you have no VPN and remembers a detected VPN. Strict requires one from the start. See Privacy and staying safe for limits and exceptions.",
                "Check public IP" to "After confirmation, ipinfo.io reports the IP of one HTTPS request. Torrent traffic may follow a different route.",
                "SOCKS5 proxy" to "Save the host, port and credentials together. An invalid or unavailable proxy blocks supported connections. Changing the host, port or username clears the saved password. SOCKS5 alone does not encrypt traffic.",
            ),
            h("Downloading"),
            points(
                "Second speed limits" to "Settings, Bandwidth. A second, slower set of limits, used between set hours or when you tap the speed button at the top of the Torrents tab.",
                "Storage guard" to "Settings, Bandwidth. Pauses downloads when the phone is nearly full (1 GB to start with), and carries on when space is freed.",
                "Duplicate warning" to "If you add a torrent you've downloaded before, Swarm Pro tells you when, and if it's already in your list it says so instead of adding it twice.",
                "Watch folder" to "Swarm Pro reads .torrent files from an existing watch folder and leaves them there. Each new file can start a private download automatically. Use a location only trusted apps can write to. Review the folder for any files that could not be processed.",
                "Reorder the queue" to "On the Downloading tab, drag the handle on the left of a torrent up or down. The one at the top downloads first.",
                "Remove when finished seeding" to "Settings, Seeding. Takes finished torrents off your list once they've done seeding. The files stay.",
            ),
            h("Watching and listening"),
            points(
                "Cast to TV" to "Choose Cast to TV on the video and select a trusted receiver on the same private Wi-Fi. Video travels unencrypted on the local network. Casting is unavailable on a VPN or proxy. Locking the app or changing networks stops the stream, though the TV can keep buffered video.",
                "Album covers" to "The Music tab shows the picture inside each song, or a cover.jpg or folder.jpg in its folder.",
                "Stats" to "In the side menu. How much you've downloaded and uploaded, your ratio, and a chart of the last 12 months. Counted on the phone only.",
            ),
            go("Open Settings", "settings"),
        )),

        HelpTopic("fix", Icons.Filled.Build, "When something is not working", "The usual causes, and what to do", listOf(
            h("A torrent sits at 0%, or says Finding details…"),
            points(
                "Nobody is sharing it" to "Look at the seeders. If it is 0 or not known, it may never start. Try a different result.",
                "You are on mobile data" to "Wifi Networks Only is on to protect your data. Connect to Wi-Fi.",
                "The VPN guard is holding things" to "Reconnect the expected VPN, or check the SOCKS5 proxy settings. Strict requires a VPN. For Automatic, review any warning on Torrents before choosing to continue without a VPN.",
                "Scheduled hours or Only while charging is on" to "It is waiting for the right time, or for the charger.",
            ),
            h("It is slow"),
            p("Speed depends on how many seeders there are and how fast they are, not on Swarm Pro. Check Download speed in Settings is set to No limit (slid right to the end). On the torrent's page, tap the three dots, then Ask trackers again."),
            h("Downloads stop when the screen is off"),
            p("Android is putting Swarm Pro to sleep. Open Android Settings, Apps, Swarm Pro, Battery, and choose Unrestricted."),
            h("I cannot find my files"),
            p("Private downloads appear in Swarm Pro. Check the Vault if automatic sealing is on. For earlier public downloads, use Review shared storage in Settings."),
            h("Search shows nothing"),
            p("Check at least one source is switched on, under Search sources. Try fewer words. The built-in sources only hold free material, so a search for a new film will find nothing there."),
            h("A website source shows nothing"),
            p("See the end of the topic called How to add a website as a source."),
            h("The DHT index is not growing"),
            p("See the tip at the end of the topic called The DHT tab."),
            h("Swarm Pro will not open a file"),
            p("Swarm Pro may block executable files. For private files, use a built-in viewer or export a copy if you trust the receiving app."),
        )),
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HelpScreen(nav: NavHostController) {
    var query by remember { mutableStateOf("") }
    var open by remember { mutableStateOf((Ui.helpTopic ?: "").also { Ui.helpTopic = null }) }
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val shown = if (words.isEmpty()) Help.topics else Help.topics.filter { t -> words.all { t.text.contains(it) } }

    BackPage("Help", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 28.dp)) {
            Text("How to use Swarm Pro. Tap a heading to open it.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 14.dp))
            OutlinedTextField(query, { query = it }, singleLine = true, shape = RoundedCornerShape(22.dp), placeholder = { Text("Search the help") },
                leadingIcon = { Icon(Icons.Filled.Search, null) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = {}),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp))
            if (shown.isEmpty()) Text("Nothing in the help matches those words. Try one word, such as seeders or Jackett.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp))
            for (t in shown) androidx.compose.runtime.key(t.id) {
                val isOpen = open == t.id || (words.isNotEmpty() && shown.size == 1)
                // Opening a topic low down the list would leave its text off the bottom of the screen, so bring it up.
                val req = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                androidx.compose.runtime.LaunchedEffect(isOpen) { if (isOpen) { kotlinx.coroutines.delay(320); try { req.bringIntoView() } catch (e: Exception) { } } }
                Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp).then(Modifier.bringIntoViewRequesterCompat(req)), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column {
                        Row(Modifier.fillMaxWidth().clickable { open = if (open == t.id) "" else t.id }.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(t.icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                                Text(t.title, fontSize = 16.sp, fontWeight = FontWeight.Bold, lineHeight = 20.sp)
                                Text(t.summary, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 17.sp)
                            }
                            Icon(if (isOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (isOpen) "Close" else "Open")
                        }
                        AnimatedVisibility(isOpen) { Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { t.bits.forEach { HelpBitView(it, nav) } } }
                    }
                }
            }
        }
    }
}

@Composable
private fun HelpBitView(b: HelpBit, nav: NavHostController) {
    val body = MaterialTheme.colorScheme.onSurface
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    when (b) {
        is HelpBit.P -> Text(b.text, fontSize = 15.sp, lineHeight = 22.sp, color = body, modifier = Modifier.padding(top = 8.dp))
        is HelpBit.H -> Text(b.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 18.dp))
        is HelpBit.Steps -> Column(Modifier.padding(top = 6.dp)) {
            b.items.forEachIndexed { i, s ->
                Row(Modifier.padding(top = 8.dp)) {
                    Box(Modifier.size(24.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) { Text("${i + 1}", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary) }
                    Text(s, fontSize = 15.sp, lineHeight = 22.sp, color = body, modifier = Modifier.padding(start = 12.dp).weight(1f))
                }
            }
        }
        is HelpBit.Points -> Column(Modifier.padding(top = 4.dp)) {
            b.items.forEach { (k, v) ->
                Column(Modifier.padding(top = 10.dp)) {
                    Text(k, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = body, lineHeight = 20.sp)
                    Text(v, fontSize = 14.sp, lineHeight = 20.sp, color = soft)
                }
            }
        }
        is HelpBit.Example -> Column(Modifier.padding(top = 12.dp)) {
            Text(b.label, fontSize = 13.sp, color = soft)
            Surface(Modifier.fillMaxWidth().padding(top = 4.dp), shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surface) {
                SelectionContainer { Text(b.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace, lineHeight = 19.sp, color = body, modifier = Modifier.padding(12.dp)) }
            }
        }
        is HelpBit.Tip -> Surface(Modifier.fillMaxWidth().padding(top = 14.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
            Row(Modifier.padding(12.dp)) {
                Icon(Icons.Filled.Lightbulb, null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(20.dp))
                Text(b.text, fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.padding(start = 10.dp))
            }
        }
        is HelpBit.Go -> OutlinedButton(onClick = {
            if (b.route == "home") { Ui.tab.value = b.tab; nav.popBackStack("home", false) } else nav.navigate(b.route)
        }, shape = RoundedCornerShape(24.dp), modifier = Modifier.padding(top = 16.dp)) { Text(b.label) }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.bringIntoViewRequesterCompat(r: androidx.compose.foundation.relocation.BringIntoViewRequester): Modifier = this.then(Modifier.bringIntoViewRequester(r))

/** The row that opens the help, used at the top of Settings and on the screens the help explains. */
@Composable
fun HelpLink(nav: NavHostController, label: String, sub: String, topic: String? = null) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.fillMaxWidth().clickable { Ui.helpTopic = topic; nav.navigate("help") }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Filled.HelpOutline, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(26.dp))
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(sub, fontSize = 13.sp, color = MaterialTheme.colorScheme.onPrimaryContainer, lineHeight = 17.sp)
            }
            Spacer(Modifier.width(6.dp))
        }
    }
}
