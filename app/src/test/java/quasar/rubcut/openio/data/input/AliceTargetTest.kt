package quasar.rubcut.openio.data.input

import org.junit.Assert.*
import org.junit.Test

class AliceTargetTest {
    @Test fun activityAcceptsShortAndExternalClassNames() {
        assertEquals("ru.geministation.MainActivity", AliceTarget("activity", "ru.geministation", ".MainActivity").className)
        assertEquals("dev.example.ui.Home", AliceTarget("activity", "org.example", "dev.example.ui.Home").className)
    }

    @Test fun plainActionsAndIntentUrisHaveDifferentParsers() {
        assertTrue(AliceTarget("intent", intent = "android.intent.action.ASSIST").isAction)
        assertFalse(AliceTarget("intent", intent = "https://example.org").isAction)
        assertFalse(AliceTarget("intent", intent = "intent:#Intent;action=org.app.SHOW;S.key=value;end", delivery = "broadcast").isAction)
    }

    @Test fun rejectIncompleteAndMixedTargets() {
        val cases = listOf<() -> AliceTarget>(
            { AliceTarget("activity", "ru.geministation") }, { AliceTarget("app") },
            { AliceTarget("app", "com.example/.Main") }, { AliceTarget("intent", intent = "intent:#Intent;action=bad") },
            { AliceTarget("intent", intent = "am start -n com.example/.Main") },
            { AliceTarget("intent", intent = "test", delivery = "shell") },
            { AliceTarget("app", "org.example", delivery = "foreground_service") },
            { AliceTarget("none", "org.example") }, { AliceTarget("app", "org.example", intent = "test") },
        )
        for (create in cases) assertThrows(IllegalArgumentException::class.java) { create() }
    }
}
