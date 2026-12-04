package com.gohar.store

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.gohar.store.databinding.ActivitySettingsBinding

/**
 * Settings — the screen the store was missing: the user went looking
 * for a way to clear the broken cached downloads (Dec 2026: Drive
 * served an HTML warning page instead of the APK, and the store saved
 * it as the .apk) and found no settings at all.
 *
 * Downloads: shows the space cached .apk/.part files use and clears
 * them — files AND per-app download state — so a same-version bad
 * file can never be offered for install again (see
 * AppDownloader.clearAllDownloads). Theme and language reuse the
 * drawer's mechanisms exactly (the "ui" theme_mode pref, per-app
 * locales); "Check for updates" runs the same refresh as the
 * Discover tab's link (catalogue reload + the store's own version
 * check). Sign out is the drawer's action, reused as-is.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        refreshDownloadsRow()
        binding.clearDownloadsButton.setOnClickListener { showClearDownloadsConfirmation() }

        // Appearance: the three choices are the drawer's theme items,
        // on the same "ui" pref (GoharStoreApp.KEY_THEME_MODE). The
        // initial check is set BEFORE the listener is attached, so
        // opening the screen does not fire a theme change.
        when (savedThemeMode()) {
            GoharStoreApp.THEME_DARK -> binding.settingsThemeDark.isChecked = true
            GoharStoreApp.THEME_LIGHT -> binding.settingsThemeLight.isChecked = true
            else -> binding.settingsThemeSystem.isChecked = true
        }
        binding.themeGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.settings_theme_dark -> GoharStoreApp.THEME_DARK
                R.id.settings_theme_light -> GoharStoreApp.THEME_LIGHT
                else -> GoharStoreApp.THEME_SYSTEM
            }
            if (mode == savedThemeMode()) return@setOnCheckedChangeListener
            getSharedPreferences(GoharStoreApp.PREFS_UI, MODE_PRIVATE).edit()
                .putString(GoharStoreApp.KEY_THEME_MODE, mode).apply()
            GoharStoreApp.applySavedThemeMode(this)
            recreate()
        }

        // Language: the same mechanism as the drawer items (per-app
        // locales). The activity recreates on a change, like the
        // drawer path, and the checked row is re-read on create.
        if (StoreApp.useUrdu()) binding.settingsLanguageUrdu.isChecked = true
        else binding.settingsLanguageEnglish.isChecked = true
        binding.languageGroup.setOnCheckedChangeListener { _, checkedId ->
            val tag = if (checkedId == R.id.settings_language_urdu) "ur" else "en"
            if ((tag == "ur") == StoreApp.useUrdu()) return@setOnCheckedChangeListener
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        }

        // Updates: the same refresh the Discover tab's link runs —
        // catalogue reload plus the store's own version check (manual,
        // so up-to-date / check-failed are reported, as on Discover).
        binding.checkUpdatesButton.setOnClickListener {
            binding.checkUpdatesButton.isEnabled = false
            binding.checkUpdatesButton.text = getString(R.string.settings_checking_updates)
            CatalogLoader.load(this) { loaded ->
                if (isFinishing || isDestroyed) return@load
                ToastHelper.show(
                    this, ToastHelper.Type.INFO,
                    if (loaded.fromRemote) getString(R.string.online_catalogue, loaded.updated)
                    else getString(R.string.offline_catalogue),
                )
                binding.checkUpdatesButton.isEnabled = true
                binding.checkUpdatesButton.text = getString(R.string.check_for_updates)
            }
            SelfUpdate.check(this) { result ->
                SelfUpdate.handleCheckResult(this, result, manual = true)
            }
        }

        // About: store version + author line — both facts already in
        // the app (BuildConfig + the author string).
        binding.aboutVersion.text = getString(R.string.nav_version, BuildConfig.VERSION_NAME)
        binding.aboutDeveloper.text =
            getString(R.string.detail_meta_developer, getString(R.string.author_name))

        // Sign out: the drawer's action, reused as-is; the row only
        // shows while the owner is signed in.
        binding.signOutButton.visibility =
            if (AuthManager.isOwnerSignedIn(this)) View.VISIBLE else View.GONE
        binding.signOutButton.setOnClickListener {
            AuthManager.signOut(this)
            ToastHelper.show(this, ToastHelper.Type.INFO, R.string.signed_out)
            binding.signOutButton.visibility = View.GONE
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun savedThemeMode(): String =
        getSharedPreferences(GoharStoreApp.PREFS_UI, MODE_PRIVATE)
            .getString(GoharStoreApp.KEY_THEME_MODE, GoharStoreApp.THEME_SYSTEM)
            ?: GoharStoreApp.THEME_SYSTEM

    /** Re-reads the cached-downloads size/count from disk. */
    private fun refreshDownloadsRow() {
        val files = AppDownloader.cachedDownloadFiles(this)
        val bytes = files.sumOf { it.length() }
        binding.downloadsSummary.text = if (files.isEmpty()) {
            getString(R.string.settings_downloads_empty)
        } else {
            getString(R.string.settings_downloads_summary, formatSize(bytes), files.size)
        }
        binding.clearDownloadsButton.isEnabled = files.isNotEmpty()
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / 1_048_576.0
        return if (mb >= 100) "%d MB".format(mb.toLong())
        else if (mb >= 1) "%.1f MB".format(mb)
        else "%d KB".format(bytes / 1024)
    }

    /** Clearing is confirmed first: it deletes every cached download
     * on the phone (installed apps are untouched). */
    private fun showClearDownloadsConfirmation() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_clear_confirm_title)
            .setMessage(R.string.settings_clear_confirm_message)
            .setPositiveButton(R.string.settings_clear_confirm) { _, _ ->
                AppDownloader.clearAllDownloads(this)
                refreshDownloadsRow()
                ToastHelper.show(this, ToastHelper.Type.SUCCESS, R.string.settings_clear_done)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
            .also { styleDialogButtons(it, destructive = true) }
    }
}
