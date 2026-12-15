package quasar.rubcut.openio.data.root

object AutostartConfig {
    const val RC_PATH = "/odm/etc/init/quasar-openio.rc"
    const val LAUNCHER_DIR = "/odm/openio-gemini"
    const val LAUNCHER_PATH = "$LAUNCHER_DIR/boot-launcher"
    const val LAUNCHER_ASSET = "launcher/quasar-openio-launcher"

    val RC_CONTENT: String = """
        # OpenIO + Gemini ADB Helper, independent of StationBreak bootstrap.
        # init executes ELF directly; the launcher uses cmd/app_process, no sh.
        # It waits for the existing runtime; helper runs as shell UID 2000.
        service quasar_openio_boot /odm/openio-gemini/boot-launcher
            class main
            user root
            group root shell system
            seclabel u:r:shell:s0
            disabled

        on property:sys.boot_completed=1
            start quasar_openio_boot
    """.trimIndent() + "\n"
}
