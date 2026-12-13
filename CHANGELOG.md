# Changelog

All notable changes to Stream Arc TV are listed here. The section for each
version is shown to users inside the app when an update is available.

## v1.1.5 — 2026-12-13

### Fixed
- Channels giving up after about 15 seconds with "the provider is not sending this channel" on home networks whose router or DNS filter blocks one of the provider's video servers. The provider spreads channels over several servers and the others still work, so the app now keeps trying (as it did before 1.0.99) instead of stopping early.
- Some TV boxes being mistaken for a PC emulator, which made them decode all video in software and use a slower way of drawing the picture.

## v1.1.4 — 2026-12-13

### Fixed
- Small reliability improvements.

## v1.1.3 — 2026-12-12

### Changed
- Removed the "your internet connection is blocking this channel's video server" check added in 1.0.97. It stopped a channel at once when the video server's name led to a home-network address, and at least one box whose channels had played before then stopped playing them. Such a channel is now retried and tried in the other stream format the way it was before 1.0.97.

## v1.1.2 — 2026-12-11

### Changed
- Channels and videos in 720p or smaller (H.264) are now decoded by the app's software decoder instead of the box's hardware one. On the 4K boxes the hardware decoder could restart the whole box while such a channel was playing (seen on CA: CP24 HD); the same channel played without a restart on the software decoder. 1080p and 4K stay on the hardware decoder. If the software decoder cannot keep up on a device, the app goes back to the hardware one for that channel by itself.

### Fixed
- A box that was switched off or unplugged while a channel was playing being reported as "restarted while playing" the next time it was turned on, with the hours it spent switched off counted as viewing time.

## v1.1.1 — 2026-12-09

### Fixed
- Skipping back in a film or episode stopping the picture for up to eight seconds. The player kept nothing it had already played, so every skip back reopened the stream. It now keeps the last few seconds, and a skip back carries on almost at once.
- The "Resume from…" question opening with nothing highlighted, so OK on the remote did nothing until an arrow was pressed. It now opens on Resume.
- The remote's highlight being lost when coming back from a film or episode. On the Video on Demand home, a show's episode list and the poster grid, it had jumped to the side menu or the back arrow and you had to find your place again. It now stays on the poster or episode you opened.
- Left from the first poster of a row on the Video on Demand home sometimes jumping to a poster in the row above instead of going to the side menu.
- Holding Down in the poster grid throwing the highlight out of the grid when it scrolled faster than the posters could be drawn.
- A row on the Video on Demand home that had been scrolled sideways showing up scrolled on a different row, or forgetting its place, after scrolling up and down.
- The Video on Demand home scrolling in jerks: one step in four was slow to draw, because each row of posters was rebuilt from nothing as it came on screen.
- The highlighted entry of the Video on Demand side menu (Search, Categories, Downloads, Profile) showing pale text on a white pill, which was hard to read.
- A show's page opening with the highlight on the back arrow. It now opens on the episode to watch next: the one in progress, or the first unwatched one after the last you watched.
- Posters on the Video on Demand home sitting at uneven heights depending on how long each title was.
- The large banner on the Video on Demand home showing a slice through the middle of the poster; it now shows the upper part, where the faces and title usually are.
- Genre rows ("Action movies", say) labelling each poster with a different genre; they now show the row's own.
- "Similar" on a film or show page listing the same title twice when the provider carries two copies of it.

### Changed
- Back on the remote while the player's controls are showing now puts the controls away; a second press leaves the player. This applies to live channels as well as films and episodes.
- Films and episodes use a slightly smaller buffer on boxes with 2 GB of memory or less, to leave more room during 4K playback.

## v1.1.0 — 2026-12-09

### Fixed
- Boxes restarting themselves during long viewing with the rewind buffer on. Once the buffer was full, the app deleted an 8 MB piece of recording and created a new one every few seconds, on top of recording non-stop, and some boxes restarted 20 to 40 minutes into that, with normal temperature and memory. A full buffer now reuses its oldest pieces in place, so the box's storage no longer has to free and reallocate space continuously.

## v1.0.99 — 2026-12-08

### Fixed
- Short "Buffering" pauses when watching a channel right at live. A newly opened channel plays only two or three seconds behind the newest video, so any hiccup in the provider's delivery stopped the picture. For the first few minutes the player now plays very slightly slow (about 3%, with the sound at its normal pitch) until it has several seconds in hand, then carries on at normal speed.
- One stall turning into a string of them. After a stall the player carried on with a single second in hand and ran dry again at once; it now waits for about three seconds of video first.
- The TV guide scrolling in jerks. Every step took two to three times as long to draw as a smooth scroll allows; moving through the channels is now much smoother. The panel above the grid follows the highlight a moment after it stops moving.
- A channel that is down at the provider leaving the screen on "Buffering" for minutes. If a channel does not answer at all, the player now says so after about 15 seconds, with a Retry button, instead of trying for a minute and a half and then starting over several times.
- "Buffering…" showing over the picture while a channel was paused.
- A channel that had only just been opened reading "0:19 behind live" on providers that send the first seconds of a channel in one burst. Nothing had been rewound; it now reads LIVE.
- Opening a channel full screen from the guide's preview could be refused on accounts that allow one connection, because the preview had only just let go of it. The player now gives the provider a moment first.
- The "behind live" time reading far too high after a channel had stalled or been restarted by the provider (ten seconds behind could show as half a minute), which also left too small a cushion when going back to live. The player now measures this from the video itself instead of from how fast data happened to arrive.
- Skip forward while already live sometimes restarting the stream instead of being ignored, once a channel had been playing for a while.
- Plugging in or unplugging a USB or wireless keyboard, mouse or remote receiver while a channel was playing restarted the player, which threw away the rewind buffer and jumped back to live. The player (and multi-view) now carry on untouched.

## v1.0.98 — 2026-12-08

### Fixed
- Live TV losing its rewind buffer and jumping back to live. Whenever the provider dropped and restarted a channel (on some channels every few minutes), the player was sent to the live point straight away, so anyone who was paused or watching behind live lost their place. The recorded minutes are now kept: playback carries on from where you were, passes the point where the provider restarted, and stays behind live until you choose to go live.
- The same 15 seconds of a live channel playing twice (sometimes three times) when the provider dropped and restarted it. Providers restart a channel a little way back and send that video again; the player now recognises what it already has and carries on from exactly where it was, so a restart is no longer visible when you are watching behind live. If you are watching right at live there may be a short pause instead, because there is nothing new to show until the provider catches up.
- Stalls right after skipping forward to live or selecting "go live". The player was started only a second or three behind the newest video, with almost nothing in hand, and stopped to buffer again and again (three times in the first 20 seconds on a 1080p channel). It now starts about ten seconds behind the newest video, and pressing skip forward when you are already live no longer restarts the stream.
- The highlighted button in the player (skip back, skip forward, CH +, CH −, Audio & subtitles) showing as a blank white pill, with its label invisible.
- Changing channel with CH + or CH − in the player moved the highlight to "Audio & subtitles", so pressing OK again opened the track list instead of going to the next channel. The highlight now stays on the button you pressed.
- The guide's "OK again for full screen" hint staying on screen after moving to a different channel, where OK starts that channel's preview instead.

### Changed
- Live channels show a rewind bar in place of the player's clock, which read "00:00" and restarted with every skip. The bar shows how much is stored (for example "−12:30") and where you are in it, up to LIVE on the right.

## v1.0.97 — 2026-12-08

### Fixed
- Channels that can never load while the rewind buffer is on no longer make the player reconnect dozens of times a second. Once the provider's stream has been unreachable for good, the player now gets a clear "unavailable" answer and the screen's normal retry (with pauses between attempts) takes over.

### Changed
- A clear message when the home network blocks a channel's video server. Some routers and DNS filters (eero's "Block threats", for one) answer the server's name with the router's own address, so the channel just spins and fails. The app now recognises this straight away and says what to change, instead of retrying for a minute and a half.

## v1.0.96 — 2026-12-08

### Fixed
- The app freezing ("not responding") the moment a live or 24/7 channel started. When the provider's per-channel programme listings had been switched off (after many empty answers) and the channel had no entry in the downloaded guide, the "on now / up next" line under the title kept asking for the channel's programmes in an endless loop, which froze the screen as soon as the controls appeared. It now asks once per channel and simply leaves the line out when there is nothing to show.

## v1.0.95 — 2026-12-07

### Fixed
- The app freezing ("not responding") in Movies & Series, often on a movie page or right after coming back from one. Building the VOD home went over the whole catalogue on the screen's own thread (2.5 to 9 seconds with 24,000 titles on a TV box), and it also ran when a refresh finished while another screen was showing. The rows are now built in the background, only while the home is on screen, and each title's genres are worked out once instead of hundreds of thousands of times.

## v1.0.94 — 2026-12-07

### Fixed
- Nothing loading after the box restarts. Right after a restart a box's network can take a minute or two to come up, and its date starts months behind until it is set from the internet (secure connections fail until then). Screens that failed during that time stayed on their error until the box was restarted again. The home screen, channel and movie lists, VOD home and series pages now try again by themselves as soon as the connection is back and the date is right, and say so on screen.
- A clearer message when the box's date is wrong, showing the date it has.

## v1.0.93 — 2026-12-07

### Fixed
- Channels sometimes not loading when changing channel with the rewind buffer on. On accounts that allow one connection, the new channel could connect before the previous one had hung up, and the provider refused or held it. The new channel now waits (a fraction of a second, at most 3 seconds) for the previous one to close.
- A frozen picture for up to 40 seconds when the provider restarted a channel mid-programme, followed by stuttering. The player now reopens at the live point straight away, with a few seconds of slack.
- Small reliability improvements.

## v1.0.92 — 2026-12-07

### Fixed
- Changing channels with the rewind buffer on could delete the new channel's recording as it started. Every channel shared one storage folder, and clearing the previous channel's recording in the background also removed the first pieces of the next one, which showed up as playback errors and reconnects right after a channel change. Each channel now records into its own folder and only that folder is cleared.
- The app freezing ("not responding") when a channel failed to start with the rewind buffer on. Closing the failed channel's connection could wait on the provider while the screen was frozen; it now happens in the background.

### Changed
- Skipping forward or back in the rewind buffer. Each press used to reopen the stream and restart the video decoder, so skipping through adverts a press at a time did that hundreds of times an evening, which is hard on some boxes. Presses made in quick succession are now added up (the time on screen moves with each press) and the player jumps once, a moment after the last press.

## v1.0.91 — 2026-12-07

### Fixed
- A hidden second player left running after leaving the player. When closing a channel took longer than half a second (common on slower boxes), the player reported a "timeout" error during the close, and the app treated that as a dropped connection and reconnected, starting a new player, and with the rewind buffer on, a new recording of the channel, after the screen had already been left. That player kept downloading, decoding and writing to storage in the background until the app was restarted, and each one also used up one of the account's connections. Players are now only ever started while the player screen is showing, errors from a player that is being closed are ignored, and closing the screen always releases the player.
- The player's memory limit not being respected. Until 3 minutes of a movie (20 seconds of a live channel) were loaded, the player ignored its memory limit, which on a 224 MB box could run the app out of memory, and when playing back from the rewind buffer that much can load in seconds. The limit is now always enforced; playback still starts after one second.
- The log starting a new thread for every line it wrote. When storage was busy (the rewind buffer recording a channel) and the player logged many lines a second, those threads piled up. The log now uses a single writer.
- The stalled-playback check writing a log line four times a second after it had already given up.

### Changed
- Live TV and Video on Demand no longer both sit in memory. Opening Live TV lets go of the movie and show lists, and opening VOD lets go of the TV guide and channel lists. Both stay saved on the box, so switching back loads them from storage (a few seconds on a slow box) instead of downloading them again. This leaves much more memory free while a channel or movie plays.

## v1.0.90 — 2026-12-07

### Fixed
- Live TV using more and more memory the longer the TV guide was scrolled. The guide kept every channel's programme list and every logo picture for as long as it stayed open (it stays open behind the player), so scrolling through a few thousand channels could add up to hundreds of megabytes on a small box. Both are now capped, the logos are released as soon as a channel is playing, and the per-channel guide store drops old entries.
- The rewind buffer filling a box's storage. The 20, 30 and 60 minute rewind buffers are now limited to about 60% of the free space beyond the 1 GB kept back, so a high-quality channel shrinks its rewind window instead of using up the box's storage, which can make a whole unit unstable.

### Added
- While a channel plays, the log now gets one line every five minutes with memory use, free storage, the size of the rewind buffer, and the number of threads and open files, so a long session shows exactly what grows.

## v1.0.89 — 2026-12-01

### Changed
- Video on Demand home: **New Movies** and **New Series** now come right after My List, above Continue watching and the other rows.
- "New" now means genuinely new: titles released in roughly the last twelve months, newest release first (from the provider's release date, its year, or the year in the title). Before, these rows were simply whatever the provider had added most recently, which could be old films. A title with no release information at all only counts if the provider added it in the last 30 days. The Categories screen has the same New Movies / New Series group straight after Favorites, and it is what the app opens on.
- The provider's own "New Movies" / "New Series" groups are hidden so there aren't two of each (their titles are still in All).
- No extra downloads: the rows are worked out from the lists already on the box, and show at most 30 titles.

### Fixed
- The app closing when sorting the movie or show list (most noticeably in All) on boxes with limited memory. Sorting worked out each title's sort value over and over for every comparison across the whole catalogue; it now works each one out once, does the sorting off the main screen thread, and if a box still runs short of memory it keeps the list as it was instead of closing.

## v1.0.88 — 2026-11-24

### Fixed
- Slow Video on Demand home on boxes with limited memory. The "next episode" row now looks up at most six started shows, three at a time, instead of every show at once, which was slowing the page down and spiking memory. The background new-episode check now skips itself when the app is short of memory, and an out-of-memory error while loading the movie list shows a message instead of closing the app.

### Added
- The log now records why the app's previous run ended (a crash, the system reclaiming memory, not responding, and so on) on Android 11 and newer, plus how much memory is in use when the VOD home and movie pages load. This tells a silent restart from a crash the next time a log is exported.

## v1.0.87 — 2026-11-24

### Fixed
- Opening a movie going straight back to the app's home screen on boxes with limited memory. The "More like this" row on movie and show pages worked through the whole movie list in a way that ran these boxes out of memory a few seconds after the page opened, and could also start a background refresh of that list. It now only uses the list already in memory, does the matching far more efficiently and off the main screen thread, and can never take the page down: if anything goes wrong the row is simply left out.

## v1.0.86 — 2026-11-11

### Fixed
- Crashes on boxes with limited memory. The app was stopping with an out-of-memory error, both partway through a movie and while refreshing the (now very large) movie list in the background. The player's buffer now takes no more than a quarter of the app's memory instead of half, the movie and show lists are read piece by piece instead of as one huge block, and if a background refresh still can't fit it now keeps the existing list instead of crashing.
- TV guide not loading on some connections. The guide download was being cut off by the provider part-way through, and the app threw away everything it had received and kept showing an old guide. The guide now downloads over a more reliable connection type, retries once, and keeps whatever part arrived (retrying again soon for the rest). A new or partial guide now replaces an old one that has mostly expired. Channels the downloaded guide has nothing current for are now looked up individually instead of showing "No programme information".

## v1.0.85 — 2026-11-10

### Fixed
- The "Create a user" screen that appears the first time VOD is opened could not be closed. It now has "Continue without a user" (you aren't asked again; add one any time from the round icon at the top of VOD) and "Back" (returns to the main menu), and Back/Esc also leave it. On boxes the remote now reaches every button: the on-screen keyboard only opens when OK is pressed on the name box, and a name is filled in so Create can simply be pressed.

## v1.0.84 — 2026-11-06

### Fixed
- "More like this" no longer comes up short. As well as the titles The Movie Database lists as similar, it now also includes the most popular titles that share the same genres (for example kids' animation), as long as they are on your VOD, so obvious matches are no longer missed.

## v1.0.83 — 2026-11-06

### Fixed
- "More like this" is far more accurate. It now shows only titles that match what The Movie Database lists as similar, plus other titles of the same series or franchise, instead of padding the row with unrelated shows from the same genre. If nothing relevant is available the row is simply not shown.

## v1.0.82 — 2026-11-06

### Added
- Cast photos. Movie and show pages now show the cast as round photos with their names and roles, followed by a "More like this" row of similar movies or shows that are available on your VOD, below everything else.
- Weekly automatic backup. Once a week the app quietly saves a backup of everything (settings, users and their lists, watched positions, sign-ins) in its own folder and deletes the previous one, so only the newest is kept and it never fills the box. Restore it with Import in Settings.

### Fixed
- Import now also restores VOD users and each user's own watched list and My List.

## v1.0.81 — 2026-11-06

### Added
- Users on Video on Demand. Each person gets their own watched list and progress, My List, sort choice and new-episode tracking. The first time VOD is opened you're asked to make a user straight away; everything that was already watched or in My List becomes that first user's. A round avatar at the top of the VOD home switches user (or adds, renames and removes users), and with more than one user "Who's watching?" is offered each time the app starts. Users and their lists are included in Export and Import.

## v1.0.80 — 2026-11-06

### Changed
- Subscription expiry reminders and new episode alerts are now two separate switches in Settings, each with its own notification type, so either can be turned off without the other.
- The player controls now sit in one row underneath the progress bar: play/pause, skip back and forward, channel up and down, audio and subtitles, and cast. Previously the skip and channel buttons floated in the middle of the screen.
- Live TV and 24/7 channels opened from the guide now show what is on now and what is next at the top of the player, whenever the controls are up or the video is paused.

### Fixed
- On phones, the "24/7 Channels" label in the VOD menu is now centred.

## v1.0.79 — 2026-11-06

### Added
- Casting. On phones and boxes with Google Play services, the player has a Cast button. Choosing
  a Chromecast or Cast-enabled TV sends the stream there (live channels as HLS), stops it on the
  phone, and hands it back, continuing from where the TV got to, when the cast ends. The screen shows
  "Casting to …" meanwhile. The button is hidden where casting isn't available.
- Open the app when the box starts (Settings → Reminders and alerts, off by default). Android 10
  and later need "Display over other apps" allowed for the app; switching the option on opens
  that screen when it is missing.

## v1.0.78 — 2026-11-06

### Added
- Reminders. A notification a week before a subscription ends, another the day before, and one
  when it has ended, for both Live TV and Video on Demand. The app checks the account itself every
  few hours, so the date is current even when you haven't opened it.
- New episode alerts. When a show in My List gets a new episode, a notification opens that show.
- Auto-download new episodes (Settings → Reminders and alerts, off by default): new episodes of
  My List shows are downloaded by themselves overnight on Wi-Fi, ready to watch offline, and queued
  as soon as the app is opened on Wi-Fi. The existing Wi-Fi-only and delete-after-watching settings
  still apply.

## v1.0.77 — 2026-11-06

### Added
- Movie pages. Choosing a movie now opens its own page with the poster, year, rating, running
  time, genre, plot, cast and director when the provider supplies them, and buttons for Play (or
  Resume from where you stopped), Start over, Trailer, add to My List and mark watched. Holding OK
  on a movie still plays it straight away.
- Show pages show the rating, year, genre, cast and a Trailer button too.
- Sort and filter for the movie and show lists: a new button sorts by newest added, highest rated,
  newest year or A to Z, and narrows the list to one genre. The sort choice is remembered.
- A "Because you watched …" row on the Video on Demand home, suggesting unwatched titles that share
  a genre with what you finished most recently, best rated first.

## v1.0.76 — 2026-11-06

### Added
- Audio and subtitle picker in the player. A new "Audio & subtitles" button lists every audio
  track (language, channel layout, format) and subtitle track of the stream with the current ones
  ticked; choosing one switches straight away. The audio and subtitle languages you pick are
  remembered and preferred on every stream from then on.
- Automatic stream format fallback. When a live channel fails, the app now tries the other format
  (HLS or raw TS) once before showing an error, because some channels only work in one of them.
- Channel up / down in the player. Opened from the guide, the player can move to the next or
  previous channel of the list you were browsing: CH − / CH + buttons, the channel keys and Page
  Up / Down on the remote, and up / down when the controls are hidden.

## v1.0.75 — 2026-11-06

### Fixed
- Opening a live channel full screen from the guide now closes the guide's preview first. The
  preview is a second connection on the same account, and on accounts that allow only one the
  provider could refuse the full-screen stream (HTTP 403) while the preview was still open.

## v1.0.74 — 2026-11-05

### Changed
- 24/7 channels: the Video on Demand menu (Home, Search, Categories, 24/7 Channels, Downloads,
  Profile) now stays on the left instead of being replaced by a category list; the categories
  are a row above the guide, and only Favorites and the provider's 24/7 group are listed.
  The duplicate category label next to the title is gone.

### Fixed
- Channel names in the TV guide are no longer cut off after a few letters: long names take a
  second line, and the channel column is wider for 24/7 channels. This applies to Live TV too.

## v1.0.73 — 2026-11-05

### Fixed
- Show and movie names are no longer cut off. Names on posters, in the lists, on the show page,
  on the episode rows and in the guide panel now wrap onto up to three lines instead of ending
  in "…" after one, and the big banner title and the screen heading on the show and browse pages
  have room for long names too.

## v1.0.72 — 2026-11-05

### Changed
- The Video on Demand entry for the provider's 24/7 channels is now labelled "24/7 Channels".

## v1.0.71 — 2026-11-05

### Added
- 24/7 channels in Video on Demand. When the provider supplies live "24/7" channels on the
  Video on Demand account, a new "24/7" entry appears in the Video on Demand navigation (next to
  Categories). It opens the same TV guide as Live TV: category list, programme grid with the
  slot in progress first, preview, favourites, recording, the full-guide or per-channel
  programme data, and the storage buffer with pause and skip. The entry only shows when the
  provider has such channels and disappears when it doesn't.

## v1.0.70 — 2026-11-04

### Fixed
- Sign-in failing on older boxes (Android 6 and below) with "the service's server is not
  answering". Those Android versions carry an out-of-date list of trusted security
  certificates and reject servers that use newer ones (Let's Encrypt, Google), even though the
  internet works. The app now carries the missing public root certificates and uses them on those
  versions, for sign-in, the guide, video, downloads and posters. The sign-in message also now says
  plainly when a device doesn't trust a service's certificate, instead of blaming the server.

## v1.0.69 — 2026-11-04

### Fixed
- In-app updates no longer get stuck on "Waiting for network". The update was handed to
  Android's own download manager, which only runs when the system itself considers the network
  "validated"; on some boxes that check fails even though the internet works, so the download
  never started. The app now downloads the update itself, with live progress, automatic
  resume if the connection drops, and a plain-English reason if it fails.

## v1.0.68 — 2026-09-30

### Fixed
- Silent channels, round two. The app now carries its own audio decoders (FFmpeg) for the
  formats boxes so often lack or get wrong: MPEG Layer II (the "can't decode audio/mpeg-L2"
  message on the NHL channels), Dolby Digital and Dolby Digital Plus (BBC News, Sky Cinema,
  IFC, BBC America and the like, where the box's own Dolby decoder started but produced no
  sound), DTS and TrueHD. These are decoded in software on every box, so the result no longer
  depends on what decoders the box happens to ship. AAC still uses the box's decoder.
- Surround sound is mixed down to stereo inside the app, so a 5.1 channel plays the same on a
  box whose sound output only really handles two channels. Settings → Playback → "Dolby /
  surround audio" set to passthrough still sends the original bitstream to an AV receiver.

## v1.0.67 — 2026-09-29

### Fixed
- TV guide no longer floods the provider. Opening Live TV used to ask the provider for a
  programme listing one channel at a time for every channel in the list (thousands of requests,
  about four a second for twenty-five minutes on a big list), and repeated it on every visit even
  when the provider had nothing to give. Now only the first screens are fetched up front and the
  rest as you scroll, and after forty empty answers in a row the per-channel lookups are paused
  for six hours. The whole-guide download now writes what it did (channels, programmes, time,
  or the failure) to the exportable log.
- Live TV with a storage buffer: when the provider's stream stalled, the player used to reload
  from the very start of the stored buffer, throwing you back up to an hour behind live without
  warning. A reload now lands at the live point.
- Live TV with a storage buffer: after the provider dropped and re-established the stream, the
  new stream was spliced onto the old one, which confused the player's clock (hours of phantom
  buffer, then a burst of dropped frames to catch up). The player now restarts cleanly at live
  when the stream comes back, and waits through a stall for up to 90 seconds showing "Buffering"
  instead of erroring after 20.

## v1.0.66 — 2026-09-29

### Fixed
- Silent channels: channels with Dolby Digital (AC3) sound could play with no audio on boxes
  that hand the raw Dolby bitstream to the TV over HDMI when the TV can't decode it. The app
  now decodes Dolby / surround audio on the device itself, for every box regardless of its
  HDMI sound setting. A new Settings → Playback → "Dolby / surround audio" option switches
  passthrough back on for setups with an AV receiver or soundbar that decodes Dolby / DTS.
  Multi-view uses the same setting.

## v1.0.65 — 2026-09-29

### Added
- Settings → Export logs now offers "Save as a file": the log is written to the device's
  Downloads folder (and to the folder chosen for downloads, if one is set), then the exact
  location is shown. Nothing else needs to be installed on the box; open it with a file manager
  or copy it to a USB stick. Share and Copy are still there, and the crash prompt offers Save too.

## v1.0.64 — 2026-09-25

### Changed
- Sign-in and profile screens tidied.

## v1.0.63 — 2026-09-25

### Added
- "Show password" tick box on the Live TV and Video on Demand sign-in screens, so the password
  can be checked before signing in.

## v1.0.62 — 2026-09-25

### Added
- Service notice on the home screen. A banner just above the Live TV and Video on Demand buttons
  shows whatever is written in `release/announcement.json` in this repository, so a server outage
  or any other message can be posted, changed and removed at any time without anyone installing
  an update. The banner is hidden completely when there is no notice. It comes in three colours
  (info, warning, outage), can carry a title and a link, can take itself down at a set time, and
  is refreshed every time the home screen is shown and every five minutes while it stays open.
  The last notice seen is kept so it still shows while offline. See `ANNOUNCEMENT_FORMAT.md`
  for the file format; the Windows app reads the same file.

## v1.0.61 — 2026-09-18

### Added
- Plain-English failure messages everywhere the app talks to a service. Instead of a code it now
  tells you what is actually wrong: no network on the device; network but no internet; internet
  fine but the service's server can't be found or isn't answering (with the VPN / DNS hint for
  blocked providers); a failed secure connection (check date and time); a block or maintenance
  page instead of data; wrong username or password; account expired (with the date); account
  disabled; too many connections. The home screen shows the reason under the Live TV / Video on
  Demand button whenever the account check fails, and the sign-in screen, guide, catalogue and
  settings all use the same wording.
- The exportable log now records every request to the service with its outcome and timing,
  the full sign-in response (status, expiry, connection counts, server), the network type and
  flags, the internet probe result, the plain-English verdict, and for a failed stream the
  bytes received, decoder and error chain.

## v1.0.60 — 2026-09-18

### Fixed
- The round Update, Guide and Settings buttons on the home screen now show a thick white ring
  with a bright fill when the remote is on them; the Guide button's own blue outline had been
  hiding the old ring.

## v1.0.59 — 2026-09-18

### Changed
- The TV guide grid now starts at the half-hour slot in progress and drops each slot the moment
  it ends, instead of keeping the previous, finished slot on the left.

## v1.0.58 — 2026-09-18

### Added
- The app has its own time zone setting (Settings → Playback → Time zone), set to Eastern
  (Toronto / New York) by default, with the common North American zones and others to pick
  from, or "Follow the device". Every clock time follows it straight away: the TV guide grid
  and header, programme details, the home-screen clock, recording times and the recordings
  list.

### Fixed
- Times could stay on the old zone after the box's clock or zone was changed, because the app
  kept formatters created at start-up. Every time is now formatted fresh in the chosen zone.

## v1.0.57 — 2026-09-15

### Fixed
- Every choice list in the app (buffer, subtitles, layout, live format, guide source, default
  category, categories shown, hold-OK menus, refresh guide, series download options, and the
  rest) is now built from the app's own rows, so the remote's focus shows the same bright ring
  as everywhere else instead of leaving you scrolling blind.

- Signing in to Video on Demand opened the old Movies / Series grid instead of the new home
  (only the first time, until you backed out). It now opens the home straight away.

### Changed
- The About section no longer shows the update source.

## v1.0.56 — 2026-09-14

### Added
- Settings → Backup: export everything to one file (settings, favourites, hidden categories and
  channels, default category, layout, buffer, multi-view slots, watched positions, and the
  sign-in details if you tick the box) as a saved file or a share, and import it on a fresh
  install or a new box to get it all back in one go.

## v1.0.55 — 2026-09-14

### Added
- Hide individual live channels: Settings → Live TV → Channels shown lists only the categories
  you have enabled; pick one, search if you like, and untick the channels you never watch. They
  disappear from the guide, the lists and the multi-view picker. Hold OK on a channel in the
  guide for a quick "Hide channel", and "Show all" brings everything back.

## v1.0.54 — 2026-09-14

### Added
- A round "Guide" button on the home screen, next to Update, refreshes the TV guide from there:
  choose Auto, Whole guide or Lite, and the download runs with a progress dialog.

### Fixed
- The solid light-blue buttons (Check for updates now, Allow installing updates, Log out, tabs,
  Download and others) were being drawn by the Material library, which ignored the app's own
  button styles and showed no usable focus state. Buttons now use the app's styles everywhere:
  dark with an outline at rest, bright fill with a white ring when focused.

## v1.0.53 — 2026-09-14

### Fixed
- Remote focus is now obvious everywhere: settings rows and buttons (Check for updates, Allow
  installing updates, Log out, Export logs…) light up with a white ring on a brighter fill, the
  cyan Log out / primary buttons turn white with a purple ring, and every list inside a dialog
  (categories shown, default category, guide source, buffer, subtitles, folder and channel
  pickers) plus the dialog's own OK / Cancel buttons show the same white ring.
- A Refresh button at the top right of the Live TV screen asks how much guide to fetch (Auto,
  Whole guide, or Lite per-channel), remembers the choice as your guide source, and downloads
  it straight away with the progress bar in the guide panel. A new copy only replaces the old
  one if it is at least as complete.
- The TV guide now rolls forward as time passes: half-hour slots that are fully over drop off
  the left, so the grid always starts one slot before the current one instead of keeping the
  slots from when it was opened.
- On Android TV devices (NVIDIA Shield and others) every screen keeps a small extra margin
  inside the TV's overscan area, so the Live TV button and other edge content are no longer
  clipped at the side of the picture.

## v1.0.52 — 2026-09-14

### Added
- When you schedule a recording, the app checks whether Android will let it wake up and keep
  running: if exact alarms are blocked or battery optimisation is on, it explains and opens the
  right settings page (the recording is scheduled either way).

## v1.0.51 — 2026-09-13

### Fixed
- The Downloads and Recordings lists did not update while open; progress only changed after
  leaving and reopening the screen. The refresh loop was cancelling itself the moment the screen
  opened. It now runs for as long as the screen is in front, twice a second.

### Changed
- Episode codes are shown as S01E05 everywhere (episode lists, player title, Continue watching,
  Next episodes, Up next, downloads) instead of S1E5.
- After queuing a download, a prompt offers "Go to Downloads" or "Stay here".

## v1.0.50 — 2026-09-13

### Changed
- Downloaded files get clean names: episodes are saved as "Show Name - S01E05 - Episode Title"
  (or just "Show Name - S01E05" when the provider's episode title only repeats the show and the
  code), and movies drop provider tags such as [4K], (MULTI-SUB), 1080p or HEVC. Titles inside
  the app are unchanged.

## v1.0.49 — 2026-09-13

### Changed
- Home screen on a phone held sideways now fits on one screen without scrolling: smaller header,
  tighter headline, and the two big buttons are narrower so they are shorter. Tablets and TVs
  are unchanged.

## v1.0.48 — 2026-09-12

### Added
- **Auto-play the next episode.** When an episode ends, "Up next" appears with a 10-second
  countdown and Play now / Cancel; after three in a row it asks "Still watching?" first.
  Settings → Playback → Auto-play the next episode turns it off.
- **Multi-view for live TV.** The grid button on the Live TV screen opens two or four channels
  at once. OK on a tile chooses its channel (with search, favourites first), the highlighted
  tile carries the sound, and a long press offers full screen or remove. Your channel picks are
  remembered. Your provider must allow that many streams on the account.
- **Download options.** The series Download button now offers the next 3, 5 or 10 unwatched
  episodes, all unwatched, or the entire series. Settings → Storage adds "Download only on
  Wi-Fi / Ethernet" (downloads wait on mobile data) and "Delete downloads after watching".
- **Crash safety net.** If the app ever crashes, the next start offers to share or copy the log,
  which now includes the crash itself.

## v1.0.47 — 2026-09-12

### Fixed
- Updating from inside the app crashed on 1.0.44–1.0.46: the log-export feature had replaced the
  file-sharing paths the updater uses to hand the downloaded APK to Android. Both now share one
  correctly configured provider. If you are on one of those versions, install this one from the
  GitHub release page once; updates from inside the app work again after that.

## v1.0.46 — 2026-09-12

### Changed
- Live TV: the category column on TVs and landscape screens is much slimmer (long names are
  shortened with …), giving the programme grid the width it was wasting.
- Video on Demand home: the banner is capped at 40% of the screen and everything under it is
  smaller (posters, row titles, spacing), so the first row of posters is visible without
  scrolling and more rows fit on screen at once.

## v1.0.45 — 2026-09-12

### Changed
- When a title uses a format this device has no decoder for (for example HEVC 10-bit video or
  Dolby Digital Plus audio on an emulator), the player now says so within seconds, naming the
  format, with a "Try anyway" button, instead of buffering forever. If only the audio is
  unsupported the video still plays and a short notice explains why there is no sound.

## v1.0.44 — 2026-09-12

### Added
- Settings → Export logs: the app now keeps a log of playback (states, pause reasons, formats,
  decoders, loads, errors), downloads and recordings, with passwords stripped. Share it as a
  text file or copy it to the clipboard.

### Fixed
- Since 1.0.33 the player paused itself whenever Android reported audio "becoming noisy"; some
  emulators (BlueStacks) report that at stream start, which left the player paused while it
  buffered. That behaviour is removed.
- Playback on emulators such as BlueStacks: the player now detects an emulated device and uses a
  texture-backed video view with the software decoder from the start, instead of a hardware
  decoder and surface that produce no picture there.

## v1.0.43 — 2026-09-12

### Fixed
- Movies and episodes could sit "buffering" with minutes of video already downloaded and the
  play button showing paused. The resume question is now asked before the stream is opened, so
  playback never waits on it, and a watchdog now steps in when plenty is buffered but nothing
  plays: it nudges the player, then reopens the stream, then explains that the device's video
  decoder is not producing a picture rather than spinning forever.
- The line under the spinner now also names the video format, resolution and decoder in use and
  whether a picture has been produced.
- When the device's hardware decoder never draws a frame (emulators such as BlueStacks, some
  boxes), the player automatically reopens the title with the software decoder.
- The Video on Demand home was blank on an upright phone: the rows area was sized for the side
  rail and collapsed to nothing once the navigation became a row of tabs.

## v1.0.42 — 2026-09-12

### Fixed
- Movies and episodes could sit on "0 B received": a download paused for playback still held
  its connection open in the app's keep-alive pool, and the provider counted it as your one
  allowed stream, so the player's request was left waiting. Paused downloads now close their
  connection outright and the player drops any idle provider connections before it asks for a
  stream.
- The "received" figure under the spinner now counts live instead of only when a file finished.
- Connections to the provider are cut the moment playback stops or a download or recording
  finishes, and every stream request asks the server not to keep the connection alive, so the
  account's stream slot is free straight away for the next thing you open.

## v1.0.41 — 2026-09-12

### Changed
- While the spinner is up for more than a few seconds it now shows how much data has arrived,
  how long it has been waiting and any network error (timed out, refused, can't connect), so a
  stalled stream is understood at a glance instead of spinning silently.
- Buffer time thresholds again take priority over the memory ceiling when deciding when to
  start, matching the settings the app used before the buffer options were added.

## v1.0.40 — 2026-09-12

### Changed
- Playback starts, and resumes after a stall, as soon as one second of video is ready on every
  buffer level. The buffer keeps filling ahead while you watch.

### Fixed
- Pressing play while a download was running could spin for minutes: most providers allow one
  stream per account and the download was holding it. Downloads now pause the moment you open
  the player ("Paused while you watch") and carry on from where they stopped when you leave.
  If the provider still refuses a stream, the player says so within seconds instead of
  buffering, with the reason (for example HTTP 458, too many streams).

## v1.0.39 — 2026-09-12

### Fixed
- Bigger buffer sizes made you wait before anything played (Huge waited for 6 seconds of video
  to start and 12 after a stall). Playback now starts as soon as about 2 seconds are ready on
  every level; the buffer size only changes how far ahead the app keeps downloading.

## v1.0.38 — 2026-09-12

### Added
- New Video on Demand home in the style of a streaming service: a featured banner that rotates
  through what's new (Play / Open and My List), then rows for Continue watching (with time left),
  Next episodes for series you have started, My List, New movies, New series, and the most
  common genres for movies and series. Hold OK on any card for play, favorites, download and
  watched options. "See all" on a row opens that group in the grid browser.
- Home, Search, Categories, Downloads and Profile sit in a side rail on TVs and landscape, and
  as a row of tabs on an upright phone. Categories and Search open the existing grid browser
  with every provider category, genre group and the search box, so nothing is lost.

### Fixed
- Opening Movies or Series with the catalogue already on disk lost the genre groups from the
  category list until the next refresh.

## v1.0.37 — 2026-09-12

### Added
- Movies, episodes and downloaded files remember where you left off. Opening one again asks
  whether to resume from that point or start over. Posters and episode rows show a progress bar,
  and a tick once watched (near the end counts as watched). Hold OK on a movie or episode for
  "Mark as watched" / "Mark as unwatched".
- Subtitle control: Settings → Playback → Subtitles chooses whether subtitle tracks are shown by
  default (now off unless you turn them on), and the player's CC button lets you pick a track or
  turn them off while watching. Your choice in the player is remembered.

### Fixed
- The Downloads list fell far behind the real progress. Each row was asking Android for its
  folder's name on every refresh; that is now looked up once, the list reads progress directly
  from the download service twice a second, and shows percentage, size and current speed.

## v1.0.36 — 2026-09-12

### Changed
- The playback buffer now defaults to Huge (10 minutes ahead) on every device. It is still capped
  to half of the memory Android gives the app, so smaller boxes automatically get as much as
  they can hold. Anyone who already picked a size keeps their choice.
- Downloads and recordings no longer ask where to save each time. The folder picker appears
  only the first time (or if the saved folder is no longer reachable); after that everything
  goes to the saved folder until you change it under Settings → Downloads & recordings.

### Fixed
- Season and whole-series downloads failing with "Failed": episodes were downloaded two at a
  time and most providers only allow one connection per account. Downloads now run one after
  another, and any download that is refused or cut off is retried automatically (up to six
  attempts with growing delays), resuming from where it stopped when the provider allows it.
  While waiting to retry the item shows the reason and the countdown. A download that still
  fails after that is cleared from the Downloads list together with its partial file; the
  failure notification tells you why. The list shows the remaining queue in order.

### Added
- "Delete all" button at the top of the Downloads and Recordings lists, with a confirmation
  that says how many items go and whether any in-progress or scheduled ones will be cancelled.

## v1.0.35 — 2026-09-12

### Fixed
- Live video could freeze after 20–30 seconds while the sound carried on, then jump ahead. The
  MPEG-TS fast-start flags, the back buffer and the fixed HLS live offset added in 1.0.33 are
  removed; playback is back on ExoPlayer's proven defaults, with only the buffer sizes and the
  no-catch-up pause kept.

### Added
- Skip back and forward 10 seconds on live TV: on-screen « 10 s / 10 s » buttons on phones, and
  left/right on the remote (or the rewind / fast-forward keys) while the controls are hidden.
  HLS channels skip within the provider's window; with a stored buffer you can skip anywhere in
  what has been kept. A plain MPEG-TS channel without a stored buffer explains why it cannot.

### Changed
- The buffer setting is now "Playback buffer (live TV & VOD)": the chosen size applies to movies
  and series as well as live channels. The storage options give VOD the Huge memory buffer.

## v1.0.34 — 2026-09-12

### Added
- Live TV buffer options of 20 minutes, 30 minutes and 1 hour. These keep the channel on device
  storage (the app cache) rather than in memory, so you can pause for up to an hour and pick up
  where you left off. Choosing one shows a notice about storage use and your current free space;
  the app always leaves at least 1 GB free, drops the oldest video first, and deletes the cache
  when you leave the channel.
- While a storage buffer is in use the connection to the provider is kept alive and re-tried by
  the app itself, so short outages no longer interrupt what you are watching.

### Changed
- The LIVE badge now switches to "Paused" or "behind live" (amber) the instant you pause or
  rewind, shown whenever the player controls are up.

## v1.0.33 — 2026-09-12

### Added
- Settings → Playback → **Live TV buffer**: Small, Normal, Large, Very large or Huge (up to 10
  minutes ahead). Bigger buffers ride out patchy connections and let you pause for longer. Huge
  buffers are capped to what the device's memory can safely hold.
- Pause on live TV now keeps your place: the app keeps filling the buffer while paused and play
  resumes exactly where you stopped, without creeping or snapping back to live. The top-right
  badge shows LIVE or how far behind you are; select it to jump back to live.
- The buffering spinner now shows how many seconds are ready, and dropped live connections
  reconnect on their own (up to four tries) before showing the Retry button.

### Changed
- Live playback starts slightly behind the live edge so there is always video ready ahead, uses
  faster MPEG-TS start-up, hardware-decoder fallback, more download retries and network wake
  locks so the stream does not stall when the device dozes.

## v1.0.32 — 2026-09-12

### Changed
- TV guide on phones held upright: categories stay as a row across the top, the channel column
  is slimmer with smaller logos, and the top panel is shorter, giving the programme grid more of
  the screen.

## v1.0.31 — 2026-09-12

### Changed
- The guide download asks the provider for compressed data and reports the real amount sent
  over the network.
- When the provider's whole-guide file is oversized (over 60 MB), the app stops downloading it
  and fills the guide channel by channel instead, fetching only the channels you actually list.
  Settings → Live TV → TV guide source lets you force either method.

## v1.0.30 — 2026-09-12

### Changed
- The TV guide no longer gets lost: the last good guide is kept on the device and shown
  immediately (even after a restart or with no network), it is refreshed quietly in the
  background after three hours while the old one stays on screen, a download that comes back
  empty or half-built (as panels do while regenerating their EPG) is ignored and retried later,
  and a channel's programmes are never wiped by a failed lookup. The saved guide covers two days.

## v1.0.29 — 2026-09-12

### Fixed
- Guide download progress now always shows a total and a percentage with a filling bar. When the
  provider doesn't report the file size, the size from the previous download is used as the
  estimate (shown with a ~), with a sensible guess the very first time.

## v1.0.28 — 2026-09-12

### Changed
- Movies and Series open faster: the category list appears at once, genre groups are added as
  soon as the catalogue arrives, and the catalogue is kept on the device so later visits are
  instant (refreshed quietly in the background when it is more than 30 minutes old).
- The guide download shows real progress: megabytes received, a percentage when the provider
  reports the file size, and a clearly visible bar. Filling in channels afterwards runs several
  at a time, so that stage is much quicker.

## v1.0.27 — 2026-09-12

### Added
- First-time setup: right after choosing the layout, the app asks to be allowed to install
  updates and opens that exact system setting, so a new box is ready before its first update.
  The same setting can be opened later from Settings → Updates.
- Genre categories for Series (and Movies when the provider supplies genres): Comedy, Action,
  Drama and so on are built from each title's genre information and listed ahead of the
  provider's own groups, so a provider that only offers A–Z groups still gets a proper genre list.

## v1.0.26 — 2026-09-12

### Changed
- Movies and Series list every category the provider attaches to its items, even ones the
  provider's category list leaves out, and items that belong to several categories appear in
  each of them.
- Settings → Category diagnostics shows what the provider returns (categories listed, items,
  category ids used but not listed) to help track down missing categories.

## v1.0.25 — 2026-09-12

### Fixed
- With a remote, the focused Movies / Series / Downloads tab (and category chip) is now solid
  white with dark text, so it is obvious which one is highlighted; the active one stays cyan.

## v1.0.24 — 2026-09-12

### Added
- Live preview in the TV guide: pressing OK on a channel plays it in the small box at the top
  left while you keep browsing; pressing OK on the same channel again goes full screen, and
  backing out of full screen returns it to the box.

## v1.0.23 — 2026-09-12

### Changed
- The TV guide shows about two hours across the screen instead of four, so programme titles have
  room to be read. Scroll right for later times.

## v1.0.22 — 2026-09-12

### Changed
- The TV guide shows a progress bar in its top panel while the listing downloads and fills in,
  with a channel count, so it's clear it isn't stuck. Browsing keeps working meanwhile.
- The automatic default category is "General Streams" (falling back to any "General" category,
  then All).

## v1.0.21 — 2026-09-12

### Added
- Settings → Live TV: switch off categories you don't use (their channels disappear from the
  guide, All and search) and choose the category the guide opens on: any category, Favorites or
  All. By default it opens on the provider's "General" category when there is one.

### Changed
- The recording hour wheel runs through the whole day (11 AM rolls into 12 PM, 11 PM into
  12 AM of the next day) instead of a separate AM/PM switch.

## v1.0.20 — 2026-09-12

### Fixed
- The recording time wheels could not be turned by touch. Start and End are now plain hour,
  minute and AM/PM wheels that work by finger and with the remote.

## v1.0.19 — 2026-09-12

### Changed
- Recording is set by start and end clock times, to the minute (for example 7:00 PM to 8:00 PM).
  A start time already past means tomorrow; an end before the start rolls into the next day.
- The Recordings screen shows a notice at the top with what is recording now and what is
  scheduled, ahead of finished recordings.
- Portrait phones: the Movies / Series / Downloads tabs sit on their own full-width row instead
  of being squeezed into the top bar.

## v1.0.18 — 2026-09-12

### Added
- Live TV recording: hold OK on a channel in the guide and choose Record. Pick a start time (now
  or later, in 5-minute steps), a duration (5-minute steps), and the folder. Scheduled recordings
  start on their own, even if the app is closed. A Recordings section on the home bar lists them
  with progress, Play and Delete.
- Download whole series or seasons: hold OK on a series poster for "Download entire series", or
  use the Download all / per-season buttons inside a series.
- Downloads tab next to Movies and Series.
- Real folder choice: downloads and recordings save to a folder you pick from the device's
  storage (the picker remembers your choice; change it any time under Settings → Storage or from
  the Downloads / Recordings screens).

### Changed
- Downloads now run inside Stream Arc TV with a progress notification, so they can be cancelled
  and saved anywhere.

## v1.0.17 — 2026-09-12

### Added
- Downloads: hold OK on a movie or an episode and choose Download. You pick where to save it
  (inside the app, or the device's Downloads folder), and the Downloads section on the home screen
  lists every download with progress, Play and Delete.

### Changed
- Phones held upright: the category list becomes a row of chips above the content, so movie and
  series posters use the full width and are no longer narrow.

## v1.0.16 — 2026-09-12

### Changed
- Movies and Series load their whole catalogue once (kept for 30 minutes), so switching categories
  is instant.
- Movies and Series open on a new "Recently added" section showing the newest titles first; "All"
  and the provider's categories follow it.
- Posters are shown whole at their 2:3 shape instead of being cropped or stretched.
- Rotating the phone no longer resets anything: every screen keeps its state.
- The TV guide fills in for every channel in the list right after opening, matching channels to
  the downloaded listing by id or by name and fetching the rest in the background, so scrolling
  never waits.

## v1.0.15 — 2026-09-12

### Changed
- The TV guide now downloads the whole programme listing in one go when it opens and keeps it for
  30 minutes, so scrolling through channels is seamless instead of loading each row on the way.
  Channels missing from the listing still fall back to a per-channel lookup.

## v1.0.14 — 2026-09-12

### Fixed
- Phone portrait home: the card icon and chevron were drawn far too large and pushed the text out of
  the cards. They are now fixed-size and sit inside the card like the design.

## v1.0.13 — 2026-09-12

### Changed
- Home backdrops are the full-size scenery images: the portrait version on phones held upright, the
  wide version on TV and phones in landscape.
- Phone cards use the supplied card artwork: tall cards side by side in portrait, wide cards side by
  side in landscape, at the artwork's own proportions.

## v1.0.12 — 2026-09-12

### Changed
- Phone home: Live TV and Video on Demand are now two full-width cards stacked at the wide
  proportion of the card artwork, with icon, title, expiry and chevron inside, so they no longer
  cover the scenery.

## v1.0.11 — 2026-09-12

### Changed
- Live TV is now a real programme grid: channels down the side with logos, a time ruler with a
  "now" marker, programme blocks sized by duration, and a details panel showing the focused
  programme's picture, time and description. Move with the remote, press OK to watch, hold OK for
  favorites; touch and drag to scroll on phones.
- Home screen uses the original design artwork: the scenery backdrop, card images, round Update and
  Settings buttons and the bottom-bar icons. TV/tablet layout is smaller so the scenery and headline
  stay visible; phone cards are shorter and squarer, and the phone home scrolls in landscape.
- Content no longer sits under the phone's status bar or notch.
- Movies / Series tabs are a clear segmented control with readable labels.

## v1.0.10 — 2026-09-12

### Fixed
- "Check for updates" now reads the update feed through the GitHub API, which is not cached, so a
  new release is offered immediately instead of up to five minutes later. The 1.0.9 workaround
  turned out not to bypass the cache.

## v1.0.9 — 2026-09-12

### Fixed
- Attempted cache bypass for "Check for updates" (superseded by 1.0.10).

## v1.0.8 — 2026-09-12

### Added
- New home screen for both TV/tablet and phone: night-sky backdrop, headline, circular Update and
  Settings buttons with labels, Live TV and Video on Demand cards, and a Home / Search /
  Downloads / Profile bar.
- First launch asks whether the device is a phone or a TV/tablet and picks the matching layout;
  it can be changed any time under Settings → Display.
- Video on Demand has Movies and Series tabs. Series open to a season/episode list; tapping an
  episode plays it.
- Live TV now opens as a TV guide: every channel shows what's on now with a progress bar and
  what's next, and the panel above the list shows the focused channel's programme details and
  upcoming shows.
- Favorites: hold OK (long-press) on any channel or movie for a menu with Play and
  Add / Remove favorites. A ★ Favorites category sits at the top of the list and is opened first
  when you have favorites.

### Changed
- Search box text now sits properly inside its field (Live TV and Video on Demand).

## v1.0.7 — 2026-09-12

### Changed
- New launcher icon, TV banner and in-app wordmark based on the Stream Arc TV logo, with the white
  backdrop removed so it sits cleanly on the dark theme; accent colours now match the logo.
- Updater now reads the signed `release/update.json` feed from this repository, compares the
  Android version code, and downloads the APK named in the feed from the matching GitHub release.
- Update downloads show a progress dialog and are verified against the feed's SHA-256 and size
  before Android is asked to install them.
- Release workflow publishes `Stream-Arc-TV-<version>.apk` and writes the update feed back to `main`.

## v1.0.0 — 2026-09-12

### Added
- Home screen with two big buttons: **Live TV** and **Video on Demand**.
- Separate Xtream Codes sign-in for each service (username + password only) with the server addresses built in.
- Account expiry date shown under each button once you're signed in.
- Stay signed in until you log out from the profile screen or Settings.
- Live TV: category list, channel list, search, HLS/MPEG-TS playback.
- Video on Demand: category list, poster grid, search, movie playback.
- Built-in player (ExoPlayer) with retry on failure.
- Settings: auto-update toggle, live stream format, account sign-out, version info.
- Update button that checks GitHub Releases, shows the changelog, downloads and installs the new APK, with a **Skip this version** option.
- Works on Android TV / Fire TV (remote/D-pad) and phones/tablets (touch).
