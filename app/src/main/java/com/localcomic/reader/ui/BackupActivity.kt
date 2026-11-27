package com.localcomic.reader.ui

import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.localcomic.reader.R
import com.localcomic.reader.data.BackupManager
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivityBackupBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 备份与恢复独立页面。 */
class BackupActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBackupBinding
    private var activeDialog: android.app.Dialog? = null

    private val exportBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) writeBackup(uri)
        }

    private val importBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) readBackup(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityBackupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnBackup.setOnClickListener {
            val name = "zipcomic-backup-" +
                SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
            exportBackupLauncher.launch(name)
        }
        binding.btnRestore.setOnClickListener {
            importBackupLauncher.launch(
                arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")
            )
        }
        applyTheme()
    }

    override fun onResume() {
        super.onResume()
        applyTheme()
    }

    private fun applyTheme() {
        val background = ThemeStore.background(this)
        binding.root.setBackgroundColor(background)
        val toolbar = ThemeStore.toolbar(this)
        binding.toolbar.setBackgroundColor(toolbar)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.toolbar.setTitleTextColor(contrast)
        binding.toolbar.navigationIcon?.setTint(contrast)
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(toolbar)
            isAppearanceLightNavigationBars = ThemeStore.isLight(background)
        }
    }

    private fun showManagedDialog(dialog: android.app.Dialog) {
        val previous = activeDialog
        if (previous != null && previous !== dialog && previous.isShowing) previous.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        dialog.window?.apply {
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
        }
        dialog.show()
    }

    private fun writeBackup(uri: Uri) {
        lifecycleScope.launch {
            val json = withContext(Dispatchers.IO) {
                try {
                    BackupManager.buildJson(this@BackupActivity)
                } catch (t: Throwable) {
                    null
                }
            }
            val ok = json != null && withContext(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(uri)?.use { output ->
                        output.write(json.toByteArray(Charsets.UTF_8))
                    }
                    true
                } catch (t: Throwable) {
                    false
                }
            }
            Toast.makeText(
                this@BackupActivity,
                if (ok) R.string.backup_done else R.string.backup_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun readBackup(uri: Uri) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    }
                } catch (t: Throwable) {
                    null
                }
            }
            if (text.isNullOrEmpty()) {
                Toast.makeText(this@BackupActivity, R.string.restore_failed, Toast.LENGTH_LONG)
                    .show()
                return@launch
            }
            val alert = MaterialAlertDialogBuilder(this@BackupActivity)
                .setTitle(R.string.restore_confirm_title)
                .setMessage(R.string.restore_confirm_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.backup_import) { _, _ -> performRestore(text) }
                .create()
            alert.window?.setWindowAnimations(R.style.Animation_Dialog_Fade)
            showManagedDialog(alert)
        }
    }

    private fun performRestore(text: String) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                BackupManager.restore(this@BackupActivity, text)
            }
            if (result == null) {
                Toast.makeText(this@BackupActivity, R.string.restore_failed, Toast.LENGTH_LONG)
                    .show()
                return@launch
            }
            applyTheme()
            Toast.makeText(
                this@BackupActivity,
                getString(R.string.restore_done, result.books),
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
