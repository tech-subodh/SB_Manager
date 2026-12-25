package io.github.techsubodh.storage.saf

import android.content.Context
import android.content.Intent
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.honey.product.R
import io.github.techsubodh.ui.common.base.BaseDialog
import io.github.techsubodh.ui.common.components.MpFields
import io.github.techsubodh.ui.common.util.AppFont
import io.github.techsubodh.ui.common.util.DialogUtil
import io.github.techsubodh.util.misc.AppExecutors

/**
 * Dialogs for guiding non-root, non-ADB, non-Shizuku SAF access to
 * `Android/data` and `Android/obb`:
 * - API 30–33: one-tap request for `primary:Android/data` (or `obb`).
 * - API 34+: package selector/input dialog requesting `primary:Android/data/<package_name>`.
 * - Blocked fallback: explains when DocumentsUI blocks selection on updated Android builds.
 */
object AndroidDataSafDialog {

    /**
     * Java-friendly callback for launching a SAF `ACTION_OPEN_DOCUMENT_TREE` intent
     * along with the exact document ID requested (for validation on return).
     */
    fun interface SafRequestCallback {
        fun onLaunch(intent: Intent, requestedDocId: String)
    }

    @JvmStatic
    @JvmOverloads
    fun showAccessDialog(
        activity: AppCompatActivity?,
        folderPath: String?,
        onRequestSaf: SafRequestCallback,
        onFallbackShizuku: Runnable? = null,
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        val subdir = AndroidDataSafManager.androidSubdirForPath(folderPath)
        val displayRoot = "Android/$subdir"
        val prefillPkg = AndroidDataSafManager.extractPackageName(folderPath)

        // If on API 34+ and no package was specified in the path, show the package picker dialog.
        if (AndroidDataSafManager.isAndroid14OrAbove() && prefillPkg == null) {
            showPackageSelectionDialog(activity, subdir, displayRoot, "", onRequestSaf, onFallbackShizuku)
            return
        }

        val docId = if (AndroidDataSafManager.isAndroid14OrAbove() && prefillPkg != null) {
            AndroidDataSafManager.documentIdForPackage(prefillPkg, subdir)
                ?: "${AndroidDataSafManager.PRIMARY_PREFIX}$displayRoot"
        } else {
            AndroidDataSafManager.targetDocumentIdForPath(folderPath)
        }
        val titleTarget = if (AndroidDataSafManager.isAndroid14OrAbove() && prefillPkg != null) {
            "$displayRoot/$prefillPkg"
        } else {
            displayRoot
        }

        val builder = BaseDialog.builder(activity)
            .setTitle(activity.getString(R.string.saf_android_data_title, titleTarget))
            .setMessage(activity.getString(R.string.saf_android_data_msg_api30))
            .setPositiveButton(R.string.saf_android_data_grant) { _, _ ->
                onRequestSaf.onLaunch(AndroidDataSafManager.createOpenDocumentTreeIntent(docId), docId)
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (onFallbackShizuku != null) {
            builder.setNeutralButton(R.string.saf_android_data_use_shizuku) { _, _ ->
                onFallbackShizuku.run()
            }
        }
        applyChrome(DialogUtil.showHorizontal(builder))
    }

    @JvmStatic
    @JvmOverloads
    fun showPackageSelectionDialog(
        activity: AppCompatActivity?,
        subdir: String = "data",
        displayRoot: String = "Android/$subdir",
        initialPackage: String = "",
        onRequestSaf: SafRequestCallback,
        onFallbackShizuku: Runnable? = null,
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        val builder = BaseDialog.builder(activity)
        val dialogCtx = builder.context
        val density = dialogCtx.resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (8 * density).toInt()

        val container = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        val messageView = TextView(dialogCtx).apply {
            text = activity.getString(R.string.saf_android_data_msg_api34)
            textSize = 13.5f
            setPadding(0, 0, 0, (10 * density).toInt())
            AppFont.applyTo(this)
        }
        container.addView(messageView)

        val pkgField = MpFields.outlinedText(
            dialogCtx,
            activity.getString(R.string.saf_android_data_pkg_label),
            activity.getString(R.string.saf_android_data_pkg_hint),
            false,
        )
        val input = pkgField.editText
        input?.setText(initialPackage)
        input?.setSelection(initialPackage.length)
        container.addView(pkgField)

        val statusView = TextView(dialogCtx).apply {
            text = activity.getString(R.string.saf_android_data_loading_apps)
            textSize = 12f
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
            AppFont.applyTo(this)
        }
        container.addView(statusView)

        val progress = ProgressBar(dialogCtx, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        container.addView(progress)

        val adapter = PackageOptionAdapter { selected ->
            input?.setText(selected.packageName)
            input?.setSelection(selected.packageName.length)
            pkgField.error = null
        }

        val recycler = RecyclerView(dialogCtx).apply {
            layoutManager = LinearLayoutManager(dialogCtx)
            this.adapter = adapter
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (220 * density).toInt(),
            )
            visibility = View.GONE
        }
        container.addView(recycler)

        builder.setTitle(activity.getString(R.string.saf_android_data_title, displayRoot))
            .setView(container)
            .setPositiveButton(R.string.saf_android_data_grant, null)
            .setNegativeButton(android.R.string.cancel, null)

        if (onFallbackShizuku != null) {
            builder.setNeutralButton(R.string.saf_android_data_use_shizuku) { _, _ ->
                onFallbackShizuku.run()
            }
        }

        val dialog = DialogUtil.showHorizontal(builder)
        applyChrome(dialog)

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val entered = input?.text?.toString()?.trim().orEmpty()
            val docId = AndroidDataSafManager.documentIdForPackage(entered, subdir)
            if (docId == null) {
                pkgField.error = activity.getString(R.string.saf_android_data_pkg_invalid)
                return@setOnClickListener
            }
            pkgField.error = null
            dialog.dismiss()
            onRequestSaf.onLaunch(AndroidDataSafManager.createOpenDocumentTreeIntent(docId), docId)
        }

        val allApps = mutableListOf<AndroidDataSafManager.AppPackageOption>()
        var cancelled = false
        dialog.setOnDismissListener { cancelled = true }

        fun applyFilter(rawQuery: String) {
            val query = rawQuery.trim()
            val filtered = if (query.isEmpty()) {
                allApps
            } else {
                allApps.filter {
                    it.packageName.contains(query, ignoreCase = true) ||
                        it.label.contains(query, ignoreCase = true)
                }
            }
            adapter.submit(filtered)
            if (filtered.isEmpty()) {
                recycler.visibility = View.GONE
                statusView.visibility = View.VISIBLE
                statusView.text = activity.getString(R.string.saf_android_data_no_apps)
            } else {
                statusView.visibility = View.GONE
                recycler.visibility = View.VISIBLE
            }
        }

        input?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                pkgField.error = null
                if (allApps.isNotEmpty()) {
                    applyFilter(s?.toString().orEmpty())
                }
            }
        })

        val appCtx: Context = activity.applicationContext
        AppExecutors.io().execute {
            val loaded = AndroidDataSafManager.loadInstalledPackages(appCtx)
            AppExecutors.runOnUiIfAlive(activity) {
                if (cancelled || !dialog.isShowing) return@runOnUiIfAlive
                progress.visibility = View.GONE
                allApps.clear()
                allApps.addAll(loaded)
                applyFilter(input?.text?.toString().orEmpty())
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun showBlockedDialog(
        activity: AppCompatActivity?,
        attemptedDocId: String?,
        wrongFolder: Boolean = false,
        onRetry: Runnable? = null,
        onUseShizuku: Runnable? = null,
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        val label = AndroidDataSafManager.displayPathForExternalDocId(attemptedDocId)
            ?: attemptedDocId
            ?: AndroidDataSafManager.ANDROID_DATA_REL
        val messageRes = if (wrongFolder) {
            R.string.saf_android_data_wrong_folder
        } else {
            R.string.saf_android_data_blocked_msg
        }
        val builder = BaseDialog.builder(activity)
            .setTitle(R.string.saf_android_data_blocked_title)
            .setMessage(activity.getString(messageRes, label))
            .setNegativeButton(android.R.string.cancel, null)

        if (onRetry != null) {
            builder.setPositiveButton(R.string.saf_android_data_retry) { _, _ -> onRetry.run() }
        } else {
            builder.setPositiveButton(android.R.string.ok, null)
        }
        if (onUseShizuku != null) {
            builder.setNeutralButton(R.string.saf_android_data_use_shizuku) { _, _ -> onUseShizuku.run() }
        }
        applyChrome(DialogUtil.showHorizontal(builder))
    }

    private fun applyChrome(dialog: AlertDialog?) {
        if (dialog == null) return
        AppFont.applyTo(dialog.findViewById(androidx.appcompat.R.id.alertTitle))
        AppFont.applyTo(dialog.findViewById(android.R.id.message))
        AppFont.applyTo(dialog.getButton(AlertDialog.BUTTON_POSITIVE))
        AppFont.applyTo(dialog.getButton(AlertDialog.BUTTON_NEGATIVE))
        AppFont.applyTo(dialog.getButton(AlertDialog.BUTTON_NEUTRAL))
    }

    private class PackageOptionAdapter(
        private val onClick: (AndroidDataSafManager.AppPackageOption) -> Unit,
    ) : RecyclerView.Adapter<PackageOptionAdapter.Holder>() {

        private val items = mutableListOf<AndroidDataSafManager.AppPackageOption>()

        fun submit(next: List<AndroidDataSafManager.AppPackageOption>) {
            items.clear()
            items.addAll(next)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(android.R.layout.simple_list_item_2, parent, false)
            val tv = android.util.TypedValue()
            if (parent.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                view.setBackgroundResource(tv.resourceId)
            }
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.title.text = item.label
            holder.subtitle.text = item.packageName
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val title: TextView = itemView.findViewById(android.R.id.text1)
            val subtitle: TextView = itemView.findViewById(android.R.id.text2)
        }
    }
}
