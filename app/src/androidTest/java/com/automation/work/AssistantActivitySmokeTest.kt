package com.automation.work

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AssistantActivitySmokeTest {

    @Test
    fun assistantActivity_launches() {
        ActivityScenario.launch(AssistantActivity::class.java).use { scenario ->
            var resumed = false
            scenario.onActivity { activity ->
                resumed = !activity.isFinishing
            }
            assertTrue(resumed)
        }
    }

    @Test
    fun assistantCommandReceiver_declared() {
        val receiver = AssistantCommandReceiver()
        assertTrue(receiver.javaClass.name.contains("AssistantCommandReceiver"))
        assertTrue(AssistantCommandReceiver.ACTION == "com.automation.work.ASSISTANT_COMMAND")
    }
}
