package com.cinecam.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.cinecam.app.camera.CameraCaps
import com.cinecam.app.camera.area
import com.cinecam.app.camera.mpLabel
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import java.util.concurrent.Executors

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        val root = findViewById<android.view.View>(R.id.settingsRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setNavigationIcon(R.drawable.ic_back)
            setNavigationOnClickListener { finish() }
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
            val manager = requireContext().getSystemService(CameraManager::class.java)!!

            // Rear camera picker: lets you choose a physical lens ID if the phone exposes one directly.
            findPreference<ListPreference>("camera_override")?.let { pref ->
                val entries = mutableListOf("Automatic (recommended)")
                val values = mutableListOf("")
                for (id in manager.cameraIdList) {
                    val c = manager.getCameraCharacteristics(id)
                    if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                    val inf = runCatching { CameraCaps.load(manager, id) }.getOrNull() ?: continue
                    val focal = inf.focalLengths.firstOrNull()?.let { String.format(Locale.US, "%.1fmm", it) } ?: "?"
                    val mp = (listOfNotNull(inf.maxResJpegSize) + inf.defaultJpegSizes).maxByOrNull { it.area }?.mpLabel() ?: "?"
                    entries += "ID $id - $focal, up to $mp"
                    values += id
                }
                pref.entries = entries.toTypedArray()
                pref.entryValues = values.toTypedArray()
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { p ->
                    p.entry ?: "Automatic (recommended)"
                }
            }

            findPreference<Preference>("device_report")?.setOnPreferenceClickListener {
                val ctx = requireContext()
                Executors.newSingleThreadExecutor().execute {
                    val reportText = runCatching { CameraCaps.report(manager) }.getOrElse { "Report failed: ${it.message}" }
                    activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        val tv = TextView(ctx).apply {
                            text = reportText
                            setTextIsSelectable(true)
                            typeface = android.graphics.Typeface.MONOSPACE
                            textSize = 12f
                            val pad = (16 * resources.displayMetrics.density).toInt()
                            setPadding(pad, pad, pad, pad)
                        }
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("What this phone gives apps")
                            .setView(android.widget.ScrollView(ctx).apply { addView(tv) })
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
                true
            }
        }
    }
}
