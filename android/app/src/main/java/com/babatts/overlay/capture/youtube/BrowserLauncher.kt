package com.babatts.overlay.capture.youtube

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import com.babatts.overlay.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Resolves installed external web browsers and opens OAuth URLs in a separate browser task
 * (preferring an explicit browser picker when 2+ browsers are installed so Android 12+ doesn't
 * silently lock into a default browser or Custom Tab).
 */
object BrowserLauncher {

    private val CHROME_PRIORITY = mapOf(
        "com.android.chrome" to 0,
        "com.chrome.beta" to 1,
        "com.chrome.dev" to 2,
        "com.chrome.canary" to 3
    )

    private val IGNORED_PACKAGES = setOf(
        "android"
    )

    data class BrowserCandidate(
        val packageName: String,
        val activityName: String,
        val label: String
    )

    private data class ResolvedBrowser(
        val candidate: BrowserCandidate,
        val icon: Drawable?
    )

    private class BrowserOptionHolder(
        val icon: ImageView,
        val label: TextView
    )

    /**
     * Filters, deduplicates, and sorts browser candidates with the device default browser (when
     * present) or Chrome first. Pure JVM for tests.
     */
    fun selectBrowsers(
        raw: List<BrowserCandidate>,
        ownPackageName: String,
        defaultPackageName: String? = null
    ): List<BrowserCandidate> {
        val defaultPkg = defaultPackageName?.trim()?.takeIf {
            it.isNotEmpty() && it != ownPackageName && it !in IGNORED_PACKAGES
        }
        val seenPackages = HashSet<String>()
        val filtered = ArrayList<BrowserCandidate>(raw.size)
        for (item in raw) {
            val pkg = item.packageName.trim()
            val act = item.activityName.trim()
            if (pkg.isEmpty() || act.isEmpty()) continue
            if (pkg == ownPackageName || pkg in IGNORED_PACKAGES) continue
            if (!seenPackages.add(pkg)) continue
            filtered.add(
                BrowserCandidate(
                    packageName = pkg,
                    activityName = act,
                    label = item.label.trim().ifEmpty { pkg }
                )
            )
        }
        return filtered.sortedWith(
            compareBy<BrowserCandidate>(
                {
                    if (defaultPkg != null && it.packageName == defaultPkg) -1
                    else CHROME_PRIORITY[it.packageName] ?: Int.MAX_VALUE
                },
                { it.label.lowercase() },
                { it.packageName }
            )
        )
    }

    /**
     * Opens the URL produced by [createAuthUri] in an external browser app. When 2+ browsers are
     * installed, shows an explicit picker dialog listing Chrome and all other browsers, returning
     * the dialog so the host can dismiss it on lifecycle destruction. [createAuthUri] is invoked
     * only once a browser launch actually begins.
     */
    fun openAuthInExternalBrowser(
        context: Context,
        inflater: LayoutInflater,
        createAuthUri: () -> Uri,
        onBeforeLaunch: () -> Unit,
        onLaunchFailed: () -> Unit,
        onPickerCancelled: () -> Unit,
        onDialogDismissed: () -> Unit = {}
    ): AlertDialog? {
        val browsers = queryInstalledBrowsers(context)
        if (browsers.isEmpty()) {
            val url = createAuthUri()
            val fallbackIntent = Intent(Intent.ACTION_VIEW, url).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launchIntent(context, fallbackIntent, onBeforeLaunch, onLaunchFailed)
            return null
        }
        if (browsers.size == 1) {
            val url = createAuthUri()
            val only = browsers[0].candidate
            val intent = buildTargetIntent(url, only.packageName, only.activityName)
            launchIntent(context, intent, onBeforeLaunch, onLaunchFailed)
            return null
        }

        val items = browsers
        val adapter = object : ArrayAdapter<ResolvedBrowser>(context, R.layout.item_browser_option, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row: View
                val holder: BrowserOptionHolder
                if (convertView == null) {
                    row = inflater.inflate(R.layout.item_browser_option, parent, false)
                    holder = BrowserOptionHolder(
                        icon = row.findViewById(R.id.img_browser_icon),
                        label = row.findViewById(R.id.text_browser_name)
                    )
                    row.tag = holder
                } else {
                    row = convertView
                    holder = row.tag as BrowserOptionHolder
                }
                val item = items[position]
                if (item.icon != null) {
                    holder.icon.setImageDrawable(item.icon)
                    holder.icon.visibility = View.VISIBLE
                } else {
                    holder.icon.setImageDrawable(null)
                    holder.icon.visibility = View.INVISIBLE
                }
                holder.label.text = item.candidate.label
                return row
            }
        }

        var handled = false
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.yt_browser_picker_title)
            .setAdapter(adapter) { d, which ->
                if (handled) return@setAdapter
                val chosen = items.getOrNull(which)?.candidate ?: return@setAdapter
                handled = true
                d.dismiss()
                val intent = buildTargetIntent(createAuthUri(), chosen.packageName, chosen.activityName)
                launchIntent(context, intent, onBeforeLaunch, onLaunchFailed)
            }
            .setNegativeButton(android.R.string.cancel) { d, _ ->
                if (handled) return@setNegativeButton
                handled = true
                d.dismiss()
                onPickerCancelled()
            }
            .setOnCancelListener {
                if (handled) return@setOnCancelListener
                handled = true
                onPickerCancelled()
            }
            .setOnDismissListener {
                if (!handled) {
                    handled = true
                    onPickerCancelled()
                }
                onDialogDismissed()
            }
            .create()
        dialog.show()
        return dialog
    }

    private fun buildTargetIntent(url: Uri, packageName: String, activityName: String): Intent =
        Intent(Intent.ACTION_VIEW, url).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            setClassName(packageName, activityName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun launchIntent(
        context: Context,
        intent: Intent,
        onBeforeLaunch: () -> Unit,
        onLaunchFailed: () -> Unit
    ) {
        onBeforeLaunch()
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            onLaunchFailed()
        }
    }

    private fun resolveDefaultBrowserPackage(pm: PackageManager, probe: Intent): String? {
        val resolved = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(
                    probe,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
            }
        } catch (_: Exception) {
            null
        }
        return resolved?.activityInfo?.packageName
    }

    private fun queryInstalledBrowsers(context: Context): List<ResolvedBrowser> {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW, "https://www.example.com".toUri()).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val resolveInfos = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    probe,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
            }
        } catch (_: Exception) {
            emptyList()
        }

        val defaultPkg = resolveDefaultBrowserPackage(pm, probe)
        val ownPkg = context.packageName
        val infoByPkg = LinkedHashMap<String, android.content.pm.ResolveInfo>(resolveInfos.size)
        val raw = ArrayList<BrowserCandidate>(resolveInfos.size)
        for (info in resolveInfos) {
            val activityInfo = info.activityInfo ?: continue
            if (!activityInfo.exported) continue
            val pkg = activityInfo.packageName?.trim() ?: continue
            val act = activityInfo.name?.trim() ?: continue
            if (pkg.isEmpty() || act.isEmpty()) continue
            if (pkg == ownPkg || pkg in IGNORED_PACKAGES) continue
            if (pkg in infoByPkg) continue
            infoByPkg[pkg] = info
            val label = try {
                info.loadLabel(pm)?.toString().orEmpty()
            } catch (_: Exception) {
                ""
            }
            raw.add(BrowserCandidate(pkg, act, label))
        }

        val fallbackIcon by lazy {
            try {
                pm.defaultActivityIcon
            } catch (_: Exception) {
                null
            }
        }
        return selectBrowsers(raw, ownPkg, defaultPkg).map { candidate ->
            val icon = try {
                infoByPkg[candidate.packageName]?.loadIcon(pm)
            } catch (_: Exception) {
                null
            } ?: fallbackIcon
            ResolvedBrowser(candidate, icon)
        }
    }
}
