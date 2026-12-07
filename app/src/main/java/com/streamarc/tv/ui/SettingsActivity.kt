package com.streamarc.tv.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.streamarc.tv.BuildConfig
import com.streamarc.tv.R
import androidx.lifecycle.lifecycleScope
import com.streamarc.tv.data.Category
import com.streamarc.tv.data.ContentKind
import android.text.format.Formatter
import com.streamarc.tv.data.BufferLevel
import com.streamarc.tv.data.Prefs
import com.streamarc.tv.data.XtreamApi
import kotlinx.coroutines.launch
import com.streamarc.tv.data.Service
import com.streamarc.tv.databinding.ActivitySettingsBinding
import com.streamarc.tv.player.TimeshiftServer
import com.streamarc.tv.transfer.Folders
import com.streamarc.tv.transfer.TransferType
import com.streamarc.tv.update.UpdateChecker

class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    private lateinit var prefs: Prefs
    private val picker = FolderPicker(this)

    // ---- Backup / restore --------------------------------------------------
    private var pendingExport: String? = null
    private val saveBackup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val json = pendingExport ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri, "w")?.use { it.write(json.toByteArray()) }
            Toast.makeText(this, R.string.backup_saved, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_failed_fmt, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }
    private val openBackup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val json = contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: throw IllegalStateException("Can't read file")
            val summary = com.streamarc.tv.data.Backup.import(this, json)
            FocusDialog(this)
                .setTitle(R.string.import_settings)
                .setMessage(getString(R.string.backup_imported_fmt, summary))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    // Start over from the home screen so every screen picks up the restored values.
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                .show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_failed_fmt, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun exportSettings() {
        val includeAccounts = booleanArrayOf(true)
        FocusDialog(this)
            .setTitle(R.string.export_settings)
            .setMultiChoiceItems(arrayOf(getString(R.string.include_sign_in)), includeAccounts) { _, _, checked -> includeAccounts[0] = checked }
            .setPositiveButton(R.string.save_file) { _, _ ->
                pendingExport = com.streamarc.tv.data.Backup.export(this, includeAccounts[0])
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                try { saveBackup.launch("stream-arc-tv-backup-$stamp.json") } catch (_: Exception) { shareBackup() }
            }
            .setNeutralButton(R.string.share) { _, _ ->
                pendingExport = com.streamarc.tv.data.Backup.export(this, includeAccounts[0])
                shareBackup()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun shareBackup() {
        val json = pendingExport ?: return
        try {
            val f = java.io.File(cacheDir, "stream-arc-tv-backup.json").apply { writeText(json) }
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), getString(R.string.export_settings)))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_failed_fmt, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        Edge.pad(b.root)
        prefs = Prefs(this)

        b.btnBack.setOnClickListener { finish() }

        b.switchAutoUpdate.isChecked = prefs.autoCheckUpdates
        b.switchAutoUpdate.setOnCheckedChangeListener { _, checked -> prefs.autoCheckUpdates = checked }

        b.rowLiveFormat.setOnClickListener { pickLiveFormat() }
        renderLiveFormat()
        b.rowTimeZone.setOnClickListener { pickTimeZone() }
        renderTimeZone()
        b.rowBuffer.setOnClickListener { pickBuffer() }
        renderBuffer()
        b.switchAutoPlayNext.isChecked = prefs.autoPlayNext
        b.switchAutoPlayNext.setOnCheckedChangeListener { _, on -> prefs.autoPlayNext = on }
        b.switchWifiOnly.isChecked = prefs.downloadsWifiOnly
        b.switchWifiOnly.setOnCheckedChangeListener { _, on -> prefs.downloadsWifiOnly = on }
        b.switchDeleteWatched.isChecked = prefs.deleteAfterWatched
        b.switchDeleteWatched.setOnCheckedChangeListener { _, on -> prefs.deleteAfterWatched = on }
        b.switchReminders.isChecked = prefs.expiryReminders
        b.switchReminders.setOnCheckedChangeListener { _, on ->
            prefs.expiryReminders = on
            if (on) askNotificationPermission()
        }
        b.switchNewEpisodeAlerts.isChecked = prefs.newEpisodeAlerts
        b.switchNewEpisodeAlerts.setOnCheckedChangeListener { _, on ->
            prefs.newEpisodeAlerts = on
            if (on) askNotificationPermission()
        }
        b.switchAutoDownloadNew.isChecked = prefs.autoDownloadNew
        b.switchAutoDownloadNew.setOnCheckedChangeListener { _, on ->
            prefs.autoDownloadNew = on
            if (on) askNotificationPermission()
        }
        b.switchOpenOnBoot.isChecked = prefs.openOnBoot
        b.switchOpenOnBoot.setOnCheckedChangeListener { v, on ->
            if (on && android.os.Build.VERSION.SDK_INT >= 29 && !android.provider.Settings.canDrawOverlays(this)) {
                // Android 10+ only lets an app open itself from the background with this permission.
                v.isChecked = false
                Toast.makeText(this, R.string.open_on_boot_permission, Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
                } catch (_: Exception) {}
            } else prefs.openOnBoot = on
        }
        b.rowSubtitles.setOnClickListener { pickSubtitles() }
        b.rowDolby.setOnClickListener { pickDolby() }
        renderSubtitles()
        renderDolby()
        b.rowLayout.setOnClickListener { pickLayout() }
        renderLayout()
        b.rowDiagnostics.setOnClickListener { runDiagnostics() }
        b.rowLogs.setOnClickListener { exportLogs() }
        b.btnExportSettings.setOnClickListener { exportSettings() }
        b.btnImportSettings.setOnClickListener {
            try { openBackup.launch(arrayOf("application/json", "text/plain", "*/*")) } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.backup_failed_fmt, e.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
        b.rowLiveCategories.setOnClickListener { pickLiveCategories() }
        b.rowHiddenChannels.setOnClickListener { startActivity(HiddenChannelsActivity.intent(this)) }
        b.rowDefaultCategory.setOnClickListener { pickDefaultCategory() }
        b.rowGuideMode.setOnClickListener { pickGuideMode() }
        renderGuideMode()
        renderLiveCategories()
        b.rowDownloadFolder.setOnClickListener { TransferDialogs.pickFolder(this, picker, TransferType.DOWNLOAD) { renderFolders() } }
        b.rowRecordingFolder.setOnClickListener { TransferDialogs.pickFolder(this, picker, TransferType.RECORDING) { renderFolders() } }
        renderFolders()

        b.btnCheckUpdates.setOnClickListener { UpdateChecker.check(this, manual = true) }
        b.btnInstallPermission.setOnClickListener { MainActivity.openInstallPermissionSetting(this) }
        b.btnClearSkipped.setOnClickListener {
            prefs.skippedVersion = null
            Toast.makeText(this, R.string.skipped_cleared, Toast.LENGTH_SHORT).show()
            renderSkipped()
        }

        b.btnLogoutLive.setOnClickListener { logout(Service.LIVE) }
        b.btnLogoutVod.setOnClickListener { logout(Service.VOD) }

        b.txtVersion.text = getString(R.string.version_fmt, BuildConfig.VERSION_NAME)
        b.rowGithub.visibility = View.GONE   // the update source is an implementation detail
        b.switchAutoUpdate.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        renderSkipped()
        renderAccounts()
        val hiddenChannels = prefs.hiddenLiveChannels.size
        b.txtHiddenChannelsValue.text = if (hiddenChannels == 0) getString(R.string.all_shown) else getString(R.string.hidden_count_fmt, hiddenChannels)
    }

    private fun renderLiveFormat() {
        b.txtLiveFormatValue.text = if (prefs.liveFormat == "ts") "MPEG-TS (.ts)" else "HLS (.m3u8)"
    }

    private fun pickLiveFormat() {
        val options = arrayOf("HLS (.m3u8)", "MPEG-TS (.ts)")
        val current = if (prefs.liveFormat == "ts") 1 else 0
        FocusDialog(this)
            .setTitle(R.string.live_stream_format)
            .setSingleChoiceItems(options, current) { d, which ->
                prefs.liveFormat = if (which == 1) "ts" else "m3u8"
                renderLiveFormat()
                d.dismiss()
            }
            .show()
    }

    /** Android 13+ asks before an app may show notifications. */
    private fun askNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) androidx.core.app.ActivityCompat.requestPermissions(this, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 72)
    }

    private fun renderSubtitles() {
        b.txtSubtitlesValue.text = getString(if (prefs.subtitles) R.string.subtitles_on else R.string.subtitles_off)
    }

    private fun pickSubtitles() {
        val options = arrayOf(getString(R.string.subtitles_off), getString(R.string.subtitles_on))
        FocusDialog(this)
            .setTitle(R.string.subtitles)
            .setSingleChoiceItems(options, if (prefs.subtitles) 1 else 0) { d, which ->
                prefs.subtitles = which == 1
                renderSubtitles()
                d.dismiss()
            }
            .show()
    }

    private fun renderDolby() {
        b.txtDolbyValue.text = getString(if (prefs.dolbyPassthrough) R.string.dolby_passthrough else R.string.dolby_decode)
    }

    private fun pickDolby() {
        val options = arrayOf(getString(R.string.dolby_decode), getString(R.string.dolby_passthrough))
        FocusDialog(this)
            .setTitle(R.string.dolby_audio)
            .setSingleChoiceItems(options, if (prefs.dolbyPassthrough) 1 else 0) { d, which ->
                prefs.dolbyPassthrough = which == 1
                renderDolby()
                d.dismiss()
            }
            .setNeutralButton(R.string.about_this) { _, _ ->
                FocusDialog(this).setTitle(R.string.dolby_audio)
                    .setMessage(R.string.dolby_help).setPositiveButton(android.R.string.ok, null).show()
            }
            .show()
    }

    private fun renderTimeZone() {
        b.txtTimeZoneValue.text = com.streamarc.tv.data.Format.describeZone(prefs.timeZoneId).substringBefore(" ·")
    }

    private fun pickTimeZone() {
        val f = com.streamarc.tv.data.Format
        val ids = listOf(f.DEVICE_ZONE) + f.zoneChoices.map { it.first }
        val labels = ids.map { id ->
            if (id == f.DEVICE_ZONE) getString(R.string.device_time_zone_fmt, f.describeZone(id).substringAfter("· "))
            else f.describeZone(id)
        }.toTypedArray()
        FocusDialog(this)
            .setTitle(R.string.time_zone)
            .setSingleChoiceItems(labels, ids.indexOf(prefs.timeZoneId).coerceAtLeast(0)) { d, which ->
                prefs.timeZoneId = ids[which]
                renderTimeZone()
                d.dismiss()
                Toast.makeText(this, getString(R.string.time_zone_set_fmt, f.timeMs(System.currentTimeMillis())), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun bufferLabels(): Array<String> = resources.getStringArray(R.array.buffer_levels)

    private fun renderBuffer() {
        val level = BufferLevel.from(prefs.bufferLevel)
        val label = bufferLabels()[BufferLevel.entries.indexOf(level)].substringBefore(" (")
        b.txtBufferValue.text = if (level.onDisk)
            getString(R.string.buffer_free_fmt, label, Formatter.formatShortFileSize(this, TimeshiftServer.freeSpaceBytes(this)))
        else label
    }

    private fun pickBuffer() {
        val current = BufferLevel.entries.indexOf(BufferLevel.from(prefs.bufferLevel))
        FocusDialog(this)
            .setTitle(R.string.live_buffer)
            .setSingleChoiceItems(bufferLabels(), current) { d, which ->
                val level = BufferLevel.entries[which]
                d.dismiss()
                if (!level.onDisk) {
                    prefs.bufferLevel = level.key
                    renderBuffer()
                    return@setSingleChoiceItems
                }
                val free = Formatter.formatShortFileSize(this, TimeshiftServer.freeSpaceBytes(this))
                FocusDialog(this)
                    .setTitle(R.string.storage_buffer_title)
                    .setMessage(getString(R.string.storage_buffer_notice, free))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        prefs.bufferLevel = level.key
                        renderBuffer()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNeutralButton(R.string.buffer_help_title) { _, _ ->
                FocusDialog(this).setTitle(R.string.buffer_help_title)
                    .setMessage(R.string.buffer_help).setPositiveButton(android.R.string.ok, null).show()
            }
            .show()
    }

    private fun exportLogs() {
        val items = arrayOf(
            getString(R.string.send_log_support),
            getString(R.string.save_log_file),
            getString(R.string.share_log),
            getString(R.string.copy_log),
            getString(R.string.clear_log_item)
        )
        FocusDialog(this)
            .setTitle(R.string.export_logs)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> sendLogToSupport()
                    1 -> saveLog(this)
                    2 -> com.streamarc.tv.util.AppLog.share(this)
                    3 -> com.streamarc.tv.util.AppLog.copy(this)
                    else -> { com.streamarc.tv.util.AppLog.clear(); Toast.makeText(this, R.string.log_cleared, Toast.LENGTH_SHORT).show() }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Saves a local copy and uploads the log to the support channel. */
    private fun sendLogToSupport() {
        val where = try { com.streamarc.tv.util.AppLog.save(this) } catch (_: Exception) { null }
        Toast.makeText(this, R.string.log_sending, Toast.LENGTH_SHORT).show()
        com.streamarc.tv.util.CrashReporter.sendLog(this, "") { ok ->
            runOnUiThread {
                val msg = when {
                    ok && where != null -> getString(R.string.log_sent_saved_fmt, where)
                    ok -> getString(R.string.log_sent)
                    where != null -> getString(R.string.log_saved_not_sent_fmt, where)
                    else -> getString(R.string.log_send_failed)
                }
                FocusDialog(this)
                    .setTitle(R.string.export_logs)
                    .setMessage(msg)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    // ---- Diagnostics -------------------------------------------------------

    /** Compares the panel's category lists with the categories actually attached to items. */
    private fun runDiagnostics() {
        val account = prefs.account(Service.VOD)
        if (account == null) { Toast.makeText(this, R.string.sign_in_vod_first, Toast.LENGTH_SHORT).show(); return }
        val progress = FocusDialog(this).setMessage(R.string.diagnostics_running).setCancelable(false).show()
        lifecycleScope.launch {
            val report = StringBuilder()
            for (kind in listOf(ContentKind.MOVIE, ContentKind.SERIES)) {
                try {
                    val cats = XtreamApi.categories(Service.VOD, account, kind)
                    val items = com.streamarc.tv.data.CatalogCache.get(this@SettingsActivity, Service.VOD, account, kind)
                    val listed = cats.mapNotNull { it.id }.toSet()
                    val used = items.flatMap { it.allCategoryIds }.toSet()
                    val missing = used - listed
                    val emptyCats = listed - used
                    report.append(if (kind == ContentKind.MOVIE) "MOVIES\n" else "\nSERIES\n")
                    report.append("Categories listed by panel: ${cats.size}\n")
                    report.append("Items in catalogue: ${items.size}\n")
                    report.append("Category ids used by items: ${used.size}\n")
                    report.append("Used but not listed: ${missing.size}${if (missing.isEmpty()) "" else "  (" + missing.take(12).joinToString(", ") + ")"}\n")
                    report.append("Listed but empty: ${emptyCats.size}\n")
                    val withGenre = items.count { it.genres.isNotEmpty() }
                    val genreNames = items.flatMap { it.genres }.groupingBy { it }.eachCount().filter { it.value >= 3 }.keys.sorted()
                    report.append("Items with a genre: $withGenre → ${genreNames.size} genre groups\n")
                    report.append("Names: " + cats.take(40).joinToString(", ") { it.name ?: "?" } + (if (cats.size > 40) " …" else "") + "\n")
                } catch (e: Exception) {
                    report.append("${kind.name}: ${e.message}\n")
                }
            }
            progress.dismiss()
            FocusDialog(this@SettingsActivity)
                .setTitle(R.string.category_diagnostics)
                .setMessage(report.toString())
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    // ---- Live TV categories ---------------------------------------------

    private var liveCategories: List<Category>? = null

    private fun renderGuideMode() {
        b.txtGuideModeValue.text = when (prefs.guideMode) {
            "full" -> getString(R.string.guide_mode_full)
            "channel" -> getString(R.string.guide_mode_channel)
            else -> getString(R.string.guide_mode_auto)
        }
    }

    private fun pickGuideMode() {
        val labels = arrayOf(getString(R.string.guide_mode_auto), getString(R.string.guide_mode_full), getString(R.string.guide_mode_channel))
        val values = arrayOf("auto", "full", "channel")
        FocusDialog(this)
            .setTitle(R.string.guide_source)
            .setSingleChoiceItems(labels, values.indexOf(prefs.guideMode).coerceAtLeast(0)) { d, which ->
                prefs.guideMode = values[which]
                renderGuideMode()
                d.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun renderLiveCategories() {
        val hidden = prefs.hiddenLiveCategories.size
        b.txtLiveCategoriesValue.text = if (hidden == 0) getString(R.string.all_shown) else getString(R.string.hidden_count_fmt, hidden)
        b.txtDefaultCategoryValue.text = when (val d = prefs.defaultLiveCategory) {
            null -> getString(R.string.default_auto)
            Prefs.CATEGORY_FAVORITES -> getString(R.string.favorites)
            Prefs.CATEGORY_ALL -> getString(R.string.all_categories)
            else -> liveCategories?.firstOrNull { it.id == d }?.name ?: getString(R.string.chosen_category)
        }
    }

    /** Loads the provider's live categories once (needs a Live TV sign-in). */
    private fun withLiveCategories(then: (List<Category>) -> Unit) {
        liveCategories?.let { then(it); return }
        val account = prefs.account(Service.LIVE)
        if (account == null) { Toast.makeText(this, R.string.sign_in_live_first, Toast.LENGTH_SHORT).show(); return }
        lifecycleScope.launch {
            try {
                val cats = XtreamApi.categories(Service.LIVE, account, ContentKind.LIVE).filter { it.id != null }
                liveCategories = cats
                renderLiveCategories()
                then(cats)
            } catch (e: Exception) {
                Toast.makeText(this@SettingsActivity, com.streamarc.tv.data.Diagnose.explain(this@SettingsActivity, e), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun pickLiveCategories() = withLiveCategories { cats ->
        val hidden = prefs.hiddenLiveCategories.toMutableSet()
        val names = cats.map { it.name ?: "—" }.toTypedArray()
        val checked = BooleanArray(cats.size) { i -> cats[i].id !in hidden }
        FocusDialog(this)
            .setTitle(R.string.live_categories_shown)
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                val id = cats[which].id ?: return@setMultiChoiceItems
                if (isChecked) hidden.remove(id) else hidden.add(id)
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                prefs.hiddenLiveCategories = hidden
                if (prefs.defaultLiveCategory in hidden) prefs.defaultLiveCategory = null
                renderLiveCategories()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickDefaultCategory() = withLiveCategories { cats ->
        val visible = cats.filter { it.id !in prefs.hiddenLiveCategories }
        val labels = listOf(getString(R.string.default_auto), "★ " + getString(R.string.favorites), getString(R.string.all_categories)) + visible.map { it.name ?: "—" }
        val values: List<String?> = listOf(null, Prefs.CATEGORY_FAVORITES, Prefs.CATEGORY_ALL) + visible.map { it.id }
        val current = values.indexOf(prefs.defaultLiveCategory).coerceAtLeast(0)
        FocusDialog(this)
            .setTitle(R.string.default_live_category)
            .setSingleChoiceItems(labels.toTypedArray(), current) { d, which ->
                prefs.defaultLiveCategory = values[which]
                renderLiveCategories()
                d.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun renderFolders() {
        b.txtDownloadFolderValue.text = Folders.describe(this, prefs.downloadFolder?.takeIf { Folders.usable(this, it) }, TransferType.DOWNLOAD)
        b.txtRecordingFolderValue.text = Folders.describe(this, prefs.recordingFolder?.takeIf { Folders.usable(this, it) }, TransferType.RECORDING)
    }

    private fun renderLayout() {
        b.txtLayoutValue.text = getString(if (prefs.layoutMode == "phone") R.string.layout_phone else R.string.layout_tv)
    }

    private fun pickLayout() {
        val options = arrayOf(getString(R.string.layout_phone), getString(R.string.layout_tv))
        val current = if (prefs.layoutMode == "phone") 0 else 1
        FocusDialog(this)
            .setTitle(R.string.display_layout)
            .setSingleChoiceItems(options, current) { d, which ->
                prefs.layoutMode = if (which == 0) "phone" else "tv"
                renderLayout()
                d.dismiss()
            }
            .show()
    }

    private fun renderSkipped() {
        val v = prefs.skippedVersion
        b.txtSkipped.text = if (v == null) getString(R.string.no_skipped_version)
        else getString(R.string.skipped_version_fmt, v)
        b.btnClearSkipped.visibility = if (v == null) View.GONE else View.VISIBLE
    }

    private fun renderAccounts() {
        val live = prefs.account(Service.LIVE)
        val vod = prefs.account(Service.VOD)
        b.btnLogoutLive.isEnabled = live != null
        b.btnLogoutLive.text = if (live != null) getString(R.string.log_out_of_fmt, Service.LIVE.title, live.username)
        else getString(R.string.not_signed_in_to_fmt, Service.LIVE.title)
        b.btnLogoutVod.isEnabled = vod != null
        b.btnLogoutVod.text = if (vod != null) getString(R.string.log_out_of_fmt, Service.VOD.title, vod.username)
        else getString(R.string.not_signed_in_to_fmt, Service.VOD.title)
    }

    private fun logout(service: Service) {
        FocusDialog(this)
            .setTitle(R.string.log_out)
            .setMessage(getString(R.string.log_out_confirm_fmt, service.title))
            .setPositiveButton(R.string.log_out) { _, _ ->
                prefs.clearAccount(service)
                renderAccounts()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
