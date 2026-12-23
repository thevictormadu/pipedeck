package dev.pipedeck

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.pipedeck.ui.editor.LogVirtualFile
import dev.pipedeck.ui.editor.LogEditorOpener
import dev.pipedeck.domain.model.BuildKey
import dev.pipedeck.domain.model.JobKey

/** PD-017 smoke: logs go to the main editor, exactly once per stream. */
class NavigationSmokeTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
            .useProviderForTests(dev.pipedeck.infrastructure.fake.FakeCiProvider(), testRootDisposable)
    }

    fun testLogsOpenInMainEditorAndAreDeduplicated() {
        val build = BuildKey(JobKey(TestData.pipeline("smoke"), "job"), "b-1", "7")
        LogEditorOpener.open(project, build)
        LogEditorOpener.open(project, build)
        val open = FileEditorManager.getInstance(project).openFiles.filterIsInstance<LogVirtualFile>()
        assertEquals(1, open.size)
        assertTrue(open.single().title.contains("#7"))
    }

    fun testLogTabShowsLinesHeaderAndBanner() {
        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        val failed = service.state.pipelines.flatMap { it.snapshot.jobs }.mapNotNull { it.latest }.first { it.status.isProblem }
        LogEditorOpener.open(project, failed.key)
        val file = FileEditorManager.getInstance(project).openFiles.filterIsInstance<LogVirtualFile>().single()
        val session = dev.pipedeck.application.logs.LogSessionManager.getInstance(project).session(file.key)!!
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("log lines", { !session.state.active && session.buffer.lineCount > 0 }, 20)
        // The light test editor manager does not use custom providers, so build the log editor directly.
        val editor = dev.pipedeck.ui.editor.LogFileEditor(project, file)
        try {
            val until = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < until) com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val viewer = com.intellij.util.ui.UIUtil.uiTraverser(editor.component)
                .filter(com.intellij.openapi.editor.impl.EditorComponentImpl::class.java).first()!!.editor
            assertTrue("log text was written to the viewer", viewer.document.textLength > 0)
            // Swing sends wheel events to the deepest component with a wheel listener: one on the editor content
            // would swallow them, so the scroll pane would never scroll (regression after decision 96).
            assertEquals(0, viewer.contentComponent.mouseWheelListeners.size)
            // Decision 101: the outline action, and gutter numbers that count from the start of the whole log.
            val toolbarActions = com.intellij.util.ui.UIUtil.uiTraverser(editor.component)
                .filter(com.intellij.openapi.actionSystem.impl.ActionToolbarImpl::class.java).toList()
                .flatMap { (it.actionGroup as? com.intellij.openapi.actionSystem.DefaultActionGroup)?.childActionsOrStubs?.toList().orEmpty() }
            assertTrue(toolbarActions.any { it.templateText == "Log Outline" })
            assertEquals(1, (viewer.gutter as com.intellij.openapi.editor.ex.EditorGutterComponentEx).primaryLineNumberConverter.convert(viewer, 1))
            for (w in listOf(420, 900)) paint(editor.component, w, "log")
        } finally {
            com.intellij.openapi.util.Disposer.dispose(editor)
            FileEditorManager.getInstance(project).closeFile(file)
        }
    }

    fun testDetailPanelLoadsBuilds() {
        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        // A plain pipeline and an instanced one (instance-variable chips in the header).
        val plain = service.state.pipelines.first { it.snapshot.jobs.isNotEmpty() && it.key.instanceVars.isEmpty() }
        val instanced = service.state.pipelines.first { it.snapshot.jobs.isNotEmpty() && it.key.instanceVars.size > 1 }
        val appState = dev.pipedeck.application.settings.AppSettings.getInstance().state
        for ((label, view) in listOf("detail" to plain, "instanced" to instanced, "detail-actions" to plain)) {
            appState.buildCommandsEnabled = label == "detail-actions"
            appState.aiEnabled = label == "detail-actions"
            val panel = dev.pipedeck.ui.details.PipelineDetailPanel(project, view.key, null, null)
            try {
                com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("build", { panel.selectedBuildId() != null }, 20)
                val until = System.currentTimeMillis() + 1500
                while (System.currentTimeMillis() < until) com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                // Paint offscreen at a narrow and a wide size so the custom row renderers actually run.
                for (w in listOf(320, 900)) paint(panel.component, w, label)
            } finally {
                com.intellij.openapi.util.Disposer.dispose(panel)
                appState.buildCommandsEnabled = false
            }
        }
        val list = dev.pipedeck.ui.pipelines.PipelinesPanel(project)
        try {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            for (w in listOf(320, 600)) paint(list.component, w, "list")
        } finally {
            com.intellij.openapi.util.Disposer.dispose(list)
        }
        // View Options › Layout › Cards is remembered with the view and shows the card grid instead of the list.
        val projectState = dev.pipedeck.application.settings.ProjectSettings.getInstance(project).state
        val savedView = projectState.pipelinesView
        projectState.pipelinesView = (savedView + ("layout" to "CARDS")).toMutableMap()
        val grid = dev.pipedeck.ui.pipelines.PipelinesPanel(project)
        try {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val cards = com.intellij.util.ui.UIUtil.findComponentOfType(grid.component, dev.pipedeck.ui.pipelines.PipelineCards::class.java)!!
            for (w in listOf(320, 900)) paint(grid.component, w, "cards")
            assertTrue("the card grid is shown", cards.parent.parent.isVisible)
            assertTrue("cards are laid out", cards.preferredSize.height > 200)
            // New content after an empty grid must grow it (it stayed a few px tall when switching layouts).
            fun header(name: String) = dev.pipedeck.ui.pipelines.PipelineCards.CardHeader(
                name, if (name == "release") listOf("branch:main", "env:staging") else emptyList(),
            )
            val probe = dev.pipedeck.ui.pipelines.PipelineCards<String>({ dev.pipedeck.ui.pipelines.PipelineCards.Card(
                header(it), java.awt.Color.GRAY, emptyList(), null, "", null, false, false, false, null, it) }, ::header, {}, { null }, {}, {}, {})
            probe.setSize(900, 10)
            probe.set(emptyList()) { it }
            val emptyHeight = probe.preferredSize.height
            probe.set(listOf(dev.pipedeck.ui.pipelines.PipelineCards.Section("s", null, listOf("a", "b", "c")))) { it }
            assertTrue("cards grow with content ($emptyHeight)", probe.preferredSize.height > emptyHeight + 100)
            val compactHeight = probe.preferredSize.height
            probe.set(listOf(dev.pipedeck.ui.pipelines.PipelineCards.Section("s", null, listOf("a", "release", "c")))) { it }
            assertTrue("extra instance labels expand the row", probe.preferredSize.height > compactHeight)
        } finally {
            com.intellij.openapi.util.Disposer.dispose(grid)
            projectState.pipelinesView = savedView
        }
        val settings = dev.pipedeck.application.settings.AppSettings.getInstance().state
        val configurable = dev.pipedeck.ui.settings.PipeDeckConfigurable()
        try {
            val c = configurable.createComponent()!! as javax.swing.JComponent
            configurable.reset()
            val tabs = com.intellij.util.ui.UIUtil.findComponentOfType(c, com.intellij.ui.components.JBTabbedPane::class.java)!!
            assertEquals(listOf("Concourse", "Monitoring", "Kubernetes", "AI Summary", "Diagnostics"), (0 until tabs.tabCount).map { tabs.getTitleAt(it) })
            for (i in 0 until tabs.tabCount) {
                tabs.selectedIndex = i
                paint(c, 600, "settings-${tabs.getTitleAt(i).lowercase().replace(' ', '-')}")
                // Long comments wrap at the visible width instead of running off the page (800px fits the widest field).
                paint(c, 800, "settings-${tabs.getTitleAt(i).lowercase().replace(' ', '-')}")
                com.intellij.util.ui.UIUtil.uiTraverser(tabs.selectedComponent).filter(javax.swing.JEditorPane::class.java)
                    .filter { it.isVisible && it.width > 0 }.forEach {
                        val r = javax.swing.SwingUtilities.convertRectangle(it.parent, it.bounds, c)
                        assertTrue("${tabs.getTitleAt(i)}: '${javax.swing.text.html.HTMLDocument::class.java.cast(it.document).let { d -> d.getText(0, minOf(80, d.length)) }}' ends at ${r.x + r.width}; tab ${tabs.selectedComponent.width}, viewport ${javax.swing.SwingUtilities.getAncestorOfClass(javax.swing.JViewport::class.java, it)?.width}", r.x + r.width <= 800)
                    }
            }
            // Fly, kubectl and AI tool paths each have a browse button that opens the file chooser.
            val browse = com.intellij.util.ui.UIUtil.uiTraverser(c).filter(com.intellij.ui.components.fields.ExtendableTextField::class.java)
                .map { f -> f.extensions.firstOrNull()?.tooltip }.filterNotNull().toList()
            assertEquals(listOf("Choose Fly executable…", "Choose kubectl executable…", "Choose AI command-line tool…"), browse)
            // Settings lays the page out at its preferred width, so long wrapping texts (e.g. "codex was not found on PATH…") must not widen it.
            com.intellij.util.ui.UIUtil.uiTraverser(c).filter(javax.swing.JEditorPane::class.java)
                .forEach { it.text = "A long status message that should wrap. ".repeat(12) }
            c.revalidate(); com.intellij.util.ui.UIUtil.uiTraverser(c).forEach { it.invalidate() }
            assertTrue("settings preferred width ${c.preferredSize.width}", c.preferredSize.width <= 800)
            tabs.selectedIndex = 0
        } finally {
            configurable.disposeUIResources()
        }
        // Full-page sign-in state (demo has no target, so the button is disabled; layout is what matters).
        val login = dev.pipedeck.ui.common.LoginRequiredPanel(service) {}
        try {
            for (w in listOf(320, 600)) paint(login.component, w, "login")
        } finally {
            com.intellij.openapi.util.Disposer.dispose(login)
        }
    }

    fun testDetailExplainsStuckJobAndListsResources() {
        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        val key = service.state.pipelines.first { it.key.name == "payment-service" }.key
        val appState = dev.pipedeck.application.settings.AppSettings.getInstance().state
        appState.buildCommandsEnabled = true
        val panel = dev.pipedeck.ui.details.PipelineDetailPanel(project, key, "integration-tests", null)
        try {
            com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("resources", { panel.resourceNames() != null && panel.stuckFindings().isNotEmpty() }, 20)
            assertEquals("failing checks sort first", listOf("integration-db", "source"), panel.resourceNames())
            val f = panel.stuckFindings().single()
            assertEquals("integration-db", f.resource)
            assertEquals(dev.pipedeck.domain.model.StuckExplainer.Level.WARNING, f.level)
            paint(panel.component, 900, "detail-stuck")
            // Shrinking and widening again must give the notice its full width back (it used to ratchet narrower and flicker).
            fun notice() = com.intellij.util.ui.UIUtil.uiTraverser(panel.component).filter(javax.swing.JTextArea::class.java)
                .filter { it.text == f.text }.map { javax.swing.SwingUtilities.convertRectangle(it.parent, it.bounds, panel.component) }.toList()
            val wide = notice()
            assertTrue("notice laid out", wide.isNotEmpty())
            val tall = panel.component.height
            // One layout per resize, as Swing does, plus whatever the components queue afterwards.
            fun resize(w: Int) {
                panel.component.setSize(w, tall)
                com.intellij.util.ui.UIUtil.uiTraverser(panel.component).forEach { it.invalidate() }
                panel.component.validate()
                com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                panel.component.validate()
            }
            repeat(3) { resize(360); resize(900) }
            assertEquals(wide, notice())
            panel.showResources()
            for (w in listOf(420, 900)) paint(panel.component, w, "detail-resources")

            // Pausing (as the confirmed command would) shows the header notice after the refresh; the builds pane does not repeat it.
            kotlinx.coroutines.runBlocking { service.runCommand(dev.pipedeck.domain.ports.PipelineCommand.SetPipelinePaused(key, true)) }
            val notice = com.intellij.util.ui.UIUtil.uiTraverser(panel.component).filter(javax.swing.JPanel::class.java)
                .first { it.accessibleContext.accessibleName == "Pipeline paused" }
            com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("paused", { notice.isVisible }, 20)
            assertTrue("paused not repeated in the builds pane", panel.stuckFindings().none { it.kind == dev.pipedeck.domain.model.StuckExplainer.Kind.PIPELINE_PAUSED })
            paint(panel.component, 900, "detail-paused")
            kotlinx.coroutines.runBlocking { service.runCommand(dev.pipedeck.domain.ports.PipelineCommand.SetPipelinePaused(key, false)) }
            com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("unpaused", { !notice.isVisible }, 20)
        } finally {
            com.intellij.openapi.util.Disposer.dispose(panel)
            appState.buildCommandsEnabled = false
        }
    }

    fun testWorkloadCardsRender() {
        val now = java.time.Instant.now()
        val b = dev.pipedeck.application.workload.WorkloadBinding("b", "g", "deploy-dev", "dev", "dev-eks", "team-a", "web", null, "uid", now)
        val dep = dev.pipedeck.application.workload.DeploymentStatus("web", "uid", 4, 4, 3, 3, 3, 3, 0, "7", false,
            mapOf("app" to "web"), false, mapOf("app" to "web"), mapOf("web" to "registry.example/web:1.4.2"), emptyList(),
            listOf(dev.pipedeck.application.workload.ConfigMapRef("web-config", listOf("envFrom web", "volume cfg"), false)),
            secrets = listOf(dev.pipedeck.application.workload.ConfigMapRef("web-creds", listOf("env web: DB_PASSWORD"), false, secret = true)))
        fun c(name: String = "web", ready: Boolean = true, reason: String? = null, restarts: Int = 0) =
            dev.pipedeck.application.workload.ContainerInfo(name, "registry.example/web:1.4.2", "sha256:" + "ab12".repeat(16), ready, restarts,
                if (reason == null) "running" else "waiting", reason, null, if (restarts > 0) "Error" else null, if (restarts > 0) 1 else null, null)
        fun pod(n: String, current: Boolean = true, vararg cs: dev.pipedeck.application.workload.ContainerInfo) =
            dev.pipedeck.application.workload.PodInfo(n, n, "rs", "web-7", mapOf("app" to "web"), "Running", cs.toList().ifEmpty { listOf(c()) },
                now.minusSeconds(3600), false, "node-1", current)
        val ready = dev.pipedeck.application.workload.WorkloadSnapshot(b, now, dep, emptyList(), listOf(pod("web-7-a"), pod("web-7-b"), pod("web-7-c")),
            routes = listOf(dev.pipedeck.application.workload.RouteInfo("web", listOf("web.dev.example.test"), listOf("web-svc"), listOf("/api/*"), listOf("public-gw"), true, true)),
            leases = listOf(dev.pipedeck.application.workload.LeaseInfo("web-leader", "web-7-a_1", "web-7-a", now.minusSeconds(5), 15)))
        val rolling = ready.copy(deployment = dep.copy(updated = 1, conditions = listOf(dev.pipedeck.application.workload.DeploymentCondition("Progressing", "True", "ReplicaSetUpdated", null, now))),
            pods = listOf(pod("web-8-a"), pod("web-7-b", false), pod("web-7-c", false)))
        val degraded = ready.copy(deployment = dep.copy(ready = 2, available = 2, unavailable = 1),
            pods = listOf(pod("web-7-a"), pod("web-7-b"), pod("web-7-c", true, c(ready = false, reason = "CrashLoopBackOff", restarts = 14), c("sidecar"))))
        val forbidden = ready.copy(pods = null, unavailable = mapOf(dev.pipedeck.infrastructure.kube.KubeResource.PODS to
            dev.pipedeck.infrastructure.kube.KubeFailure(dev.pipedeck.infrastructure.kube.KubeFailureKind.FORBIDDEN, "pods is forbidden")))
        val gone = dev.pipedeck.application.workload.WorkloadSnapshot(b, now, failure =
            dev.pipedeck.infrastructure.kube.KubeFailure(dev.pipedeck.infrastructure.kube.KubeFailureKind.AUTH, "Not signed in", "kubelogin get-token"))
        val actions = dev.pipedeck.ui.details.WorkloadCard.Actions({}, {}, {}, podsTable = {})
        val panel = javax.swing.JPanel(com.intellij.ui.components.panels.VerticalLayout(0))
        listOf(ready to dev.pipedeck.domain.model.BuildStatus.SUCCEEDED, rolling to dev.pipedeck.domain.model.BuildStatus.RUNNING,
            degraded to dev.pipedeck.domain.model.BuildStatus.SUCCEEDED, forbidden to null, gone to null).forEach { (snap, ci) ->
            panel.add(dev.pipedeck.ui.details.WorkloadCard.build(b, snap, false, ci, now.plusSeconds(20), actions))
            panel.add(javax.swing.Box.createVerticalStrut(12))
        }
        for (width in listOf(320, 900)) paint(panel, width, "workloads", 1800)
        fun texts(c: java.awt.Container): List<java.awt.Component> = c.components.flatMap { listOf(it) + ((it as? java.awt.Container)?.let(::texts) ?: emptyList()) }
        assertEquals(listOf("All Logs", "Pods Table", "Events"), texts(panel.getComponent(0) as java.awt.Container)
            .filterIsInstance<com.intellij.ui.components.ActionLink>().map { it.text }.take(3))

        // Many pods: problems first, at most MAX_PODS, the rest behind "Open Pods Table".
        val many = degraded.copy(pods = (1..9).map { pod("web-7-$it") } + pod("web-7-x", true, c(ready = false, reason = "CrashLoopBackOff", restarts = 3)))
        val big = dev.pipedeck.ui.details.WorkloadCard.build(b, many, false, null, now, actions)
        assertEquals("web-7-x", dev.pipedeck.ui.details.WorkloadCard.shownPods(many.pods!!).first().name)
        assertEquals(dev.pipedeck.ui.details.WorkloadCard.MAX_PODS, dev.pipedeck.ui.details.WorkloadCard.shownPods(many.pods!!).size)
        assertTrue(texts(big).filterIsInstance<com.intellij.ui.components.ActionLink>().any { it.text == "Open Pods Table" })
        paint(big, 600, "workload-many-pods", 700)

        // Clicking the card's icon buttons and a pod's "Logs" link anchors popups on a component (regression: ClassCastException).
        val anchors = mutableListOf<java.awt.Component>()
        val clicking = dev.pipedeck.ui.details.WorkloadCard.Actions({}, { anchors += it }, {}, { _, c -> anchors += c })
        val card = dev.pipedeck.ui.details.WorkloadCard.build(b, ready, true, null, now, clicking)
        fun all(c: java.awt.Container): List<java.awt.Component> = c.components.flatMap { listOf(it) + ((it as? java.awt.Container)?.let(::all) ?: emptyList()) }
        val buttons = all(card).filterIsInstance<com.intellij.ui.InplaceButton>()
        assertTrue(buttons.isNotEmpty())
        buttons.forEach { it.doClick(java.awt.event.MouseEvent(it, java.awt.event.MouseEvent.MOUSE_RELEASED, 0, 0, 1, 1, 1, false)) }
        all(card).filterIsInstance<com.intellij.ui.components.ActionLink>().first { it.text == "Logs" }.doClick()
        assertTrue(anchors.isNotEmpty())
        assertTrue(anchors.all { it is com.intellij.ui.InplaceButton || it is com.intellij.ui.components.ActionLink })
    }

    fun testPodsTabRenders() {
        val now = java.time.Instant.now()
        val b = dev.pipedeck.application.workload.WorkloadBinding("d1", "g", "deploy", "nft", "dev-eks", "team-a-nft", "leas-ecp-api", "app", "uid", now)
        fun c(ready: Boolean = true, reason: String? = null, restarts: Int = 0, lastReason: String? = null, lastExit: Int? = null) =
            dev.pipedeck.application.workload.ContainerInfo("app", "registry.example/team/leas-ecp-api:1.4.2", null, ready, restarts,
                if (reason == null) "running" else "waiting", reason, "back-off 5m0s restarting failed container", lastReason, lastExit, lastExit?.let { now.minusSeconds(90) })
        fun pod(n: String, current: Boolean = true, vararg cs: dev.pipedeck.application.workload.ContainerInfo) = dev.pipedeck.application.workload.PodInfo(
            n, "uid-$n", "rs", "rs", emptyMap(), "Running", cs.toList(), now.minusSeconds(7200), false, "ip-10-0-1-23.eu-west-1.compute.internal", current)
        val file = dev.pipedeck.ui.editor.KubePodsFile(dev.pipedeck.ui.editor.KubePodsKey("d1", "d1"), b, b, null, "Pods · leas-ecp-api", "scope")
        val panel = dev.pipedeck.ui.editor.KubePodsPanel(project, file, autoRequest = false)
        com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        panel.show(dev.pipedeck.ui.editor.KubePodsPanel.Source(listOf(
            pod("leas-ecp-api-7ffd56d7fd-2cpnk", true, c()),
            pod("leas-ecp-api-7ffd56d7fd-9xk2m", true, c(ready = false, reason = "CrashLoopBackOff", restarts = 7, lastReason = "OOMKilled", lastExit = 137)),
            pod("leas-ecp-api-69c8f-985mm", false, c()),
        ), observedAt = now.minusSeconds(12)))
        assertEquals(listOf("leas-ecp-api-7ffd56d7fd-9xk2m", "leas-ecp-api-7ffd56d7fd-2cpnk", "leas-ecp-api-69c8f-985mm"), panel.rowNames())
        for (width in listOf(520, 1200)) paint(panel.component, width, "pods", 320)

        val rel = b.copy(id = "r1", kind = dev.pipedeck.application.workload.WorkloadBinding.KIND_RELEASE, name = "leas-ed")
        val tests = dev.pipedeck.ui.editor.KubePodsPanel(project, dev.pipedeck.ui.editor.KubePodsFile(dev.pipedeck.ui.editor.KubePodsKey("r1", null), rel, rel, null, "Helm tests · leas-ed", "scope"), autoRequest = false)
        com.intellij.openapi.util.Disposer.register(testRootDisposable, tests)
        fun test(n: String, phase: String, exit: Int) = dev.pipedeck.application.workload.PodInfo(n, "uid-$n", null, null, emptyMap(), phase,
            listOf(dev.pipedeck.application.workload.ContainerInfo("test", "busybox", null, false, 0, "terminated", if (exit == 0) "Completed" else "Error", null, null, null, null,
                finishedAt = now.minusSeconds(300), exitCode = exit)), now.minusSeconds(360), false, "node-1", false, "test")
        tests.show(dev.pipedeck.ui.editor.KubePodsPanel.Source(listOf(test("leas-ed-test-connection", "Failed", 1)),
            listOf(dev.pipedeck.application.workload.GoneTest(test("leas-ed-test-api", "Succeeded", 0), now.minusSeconds(3600))), now))
        assertEquals(listOf("leas-ed-test-connection", "leas-ed-test-api"), tests.rowNames())
        paint(tests.component, 900, "pods-tests", 320)
    }

    fun testRuntimeColumnsDrillDown() {
        val now = java.time.Instant.now()
        val rel = dev.pipedeck.application.workload.WorkloadBinding("r1", "g", "deploy", "nft", "dev-eks", "team-a-nft", "leas-ed", null, null, now, kind = dev.pipedeck.application.workload.WorkloadBinding.KIND_RELEASE)
        val single = dev.pipedeck.application.workload.WorkloadBinding("d1", "g", "deploy", "stable-it", "dev-eks", "team-a", "leas-ed", null, "uid", now)
        fun dep(name: String, replicas: Int, ready: Int = replicas) = dev.pipedeck.application.workload.DeploymentStatus(name, "uid", 4, 4, replicas, replicas,
            ready, ready, replicas - ready, "7", false, mapOf("app" to name), false, mapOf("app" to name), mapOf(name to "registry.example/$name:1.4.2"), emptyList(), emptyList())
        fun pod(n: String) = dev.pipedeck.application.workload.PodInfo(n, n, "rs", "rs", emptyMap(), "Running",
            listOf(dev.pipedeck.application.workload.ContainerInfo("app", "img", null, true, 0, "running", null, null, null, null, null)), now.minusSeconds(600), false, "node-1", true)
        fun child(name: String, replicas: Int, ready: Int = replicas) = rel.copy(id = "r1/$name", kind = dev.pipedeck.application.workload.WorkloadBinding.KIND_DEPLOYMENT, name = name).let {
            dev.pipedeck.application.workload.WorkloadSnapshot(it, now, dep(name, replicas, ready), emptyList(), List(ready) { i -> pod("$name-$i") })
        }
        val release = dev.pipedeck.application.workload.ReleaseSnapshot(rel, now,
            listOf(child("orchestrator", 2), child("scheduler", 2, 1), child("wiremock", 0), child("kafka-mock", 0)), tests = emptyList())
        val plain = dev.pipedeck.application.workload.WorkloadSnapshot(single, now, dep("leas-ed", 3), emptyList(), List(3) { pod("leas-ed-$it") })
        val details = mutableListOf<String>()
        val cols = dev.pipedeck.ui.details.RuntimeColumns(object : dev.pipedeck.ui.details.RuntimeColumns.Host {
            override val sharedName: String? = "leas-ed"
            override val sharedContext: String? = "dev-eks"
            override fun release(b: dev.pipedeck.application.workload.WorkloadBinding) = release.takeIf { b.id == "r1" }
            override fun snapshot(b: dev.pipedeck.application.workload.WorkloadBinding) = plain.takeIf { b.id == "d1" }
            override fun loading(id: String) = false
            override fun watched(id: String) = id == "r1"
            override fun linkMenu(b: dev.pipedeck.application.workload.WorkloadBinding, c: java.awt.Component, x: Int, y: Int) {}
            override fun lockLine(b: dev.pipedeck.application.workload.WorkloadBinding, now: java.time.Instant) =
                ("Locked by PR #671 · stubbed_functional_tests #3 · 22m" to false).takeIf { b.id == "r1" }
            override fun releaseNotices(b: dev.pipedeck.application.workload.WorkloadBinding, s: dev.pipedeck.application.workload.ReleaseSnapshot) = emptyList<javax.swing.JComponent>()
            override fun detail(link: dev.pipedeck.application.workload.WorkloadBinding, member: dev.pipedeck.ui.details.RuntimeNav.Member, now: java.time.Instant): javax.swing.JComponent {
                details += member.id
                return javax.swing.JLabel("Details of ${member.id}")
            }
            override fun detailKey(link: dev.pipedeck.application.workload.WorkloadBinding, member: dev.pipedeck.ui.details.RuntimeNav.Member) = member.id
        })
        cols.update(listOf(rel, single), now, false)
        val lists = com.intellij.util.ui.UIUtil.uiTraverser(cols.component).filter(com.intellij.ui.components.JBList::class.java).toList()
        assertEquals(2, lists.size)
        val (linkList, memberList) = lists
        assertEquals(2, linkList.model.size)
        linkList.selectedIndex = 0
        com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val ids = (0 until memberList.model.size).map { (memberList.model.getElementAt(it) as dev.pipedeck.ui.details.RuntimeNav.Member).id }
        assertTrue(ids.toString(), ids.containsAll(listOf("r1/orchestrator", "r1/scheduler", "r1#stubs")))
        memberList.selectedIndex = ids.indexOf("r1/scheduler")
        com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("r1/scheduler", details.last())
        cols.update(listOf(rel, single), now.plusSeconds(5), false)
        assertEquals("a poll keeps the selection", "r1/scheduler", (memberList.selectedValue as dev.pipedeck.ui.details.RuntimeNav.Member).id)
        for (width in listOf(1000, 700, 420)) paint(cols.component, width, "runtime-columns", 320)
        fun shows(c: java.awt.Component) = generateSequence(c) { it.parent }.takeWhile { it !== cols.component }.all { it.isVisible }
        val back = com.intellij.util.ui.UIUtil.uiTraverser(cols.component).filter(com.intellij.ui.components.ActionLink::class.java).first { it.toolTipText == "Back" }
        assertTrue("narrow: only the details, with Back", shows(back) && !shows(memberList))
        back.doClick(); paint(cols.component, 420, "runtime-back", 320)
        assertTrue("Back shows the members and stays there", shows(memberList) && !shows(linkList))
        back.doClick(); paint(cols.component, 420, "runtime-back", 320)
        assertTrue("Back again shows the workloads, without Back", shows(linkList) && !shows(back))
        paint(cols.component, 1000, "runtime-columns", 320)
        linkList.selectedIndex = (0 until linkList.model.size).first { (linkList.model.getElementAt(it) as dev.pipedeck.application.workload.WorkloadBinding).id == "d1" }
        com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("a Deployment link shows its details directly", "d1", details.last())
        paint(cols.component, 1000, "runtime-deployment", 320)
        // Helm tests are a table too: the pod name shrinks, the result, exit and time stay readable.
        val failed = dev.pipedeck.application.workload.PodInfo("leas-nft-test-connection-and-schema", "t1", null, null,
            mapOf("app.kubernetes.io/version" to "0.353.0"), "Failed",
            listOf(dev.pipedeck.application.workload.ContainerInfo("test", "img", null, false, 0, "terminated", "Error", null, null, null, null,
                finishedAt = now.minusSeconds(90), exitCode = 1)), now.minusSeconds(300), false, "node-1", helmHook = "test")
        val tests = javax.swing.JPanel(com.intellij.ui.components.panels.VerticalLayout(0)).apply {
            dev.pipedeck.ui.details.ReleaseCard.tests(release.copy(tests = listOf(failed)), now, {}, {}).forEach { add(it) }
        }
        assertTrue(tests.componentCount > 1)
        for (width in listOf(360, 700)) paint(tests, width, "helm-tests", 120)
        assertTrue("a Deployment link has no members column", !shows(memberList) && shows(linkList))
        @Suppress("UNCHECKED_CAST") val typed = linkList as javax.swing.JList<dev.pipedeck.application.workload.WorkloadBinding>
        val row = typed.cellRenderer.getListCellRendererComponent(typed, typed.model.getElementAt(0), 0, false, false) as java.awt.Container
        assertTrue("the workload row names the lock holder", com.intellij.util.ui.UIUtil.uiTraverser(row).filter(javax.swing.JLabel::class.java).any { it.text.startsWith("Locked by PR #671") })
        // Environment lock block (decision 102): held by an unnamed version, renewal overdue, commits off.
        val lock = dev.pipedeck.application.workload.EnvLock("leas-ed-orchestrator", "leas-ed-orchestrator-0.325.0-SNAPSHOT-314422fb",
            now.minusSeconds(1320), now.minusSeconds(300), 60)
        val block = dev.pipedeck.ui.details.EnvLockUi.block(dev.pipedeck.ui.details.EnvLockUi.Resolved(lock, null, deployedHere = true, commitsOff = true), now, {}, {})
        paint(block, 420, "env-lock", 140)
        val texts = com.intellij.util.ui.UIUtil.uiTraverser(block).map { (it as? dev.pipedeck.ui.common.WrappingText)?.text ?: (it as? javax.swing.AbstractButton)?.text ?: "" }.toList().joinToString("\n")
        assertTrue(texts, texts.contains("Locked by 0.325.0-SNAPSHOT-314422fb") && texts.contains("this environment runs the holder's version") &&
            texts.contains("Not renewed") && texts.contains("Turn on build commits"))
    }

    fun testAiSummaryTabStreamsRenderedMarkdown() {
        val dir = java.nio.file.Files.createTempDirectory("pipedeck-ai-smoke")
        val script = dir.resolve("fake-ai").also {
            java.nio.file.Files.writeString(it, "#!/bin/sh\ncat > /dev/null\nprintf '## What failed\\nThe unit test **Refund_Should_Reject_Negative** failed.\\n\\n## Key error lines\\n```\\nExpected: InvalidOperationException  But was: no exception\\nERRO[0000] download failed: fetch descriptor: GET https://registry.example.test/v2/cp-shared/release/cp-shared-tooling/alpine-dotnet8-java17-buildpack/manifests/sha256-0123456789abcdef: NOT_FOUND\\n```\\n- Check `PaymentsTests.cs:42`\\n- <img src=x> stays text\\n'\n")
            it.toFile().setExecutable(true)
        }
        val request = dev.pipedeck.application.ai.AiRequest.prepare(
            dev.pipedeck.application.ai.AiSource.Build("payments › unit-tests #57", listOf("Job" to "unit-tests")),
            listOf("running tests", "token=hunter2secret", "Failed PaymentsTests.Refund_Should_Reject_Negative"))
        val file = dev.pipedeck.ui.ai.AiSummaryFile("smoke", request,
            dev.pipedeck.infrastructure.ai.AiConfig(dev.pipedeck.application.ai.AiPreset.CUSTOM, script.toString(), "", ""))
        val panel = dev.pipedeck.ui.ai.AiSummaryPanel(project, file)
        com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val pane = com.intellij.util.ui.UIUtil.uiTraverser(panel.component).filter(javax.swing.JEditorPane::class.java).first()!!
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("answer", { pane.text.contains("Refund_Should_Reject_Negative") && !pane.text.contains("Waiting") }, 20)
        val until = System.currentTimeMillis() + 500
        while (System.currentTimeMillis() < until) com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertFalse(pane.text.contains("<img"))
        assertFalse(request.prompt.contains("hunter2secret"))
        for (width in listOf(420, 900)) paint(panel.component, width, "ai-summary", 520)
        dir.toFile().deleteRecursively()
    }

    fun testPodLogAndEventsPanelsRender() {
        val now = java.time.Instant.now()
        val b = dev.pipedeck.application.workload.WorkloadBinding("b", "g", "deploy-dev", "dev", "dev-eks", "team-a", "web", "app", "uid", now)
        val key = dev.pipedeck.ui.editor.KubeLogKey("dev-eks", "team-a", "web-7d9-abc", "pod-uid", "app", previous = false)
        val file = dev.pipedeck.ui.editor.KubeLogFile(key, b, null, listOf("app", "sidecar"), "web-7d9-abc · app", "scope")
        val text = (1..40).joinToString("") { i -> when {
            i == 31 -> "ERROR failed to reach upstream (synthetic)\n"
            i > 36 -> "{\"@timestamp\":\"2026-12-17T09:50:0${i - 30}Z\",\"message\":\"request $i\",\"log\":{\"level\":\"INFO\",\"line\":$i}}\n"
            else -> "2026-12-17 request $i handled in ${i}ms\n"
        } }
        val session = dev.pipedeck.application.logs.LogSession(key, "t", {
            dev.pipedeck.domain.ports.LogStreamInfo(dev.pipedeck.domain.ports.LogMode.LIVE, kotlinx.coroutines.flow.flowOf(
                dev.pipedeck.domain.ports.LogEvent.Chunk(text), dev.pipedeck.domain.ports.LogEvent.Completed))
        }, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), 1000, retryDelaysMs = emptyList())
        session.start()
        val logPanel = dev.pipedeck.ui.editor.KubeLogPanel(project, file, session)
        com.intellij.openapi.util.Disposer.register(testRootDisposable, logPanel)
        com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(dev.pipedeck.application.logs.LogState.COMPLETED, session.state)
        for (width in listOf(420, 1000)) paint(logPanel.component, width, "pod-log", 600)
        logPanel.javaClass.getDeclaredField("formatJson").apply { isAccessible = true }.setBoolean(logPanel, true)
        logPanel.javaClass.getDeclaredMethod("rerender").apply { isAccessible = true }.invoke(logPanel)
        val doc = (logPanel.javaClass.getDeclaredField("document").apply { isAccessible = true }.get(logPanel) as com.intellij.openapi.editor.Document).text
        assertTrue(doc, doc.contains("{\n  \"@timestamp\": \"2026-12-17T09:50:07Z\",\n  \"message\": \"request 37\",\n  \"log\": {\n    \"level\": \"INFO\","))
        assertTrue(doc.contains("ERROR failed to reach upstream (synthetic)\n2026-12-17 request 32"))
        assertEquals(36 + 4 * 8 + 1, doc.lines().size)
        val marks = logPanel.javaClass.getDeclaredField("jsonHighlighters").apply { isAccessible = true }.get(logPanel) as List<*>
        assertEquals(4 * 9, marks.size) // per JSON line: 5 keys, 3 strings, 1 number

        val scope = dev.pipedeck.application.workload.EventScope.Deployment(b)
        val events = dev.pipedeck.ui.editor.KubeEventsPanel(project, dev.pipedeck.ui.editor.KubeEventsFile(scope, null, "Events · web", "scope"), autoLoad = false)
        com.intellij.openapi.util.Disposer.register(testRootDisposable, events)
        fun e(type: String, reason: String, kind: String, name: String, msg: String, ago: Long, count: Int = 1) =
            dev.pipedeck.application.workload.KubeEventInfo("u$reason$ago", type, reason, msg, kind, name, "x", count, now.minusSeconds(ago + 600), now.minusSeconds(ago), "kubelet")
        events.show(dev.pipedeck.application.workload.EventsResult(now, listOf(
            e("Normal", "ScalingReplicaSet", "Deployment", "web", "Scaled up replica set web-8 to 1", 900),
            e("Normal", "Pulled", "Pod", "web-8-a", "Container image already present on machine", 840),
            e("Warning", "BackOff", "Pod", "web-8-a", "Back-off restarting failed container app in pod web-8-a", 60, 14),
            e("Warning", "Unhealthy", "Pod", "web-8-a", "Readiness probe failed: HTTP probe failed with statuscode: 503", 30, 6),
        ), partial = listOf("Pods (not allowed)"), objects = 3))
        for (width in listOf(420, 1000)) paint(events.component, width, "events", 500)
    }

    fun testWorkloadLinksSurviveSaveAndReload() {
        val now = java.time.Instant.parse("2026-12-17T12:00:00Z")
        val b = dev.pipedeck.application.workload.WorkloadBinding("b1", "concourse|srv|team|leas-ed-orchestrator", "deploy", "stable-it",
            "sky-cks-cti-dev-eu-west-1-eks", "cp-olympus-leasedo-stable-it", "leas-ed-orchestrator", "leas-ed-orchestrator", "uid-1", now)
        val state = dev.pipedeck.application.settings.ProjectSettings.State().apply {
            workloadBindings = mutableListOf(dev.pipedeck.application.workload.WorkloadBindingStore.write(b))
            dismissedWorkloadSuggestions = mutableListOf("g|ctx|ns|web")
        }
        val xml = com.intellij.util.xmlb.XmlSerializer.serialize(state)
        val back = com.intellij.util.xmlb.XmlSerializer.deserialize(xml, dev.pipedeck.application.settings.ProjectSettings.State::class.java)
        assertEquals(listOf(b), dev.pipedeck.application.workload.WorkloadBindingStore.read(back.workloadBindings))
        assertEquals(listOf("g|ctx|ns|web"), back.dismissedWorkloadSuggestions)
    }

    fun testLinkDialogSaveReenabledAfterEarlySave() {
        val appState = dev.pipedeck.application.settings.AppSettings.getInstance().state
        val savedNamespaces = appState.kubeNamespace
        appState.kubeNamespace = "team-x, ns-a"
        val d = dev.pipedeck.ui.details.WorkloadLinkDialog(project, "g", "p", listOf("deploy"), null,
            dev.pipedeck.application.workload.WorkloadSuggestion("ctx", "ns-a", "web", "stable-it", listOf("r"), 130))
        appState.kubeNamespace = savedNamespaces
        @Suppress("UNCHECKED_CAST")
        val nsModel = d.javaClass.getDeclaredField("namespaceModel").apply { isAccessible = true }.get(d) as com.intellij.ui.CollectionComboBoxModel<String>
        assertEquals("configured namespaces are offered", listOf("team-x", "ns-a"), nsModel.items)
        assertEquals("ns-a", nsModel.selectedItem)
        val ok = d.javaClass.superclass.getDeclaredMethod("getOKAction").apply { isAccessible = true }.invoke(d) as javax.swing.Action
        ok.actionPerformed(java.awt.event.ActionEvent(this, 0, ""))
        com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertFalse(d.isOKActionEnabled)
        val f = d.javaClass.getDeclaredField("verified").apply { isAccessible = true }
        val t = d.javaClass.getDeclaredMethod("target").apply { isAccessible = true }.invoke(d) as String
        f.set(d, t to dev.pipedeck.application.workload.Verification.Verified(
            dev.pipedeck.application.workload.DeploymentFacts("web", "uid", 3, 3, listOf("c"), true, "1"), emptyMap()))
        d.javaClass.getDeclaredMethod("enableSaveWhenValid").apply { isAccessible = true }.invoke(d)
        assertTrue("Save is enabled again once verified", d.isOKActionEnabled)
        com.intellij.openapi.util.Disposer.dispose(d.disposable)
    }

    fun testPipelinesViewSurvivesRestart() {
        val prefs = dev.pipedeck.application.settings.ProjectSettings.getInstance(project).state
        prefs.pipelinesView = mutableMapOf("sort" to "NAME", "grouping" to "NONE", "scope" to "ALL", "range" to "ANY", "status" to "FAILED", "team" to "gone-team")
        val list = dev.pipedeck.ui.pipelines.PipelinesPanel(project)
        try {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val f = list.javaClass.getDeclaredField("filter").apply { isAccessible = true }.get(list) as dev.pipedeck.application.filter.PipelineFilter
            assertEquals(dev.pipedeck.application.filter.PipelineSort.NAME, f.sort)
            assertEquals(setOf(dev.pipedeck.application.filter.PipelineStatusChoice.FAILED), f.statuses)
            assertNull("a team that is not loaded any more is dropped", f.team)
            assertEquals("NONE", prefs.pipelinesView["grouping"])
            assertNull(prefs.pipelinesView["team"])
        } finally {
            com.intellij.openapi.util.Disposer.dispose(list)
            prefs.pipelinesView = mutableMapOf()
        }
    }

    fun testContextComboOpensSearchablePopupOnClick() {
        val box = dev.pipedeck.ui.common.SearchableComboBox(com.intellij.ui.CollectionComboBoxModel(mutableListOf("a", "b")), "Context")
            .apply { isEditable = true }
        assertFalse("arrow click must open the chooser popup, not the plain list", box.lafListReachableByMouse())
        box.updateUI()
        assertFalse("still rewired after a theme change", box.lafListReachableByMouse())
        val buttons = box.components.filterIsInstance<javax.swing.JButton>()
        assertTrue("combo has an arrow button", buttons.isNotEmpty())
        assertTrue(buttons.all { b -> b.mouseListeners.count { it.javaClass.name.endsWith("OpenOnPress") } == 1 })
        val rows = com.intellij.ui.components.JBList(listOf("dev.cosmic.sky", "docker-desktop", "prod.example.eks")).apply {
            cellRenderer = dev.pipedeck.ui.common.SearchableComboBox.Row("docker-desktop"); selectedIndex = 0
        }
        paint(rows, 360, "context-popup-rows", 90)
        val contexts = mutableListOf("dev.cosmic.sky", "docker-desktop", "prod-eu-west-1-eks", "sky-dev-eks")
        val chooser = dev.pipedeck.ui.common.SearchableComboBox(com.intellij.ui.CollectionComboBoxModel(contexts), "Context").createChooser()
        try {
            val filtered = com.intellij.util.ui.UIUtil.uiTraverser(chooser.content).filter(com.intellij.ui.speedSearch.ListWithFilter::class.java).first()
            assertNotNull("chooser filters the list", filtered)
            val field = com.intellij.util.ui.UIUtil.uiTraverser(filtered).filter(com.intellij.ui.SearchTextField::class.java).first()
            assertTrue("filter field shown before typing", field != null && field.isVisible)
            val list = filtered!!.list
            for (ch in "sky") {
                val typed = java.awt.event.KeyEvent(list, java.awt.event.KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0, java.awt.event.KeyEvent.VK_UNDEFINED, ch)
                list.keyListeners.forEach { it.keyTyped(typed) }
            }
            assertEquals("typed text shows in the filter field", "sky", field!!.text)
            assertEquals(listOf("dev.cosmic.sky", "sky-dev-eks"), (0 until list.model.size).map { list.model.getElementAt(it) })
        } finally {
            com.intellij.openapi.util.Disposer.dispose(chooser)
        }
    }

    fun testBuildRowsShowTheirCommitWhenTurnedOn() {
        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        val key = service.state.pipelines.first { it.key.name == "payment-service" }.key
        val appState = dev.pipedeck.application.settings.AppSettings.getInstance().state
        appState.concourseApiEnabled = true
        val panel = dev.pipedeck.ui.details.PipelineDetailPanel(project, key, "integration-tests", null)
        try {
            com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("commits", { panel.buildIds().isNotEmpty() && panel.buildIds().all { panel.commitsOf(it) != null } }, 20)
            val c = panel.commitsOf(panel.selectedBuildId()!!)!!.single()
            assertEquals("Fix flaky retry in integration-tests", c.subject)
            paint(panel.component, 900, "detail-commits")
        } finally {
            com.intellij.openapi.util.Disposer.dispose(panel)
            appState.concourseApiEnabled = false
        }
    }

    fun testGotoPipelineIsInNavigateMenuAndFilters() {
        val am = com.intellij.openapi.actionSystem.ActionManager.getInstance()
        val action = am.getAction("PipeDeck.GotoPipeline")
        assertTrue(action is dev.pipedeck.ui.navigation.GotoPipelineAction)
        val group = am.getAction("GoToTargetEx") as com.intellij.openapi.actionSystem.DefaultActionGroup
        assertTrue("in Navigate menu", group.childActionsOrStubs.any { am.getId(it) == "PipeDeck.GotoPipeline" })

        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        val targets = dev.pipedeck.ui.navigation.GotoTarget.all(service)
        assertTrue(targets.any { it.text == "payment-service/integration-tests" })
        val popup = (action as dev.pipedeck.ui.navigation.GotoPipelineAction).createPopup(project, targets)
        try {
            val filtered = com.intellij.util.ui.UIUtil.uiTraverser(popup.content).filter(com.intellij.ui.speedSearch.ListWithFilter::class.java).first()!!
            val list = filtered.list
            for (ch in "integration") {
                val typed = java.awt.event.KeyEvent(list, java.awt.event.KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0, java.awt.event.KeyEvent.VK_UNDEFINED, ch)
                list.keyListeners.forEach { it.keyTyped(typed) }
            }
            val shown = (0 until list.model.size).map { (list.model.getElementAt(it) as dev.pipedeck.ui.navigation.GotoTarget).text }
            assertTrue(shown.isNotEmpty() && shown.all { it.contains("integration") })
            paint(list, 520, "goto-pipeline", 200)
        } finally {
            com.intellij.openapi.util.Disposer.dispose(popup)
        }

    }

    fun testNamespacePillsAcceptOneValueAtATime() {
        var changes = 0
        val input = dev.pipedeck.ui.common.PillInput("Type a namespace and press Enter",
            { if (it.isEmpty() || dev.pipedeck.infrastructure.kube.KubeScope.validNamespace(it)) null else "invalid" }) { changes++ }
        input.field.text = "team-a"
        assertTrue(input.commit())
        input.field.text = "Bad_NS"
        assertFalse(input.commit())
        assertEquals("Bad_NS", input.field.text)
        assertEquals(listOf("team-a"), input.values)
        input.field.text = "team-b"
        assertEquals(listOf("team-a", "team-b"), input.valuesIncludingTyped())
        assertEquals(listOf("team-a"), input.values)
        input.commit()
        input.field.text = "team-a"
        input.commit()
        assertEquals(listOf("team-a", "team-b"), input.values)
        assertEquals("", input.field.text)
        assertEquals(2, changes)
        input.field.text = "Nope!"
        input.commit()
        paint(input, 460, "namespace-pills", 120)
    }

    fun testStatusBadgeKeepsItsSizeWhenItsCellIsAPixelShort() {
        // GridBagLayout uses minimum sizes when the cell is short; the badge must not collapse to nothing.
        val b = dev.pipedeck.ui.common.BadgeComponent()
        b.update(dev.pipedeck.ui.common.statusBadge(dev.pipedeck.domain.model.BuildStatus.FAILED), false, false)
        val box = javax.swing.JPanel(java.awt.GridBagLayout()).apply { add(b) }
        val p = box.preferredSize
        box.setSize(p.width, p.height - 1); box.doLayout()
        assertEquals(p.width, b.width)
        assertTrue(b.height > 0)
    }

    fun testStarAfterTheNameTogglesTheFavourite() {
        // Decision 121: a single pipeline's star sits after its name and is clickable; the name itself still opens.
        var starred = false
        var stars = 0
        var opened = 0
        val list = dev.pipedeck.ui.common.RowList(
            com.intellij.ui.CollectionListModel(listOf("p")),
            { dev.pipedeck.ui.common.RowContent("my-pipeline", "my-pipeline", starred = starred, starToggle = true) },
            { it }, { opened++ }, { null }, onStar = { stars++; starred = !starred },
        )
        paint(list, 400, "star-after-name", 80)
        val cell = list.getCellBounds(0, 0)
        val r = list.rowRenderer!!
        val y = cell.y + cell.height / 4
        val hit = (cell.x until cell.x + cell.width).firstOrNull { r.starAt(list, "p", 0, cell, java.awt.Point(it, y)) }
            ?: (cell.y until cell.y + cell.height).firstNotNullOfOrNull { yy -> (cell.x until cell.x + cell.width).firstOrNull { r.starAt(list, "p", 0, cell, java.awt.Point(it, yy)) }?.let { java.awt.Point(it, yy) } }?.x
        assertNotNull("a star after the name", hit)
        fun click(x: Int, yy: Int) = list.dispatchEvent(java.awt.event.MouseEvent(list, java.awt.event.MouseEvent.MOUSE_CLICKED, 0, 0, x, yy, x, yy, 1, false, java.awt.event.MouseEvent.BUTTON1))
        val starY = (cell.y until cell.y + cell.height).first { r.starAt(list, "p", 0, cell, java.awt.Point(hit!!, it)) }
        click(hit!! + 2, starY + 2)
        assertEquals(1, stars)
        assertTrue(starred)
        click(cell.x + 3, starY + 2)
        assertEquals(1, stars)
    }

    private fun paint(c: javax.swing.JComponent, width: Int, label: String, height: Int = 900) {
        c.setSize(width, height)
        repeat(3) {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            // Lightweight peers for lists only (some are added on resize), so their renderers get laid out headlessly.
            com.intellij.util.ui.UIUtil.uiTraverser(c).filter(javax.swing.JList::class.java).forEach { if (!it.isDisplayable) it.addNotify() }
            com.intellij.util.ui.UIUtil.uiTraverser(c).forEach { it.invalidate() }
            com.intellij.util.ui.UIUtil.uiTraverser(c).forEach { it.doLayout() }
        }
        val img = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try { c.paint(g) } finally { g.dispose() }
        System.getProperty("pipedeck.snapshotDir")?.let { dir ->
            javax.imageio.ImageIO.write(img, "png", java.io.File(dir, "$label-$width.png"))
        }
    }
}
