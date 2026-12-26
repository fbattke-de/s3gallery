package org.fossify.gallery.s3

import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatDate
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.models.RadioItem
import org.fossify.gallery.R
import org.fossify.gallery.activities.SimpleActivity
import org.fossify.gallery.databinding.ActivityS3SettingsBinding
import org.fossify.gallery.mobile.Mobile
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

class S3SettingsActivity : SimpleActivity() {
    private val binding by viewBinding(ActivityS3SettingsBinding::inflate)
    private val settings get() = S3Library.settings
    private val listener: () -> Unit = { showState() }
    private var isConnecting = false

    private val pickConfig = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let(::readConfig) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        setupEdgeToEdge(padTopSystem = listOf(binding.s3Appbar), padBottomSystem = listOf(binding.s3Scrollview))
        setupMaterialScrollListener(binding.s3Scrollview, binding.s3Appbar)

        binding.apply {
            s3ImportHolder.setOnClickListener { pickConfig.launch("*/*") }
            s3LibraryHolder.setOnClickListener { askLibrary(S3Library.configFile, settings.library) }
            s3DisplayNameHolder.setOnClickListener {
                askText(R.string.s3_display_name, settings.displayName, hint = getString(R.string.s3_library), onCancel = {}) {
                    settings.displayName = it
                    showState()
                }
            }
            s3StatusHolder.setOnClickListener {
                S3Library.refresh(force = true)
                showState()
            }
            s3CheckHolder.setOnClickListener {
                toast(R.string.s3_connecting)
                inBackground { checkConnection() }
            }
            s3OnlyUnmeteredHolder.setOnClickListener {
                s3OnlyUnmetered.toggle()
                settings.onlyUnmetered = s3OnlyUnmetered.isChecked
                S3Library.thumbnails.retry()
            }
            s3CacheLimitHolder.setOnClickListener { askCacheLimit() }
            s3CacheClearHolder.setOnClickListener { inBackground { S3Library.cache.clear() } }
            s3DisconnectHolder.setOnClickListener { askDisconnect() }
        }
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.s3Appbar, NavigationIcon.Arrow)
        updateTextColors(binding.s3Holder)
        S3Library.addListener(listener)
        S3Library.refresh()
        showState()
    }

    override fun onPause() {
        super.onPause()
        S3Library.removeListener(listener)
    }

    private fun showState() = binding.apply {
        s3ImportValue.setText(if (isConnecting) R.string.s3_connecting else R.string.s3_import_config_hint)
        s3ConnectedHolder.beVisibleIf(S3Library.isConfigured)
        if (!S3Library.isConfigured) return@apply

        s3LibraryValue.text = settings.library
        s3DisplayNameValue.text = s3DisplayName
        s3OnlyUnmetered.isChecked = settings.onlyUnmetered
        s3CacheLimitValue.text = settings.cacheLimit.asGigabytes()

        val error = S3Library.lastError
        val count = S3Library.indexOrNull()?.items?.size ?: 0
        val updated = settings.lastUpdate.takeIf { it > 0 }?.formatDate(this@S3SettingsActivity) ?: "–"
        val lines = arrayListOf(getString(R.string.s3_status_text, count, updated, S3Library.thumbnails.downloaded, S3Library.thumbnails.total))
        when {
            S3Library.isRefreshing -> lines += getString(R.string.s3_status_updating)
            S3Library.lacksIndex -> lines[0] = getString(R.string.s3_check_no_index)
            error != null -> lines += getString(R.string.s3_status_error, error)
        }
        s3StatusValue.text = lines.joinToString("\n")

        thread {
            val size = S3Library.cache.size().formatSize()
            runOnUiThread { s3CacheClearValue.text = size }
        }
    }

    private fun inBackground(work: () -> Unit) = thread {
        val error = try {
            work()
            null
        } catch (e: Exception) {
            e
        }
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            error?.let { showErrorToast(it) }
            showState()
        }
    }

    // ---- connecting ----

    private fun readConfig(uri: Uri) = inBackground {
        val source = File(noBackupFilesDir, "imported.conf")
        contentResolver.openInputStream(uri)?.use { input -> source.outputStream().use { input.copyTo(it) } } ?: throw IOException("$uri")
        if (Mobile.isEncrypted(source.path)) {
            runOnUiThread {
                askText(R.string.s3_config_password, "", isPassword = true, onCancel = { source.delete() }) { importConfig(source, it) }
            }
        } else {
            importConfig(source, "")
        }
    }

    private fun importConfig(source: File, password: String) = inBackground {
        val config = File(noBackupFilesDir, "new.conf")
        try {
            Mobile.importConfig(source.path, config.path, password)
        } finally {
            source.delete()
        }
        val remotes = Mobile.remotes(config.path).lines().filter { it.isNotBlank() }.map { it.substringBefore('\t') to it.substringAfter('\t') }
        if (remotes.isEmpty()) {
            config.delete()
            throw IOException(getString(R.string.s3_no_remotes))
        }
        runOnUiThread { askRemote(config, remotes) }
    }

    private fun askRemote(config: File, remotes: List<Pair<String, String>>) {
        if (isDestroyed) return
        if (remotes.size == 1) {
            askLibrary(config, "${remotes[0].first}:")
            return
        }
        val items = remotes.mapIndexedTo(ArrayList()) { i, (name, type) -> RadioItem(i, "$name ($type)") }
        RadioGroupDialog(this, items, titleId = R.string.s3_choose_remote, cancelCallback = { config.delete() }) {
            askLibrary(config, "${remotes[it as Int].first}:")
        }
    }

    private fun askLibrary(config: File, library: String) {
        val discard = { if (config != S3Library.configFile) config.delete() }
        askText(R.string.s3_library_path_hint, library, onCancel = { discard() }) { entered ->
            val path = entered.trim().trimEnd('/')
            if (path.isEmpty() || isConnecting) return@askText
            isConnecting = true
            showState()
            inBackground {
                try {
                    S3Library.connect(config, path)
                } catch (e: Exception) {
                    showResult(getString(R.string.s3_check_failed, e.message ?: "$e"))
                    return@inBackground
                } finally {
                    isConnecting = false
                    discard()
                }
                checkConnection()
            }
        }
    }

    private fun checkConnection() {
        val message = try {
            val result = S3Library.checkConnection().lines()
            val index = if (S3Library.index() == null) R.string.s3_check_no_index else R.string.s3_check_index
            getString(R.string.s3_check_ok, result[0], result.drop(1).joinToString("\n")) + "\n\n" + getString(index)
        } catch (e: Exception) {
            getString(R.string.s3_check_failed, e.message ?: "$e")
        }
        showResult(message)
    }

    private fun showResult(message: String) = runOnUiThread {
        if (isDestroyed) return@runOnUiThread
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.s3_check)
            .setMessage(message)
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .show()
    }

    private fun askText(
        title: Int, initial: String, isPassword: Boolean = false, hint: String = "", onCancel: () -> Unit, onDone: (String) -> Unit
    ) {
        if (isDestroyed) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                if (isPassword) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            this.hint = hint
            setText(initial)
            setSelection(text.length)
        }
        val margin = resources.getDimensionPixelSize(org.fossify.commons.R.dimen.big_margin)
        val holder = FrameLayout(this).apply {
            setPadding(margin, 0, margin, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(holder)
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ -> onDone(input.text.toString()) }
            .setNegativeButton(org.fossify.commons.R.string.cancel) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    // ---- storage ----

    private fun askCacheLimit() {
        val items = CACHE_LIMITS.mapIndexedTo(ArrayList()) { i, limit -> RadioItem(i, limit.asGigabytes()) }
        RadioGroupDialog(this, items, CACHE_LIMITS.indexOf(settings.cacheLimit)) {
            settings.cacheLimit = CACHE_LIMITS[it as Int]
            inBackground { S3Library.cache.trimToLimit() }
        }
    }

    private fun askDisconnect() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.s3_disconnect_question)
            .setPositiveButton(R.string.s3_disconnect) { _, _ -> inBackground { S3Library.disconnect() } }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun Long.asGigabytes() = if (this % GB == 0L) "${this / GB} GB" else "${this / MB} MB"

    private companion object {
        const val MB = 1_000_000L
        const val GB = 1000 * MB
        val CACHE_LIMITS = listOf(250 * MB, 500 * MB, GB, 2 * GB, 5 * GB, 10 * GB, 20 * GB, 50 * GB)
    }
}
