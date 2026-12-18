package dev.pipedeck

import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.ui.navigation.GotoTarget
import org.junit.Assert.assertEquals
import org.junit.Test

class GotoTargetTest {
    private fun p(name: String) = PipelineKey("concourse", "https://ci", "team", name, name)
    private val targets = listOf(
        GotoTarget(p("payment-service"), null, BuildStatus.FAILED, false),
        GotoTarget(p("payment-service"), "integration-tests", BuildStatus.FAILED, false),
        GotoTarget(p("payment-service"), "deploy-prod", BuildStatus.SUCCEEDED, false),
        GotoTarget(p("web-frontend"), null, BuildStatus.SUCCEEDED, false),
        GotoTarget(p("web-frontend"), "deploy-prod", BuildStatus.SUCCEEDED, false),
    )

    @Test
    fun blankPatternListsEverything() = assertEquals(targets, GotoTarget.matching(targets, " "))

    @Test
    fun matchesPipelineSlashJobByWordStartsAnywhere() {
        assertEquals(listOf("payment-service/deploy-prod"), GotoTarget.matching(targets, "pay/dep").map { it.text })
        assertEquals(setOf("payment-service/deploy-prod", "web-frontend/deploy-prod"),
            GotoTarget.matching(targets, "deploy").map { it.text }.toSet())
        assertEquals(listOf("payment-service/integration-tests"), GotoTarget.matching(targets, "int-tests").map { it.text })
        assertEquals(emptyList<GotoTarget>(), GotoTarget.matching(targets, "nothing"))
    }

    @Test
    fun pipelineRanksBeforeItsJobsForThePipelineName() {
        assertEquals("payment-service", GotoTarget.matching(targets, "payment").first().text)
    }
}
