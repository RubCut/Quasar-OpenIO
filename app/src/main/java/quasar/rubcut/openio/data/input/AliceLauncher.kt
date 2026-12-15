package quasar.rubcut.openio.data.input

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** Resolve as OpenIO's Android UID, both when saving and when the key is pressed. */
class AliceLauncher(private val context: Context) {
    private val pm = context.packageManager

    private fun available(info: ComponentInfo, permission: String?): Boolean =
        info.exported && info.enabled && info.applicationInfo.enabled &&
            (permission.isNullOrEmpty() || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)

    private fun launcher(pkg: String) = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)

    fun choices(): JSONArray {
        val launchers = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_INFO, Intent.CATEGORY_LAUNCHER)
            .flatMap { category -> pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0) }
            .map { it.activityInfo }.filter { available(it, it.permission) }.mapTo(hashSetOf()) { it.packageName }
        val rows = pm.getInstalledPackages(PackageManager.GET_ACTIVITIES).mapNotNull { pkg ->
            val activities = pkg.activities.orEmpty().filter { available(it, it.permission) }.map { it.name }.sorted()
            if (pkg.applicationInfo?.enabled != true) return@mapNotNull null
            val label = pkg.applicationInfo?.loadLabel(pm)?.toString() ?: pkg.packageName
            JSONObject().put("package", pkg.packageName).put("label", label)
                .put("launchable", pkg.packageName in launchers)
                .put("activities", JSONArray(activities))
        }
        return JSONArray(rows.sortedBy { it.getString("label").lowercase() })
    }

    private fun parse(target: AliceTarget): Intent {
        val raw = target.intent
        val intent = when {
            target.isAction -> Intent(raw)
            raw.startsWith("intent:") -> try {
                Intent.parseUri(raw, Intent.URI_INTENT_SCHEME)
            } catch (_: Exception) { throw IllegalArgumentException("Некорректный Intent URI") }
            else -> Intent(Intent.ACTION_VIEW, Uri.parse(raw))
        }
        require(intent.selector == null && intent.data?.scheme != "file") { "Этот вид Intent не поддерживается" }
        intent.flags = intent.flags and (Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val packages = listOfNotNull(target.packageName.takeIf { it.isNotEmpty() }, intent.`package`, intent.component?.packageName).distinct()
        require(packages.size <= 1) { "Пакет в Intent не совпадает с выбранным приложением" }
        packages.firstOrNull()?.let { intent.setPackage(it) }
        return intent
    }

    fun resolve(target: AliceTarget): Intent {
        val intent = when (target.type) {
            "app" -> launcher(target.packageName) ?: throw IllegalArgumentException("Нет запускаемого приложения")
            "activity" -> Intent().setClassName(target.packageName, target.className)
            "intent" -> parse(target)
            else -> throw IllegalArgumentException("Выберите действие кнопки")
        }
        when (target.delivery) {
            "activity" -> {
                val info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
                require(info != null && available(info, info.permission)) { "Станция не нашла доступную Activity для этого действия" }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            "service", "foreground_service" -> {
                require(intent.`package` != null) { "Укажите пакет службы или компонент в Intent" }
                val info = pm.resolveService(intent, 0)?.serviceInfo
                require(info != null && available(info, info.permission) && info.packageName != context.packageName) {
                    "Служба недоступна для запуска"
                }
                intent.component = ComponentName(info.packageName, info.name)
            }
            "broadcast" -> {
                // Broadcast receivers may be registered only while their app runs.
                intent.component?.let { component ->
                    val info = pm.getReceiverInfo(component, 0)
                    require(available(info, info.permission)) { "Получатель Intent недоступен" }
                }
            }
        }
        return intent
    }

    fun launch(target: AliceTarget) {
        val intent = resolve(target)
        when (target.delivery) {
            "activity" -> context.startActivity(intent)
            "broadcast" -> context.sendBroadcast(intent)
            "service", "foreground_service" -> {
                val started = try {
                    if (target.delivery == "foreground_service") context.startForegroundService(intent)
                    else context.startService(intent)
                } catch (_: IllegalStateException) {
                    throw IllegalArgumentException("Android запретил фоновый запуск службы. Откройте приложение и повторите попытку")
                }
                require(started != null) { "Служба не запустилась" }
            }
        }
    }

    companion object {
        fun read(json: JSONObject): AliceTarget {
            val keys = setOf("type", "package", "activity", "intent", "delivery")
            require(json.keys().asSequence().all { it in keys && json.get(it) is String }) { "Проверьте параметры кнопки" }
            return AliceTarget(json.optString("type"), json.optString("package").trim(), json.optString("activity").trim(),
                json.optString("intent").trim(), json.optString("delivery", "activity"))
        }

        fun json(target: AliceTarget): JSONObject = JSONObject().put("type", target.type)
            .put("package", target.packageName).put("activity", target.activity)
            .put("intent", target.intent).put("delivery", target.delivery)
    }
}
