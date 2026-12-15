package quasar.rubcut.openio.data.input

/** Values stored for the physical ALICE key. Never interpreted by a shell. */
data class AliceTarget(
    val type: String,
    val packageName: String = "",
    val activity: String = "",
    val intent: String = "",
    val delivery: String = "activity",
) {
    init {
        require(packageName.isEmpty() || packageName.length <= 255 && PACKAGE.matches(packageName)) { "Проверьте имя пакета" }
        require(type in setOf("none", "app", "activity", "intent")) { "Выберите действие кнопки" }
        if (type == "app" || type == "activity") require(packageName.isNotEmpty()) { "Выберите приложение" }
        if (type == "activity") {
            require(activity.length <= 512 && CLASS.matches(activity)) { "Выберите Activity" }
        } else require(activity.isEmpty()) { "Лишнее поле Activity" }
        if (type == "intent") {
            require(delivery in setOf("activity", "broadcast", "service", "foreground_service")) { "Выберите способ отправки Intent" }
            require(intent.isNotBlank() && intent.length <= 4096 && intent.none { it.isISOControl() }) { "Проверьте Intent" }
            require(ACTION.matches(intent) || SCHEME.containsMatchIn(intent)) { "Введите Android action или URI" }
            if (intent.startsWith("intent:")) {
                require("#Intent;" in intent && intent.endsWith(";end")) { "Нужен полный intent:…#Intent;…;end" }
            }
        } else require(intent.isEmpty() && delivery == "activity") { "Лишние параметры Intent" }
        if (type == "none") require(packageName.isEmpty()) { "Лишнее поле пакета" }
    }

    val isAction: Boolean get() = ACTION.matches(intent)
    val className: String get() = if (activity.startsWith('.')) packageName + activity else activity

    companion object {
        private val PACKAGE = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)*")
        private val CLASS = Regex("\\.?[a-zA-Z_$][a-zA-Z0-9_$]*(\\.[a-zA-Z_$][a-zA-Z0-9_$]*)*")
        private val ACTION = Regex("[a-zA-Z_][a-zA-Z0-9_.-]*")
        private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    }
}
