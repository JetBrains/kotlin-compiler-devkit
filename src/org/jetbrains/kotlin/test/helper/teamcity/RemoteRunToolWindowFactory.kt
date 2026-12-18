package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.dvcs.repo.VcsRepositoryManager
import com.intellij.dvcs.repo.VcsRepositoryMappingListener
import com.intellij.execution.Executor
import com.intellij.execution.Location
import com.intellij.execution.PsiLocation
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.setToolTipText
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.*
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.psi.NavigatablePsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.codeStyle.MinusculeMatcher
import com.intellij.psi.codeStyle.NameUtil
import com.intellij.ui.*
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.speedSearch.SpeedSearchUtil
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.IconUtil
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import git4idea.branch.GitBrancher
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.actions.test.data.manager.TestDataFilesLookup
import org.jetbrains.kotlin.test.helper.executor.RunAndApplyDiffsExecutor
import org.jetbrains.kotlin.test.helper.git.BranchWorktree
import org.jetbrains.kotlin.test.helper.git.Git
import org.jetbrains.kotlin.test.helper.git.currentBranchName
import org.jetbrains.kotlin.test.helper.git.kotlinMonorepoRepository
import org.jetbrains.kotlin.test.helper.github.*
import org.jetbrains.kotlin.test.helper.runAnything.findAndLaunchTestsByFqReferences
import org.jetbrains.kotlin.test.helper.toast
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeCellRenderer
import javax.swing.tree.TreePath
import kotlin.io.path.name
import kotlin.time.Duration.Companion.seconds

/**
 * The Remote Run tool window, shown to the user as "Kotlin PRs & Builds", is only offered in Kotlin
 * monorepo projects.
 */
class RemoteRunToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun shouldBeAvailable(project: Project): Boolean = project.kotlinMonorepoRepository() != null

    /**
     * Git detects repositories asynchronously after the project opened, so [shouldBeAvailable]
     * usually runs too early: re-evaluate the availability whenever the repository mapping changes.
     */
    override fun init(toolWindow: ToolWindow) {
        val project = toolWindow.project

        project.messageBus.connect(toolWindow.disposable).subscribe(
            VcsRepositoryManager.VCS_REPOSITORY_MAPPING_UPDATED,
            VcsRepositoryMappingListener {
                ApplicationManager.getApplication().invokeLater(
                    { toolWindow.isAvailable = shouldBeAvailable(project) },
                    project.disposed,
                )
            },
        )
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = RemoteRunToolWindowPanel(project, toolWindow)

        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.isCloseable = false
        Disposer.register(content, panel)

        toolWindow.contentManager.addContent(content)
    }
}

/**
 * One branch group in the tree.
 */
private class BranchGroupNode(val group: RemoteRunBranchGroup) : DefaultMutableTreeNode(group) {
    override fun isLeaf(): Boolean = false
}

/**
 * One branch under its group.
 *
 * @property differingRemoteName the name of the branch on GitHub and TeamCity if it is not [branchName].
 * @property isRemoteOnly whether the branch does not exist locally; see [buildsOfListedBranches] for why it is listed.
 * @property pullRequest the open or merged pull request of the branch.
 * @property otherWorktrees where the branch is checked out besides the project's own checkout.
 * @property isPinned whether the branch has builds that are listed only because the user requested them.
 */
private class BranchNode(
    val branchName: String,
    val differingRemoteName: String?,
    val isCurrent: Boolean,
    val isRemoteOnly: Boolean,
    val pullRequest: BranchPullRequest?,
    val reviewBadge: RemoteRunReviewBadge?,
    val otherWorktrees: List<BranchWorktree>,
    val isPinned: Boolean,
) : DefaultMutableTreeNode(branchName) {
    override fun isLeaf(): Boolean = false
}

/**
 * One build under its branch: a remembered launch or a fetched aggregate build.
 *
 * @property isPinned whether the build is listed only because the user requested the builds of its branch.
 */
internal class BuildNode(
    val build: RememberedTeamCityBuild,
    val failedTests: FailedTestsResult?,
    val isPinned: Boolean = false,
) : DefaultMutableTreeNode(build.buildId) {
    override fun isLeaf(): Boolean = failedTests == null ||
        failedTests.tests.isEmpty() && failedTests.remainingCount == 0
}

internal class FailedTestNode(
    val build: RememberedTeamCityBuild,
    val test: FailedTest,
) : DefaultMutableTreeNode(test.displayName) {
    override fun isLeaf(): Boolean = true
}

internal class FailedTestClassNode(
    val build: RememberedTeamCityBuild,
    val classFqName: String,
    val testCount: Int,
) : DefaultMutableTreeNode(classFqName) {
    override fun isLeaf(): Boolean = false
}

internal class MoreFailedTestsNode(
    val build: RememberedTeamCityBuild,
    val count: Int,
) : DefaultMutableTreeNode(count) {
    override fun isLeaf(): Boolean = true
}

/**
 * The launch in flight, shown with a spinner on top of its branch until the build is remembered.
 */
private class PendingLaunchNode(val progress: TeamCityLaunchProgress) : DefaultMutableTreeNode(progress.stepText) {
    override fun isLeaf(): Boolean = true
}

/**
 * Everything the tree shows; the tree is rebuilt only when this changes.
 *
 * The branches go by the names they are listed by, which [remoteBranchNames] translates.
 */
private data class TreeContent(
    val currentBranchName: String?,
    val localBranchNames: List<String>,
    val remoteBranchNames: RemoteBranchNames,
    val launchProgress: TeamCityLaunchProgress?,
    val builds: List<RememberedTeamCityBuild>,
    val pinnedBuildIds: Set<String>,
    val failedTests: Map<String, FailedTestsResult>,
    val pullRequestsByBranch: Map<String, BranchPullRequest>,
    val remotePullRequestBranchNames: List<String>,
    val otherWorktreesByBranch: Map<String, List<BranchWorktree>>,
    val filterText: String,
) {
    val pullRequestTitlesByBranch: Map<String, String>
        get() = pullRequestsByBranch.mapValues { (_, pullRequest) -> pullRequest.title }
}

/**
 * The Remote Run tool window body: all local branches and their TeamCity builds grouped by branch —
 * remembered launches plus the aggregate builds fetched for the branches. The branches are grouped by
 * the status of their pull request, see [RemoteRunBranchGroup], with the currently checked out branch
 * first in its group; see [orderRemoteRunBranchNames]. Branches that do not exist locally are listed
 * only for the user's own open pull requests and for unfinished runs, see [buildsOfListedBranches].
 *
 * Build statuses come from [TeamCityBuildStatusService]'s cache, which polls only while this
 * tool window is visible; status changes merely repaint the tree, structure changes rebuild it.
 */
private class RemoteRunToolWindowPanel(
    private val project: Project,
    private val toolWindow: ToolWindow,
) : SimpleToolWindowPanel(false, true), Disposable {

    private val navigationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val treeModel = DefaultTreeModel(DefaultMutableTreeNode("Remote Run"))
    private val tree = Tree(treeModel)
    private val branchExpansionState = RemoteRunBranchExpansionState(
        tree,
        groupForPath = { path -> (path.lastPathComponent as? BranchGroupNode)?.group },
        branchNameForPath = { path -> (path.lastPathComponent as? BranchNode)?.branchName },
    )
    private val searchField = SearchTextField(false)
    private val elapsedTimeTimer = Timer(1_000) { tree.repaint() }
    private val fetchStatusLabel = JBLabel()

    private val actionToolbar: ActionToolbar

    /**
     * What the tree currently shows; null before the first build. EDT only.
     */
    private var shownContent: TreeContent? = null

    /**
     * The worktrees besides the project's own checkout, by the branch checked out there; kept up to
     * date by [worktreesJob]. EDT only.
     */
    private var otherWorktreesByBranch: Map<String, List<BranchWorktree>> = emptyMap()

    /**
     * Reloads [otherWorktreesByBranch] while the tool window is visible. EDT only.
     */
    private var worktreesJob: Job? = null

    /**
     * Makes [worktreesJob] reload right away instead of after [worktreesReloadInterval].
     */
    private val worktreesReloadRequests = Channel<Unit>(Channel.CONFLATED)

    init {
        actionToolbar = createToolbar()
        toolbar = actionToolbar.component

        searchField.textEditor.emptyText.text = MyBundle.message("teamcity.toolwindow.search.placeholder")
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                rebuildTreeModel()
            }
        })

        val contentPanel = JPanel(BorderLayout())
        contentPanel.add(searchField, BorderLayout.NORTH)
        contentPanel.add(JBScrollPane(tree), BorderLayout.CENTER)
        contentPanel.add(fetchStatusLabel, BorderLayout.SOUTH)
        setContent(contentPanel)

        fetchStatusLabel.isVisible = false
        fetchStatusLabel.border = JBUI.Borders.empty(2, 8)
        updateFetchUi()

        tree.isRootVisible = false
        tree.cellRenderer = object : TreeCellRenderer {
            private val branchRenderer = BuildsTreeCellRenderer()
            private val branchCellRenderer = RemoteRunBranchCellRenderer()

            override fun getTreeCellRendererComponent(
                tree: JTree, value: Any, selected: Boolean,
                expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
            ): Component {
                branchRenderer.parent?.remove(branchRenderer)
                val component = branchRenderer.getTreeCellRendererComponent(
                    tree, value, selected, expanded, leaf, row, hasFocus,
                )
                if (value is BuildNode && value.isPinned) {
                    return branchCellRenderer.render(
                        branchComponent = component,
                        hasPullRequest = false,
                        checkoutMarker = null,
                        background = component.background,
                        toolTip = branchRenderer.rowToolTip,
                        pinToolTipText = MyBundle.message("teamcity.window.pin.tooltip"),
                    )
                }

                val branch = value as? BranchNode ?: return component

                return branchCellRenderer.render(
                    branchComponent = component,
                    hasPullRequest = branch.pullRequest != null,
                    checkoutMarker = checkoutMarker(branch.isCurrent, branch.otherWorktrees),
                    background = component.background,
                    toolTip = branchRenderer.rowToolTip,
                    review = branch.reviewBadge,
                    pullRequestTitle = branch.pullRequest?.title,
                    pullRequestTitleForeground =
                        if (selected) component.foreground else SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor,
                    pullRequestTitleMatches = branch.pullRequest?.title?.let { title ->
                        remoteRunMatchingRanges(title, searchField.text)
                    },
                    pinToolTipText =
                        if (branch.isPinned) MyBundle.message("teamcity.window.pin.tooltip") else null,
                    unresolvedThreadCount =
                        (branch.pullRequest as? BranchPullRequest.Open)?.pullRequest?.unresolvedThreadCount ?: 0,
                )
            }
        }
        tree.putClientProperty(AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED, true)
        ToolTipManager.sharedInstance().registerComponent(tree)

        /* Right-clicking a row selects it first, so the popup actions apply to the clicked row, but
           right-clicking inside a multi-selection keeps it. Every node type gets its own menu with
           only the actions that apply to it. */
        val branchPopupMenu = createPopupMenu(
            CheckoutBranchAction(),
            ShowBranchInLogAction(),
            OpenPullRequestInIdeAction(PullRequestView.DETAILS),
            OpenPullRequestInIdeAction(PullRequestView.TIMELINE),
            OpenPullRequestAction(),
            OpenPullRequestInDeltaAction(),
            CreatePullRequestAction(),
            SafeMergeBotCommandAction(
                SafeMergeBotCommand.SAFE_MERGE,
                MyBundle.message("teamcity.toolwindow.bot.safe.merge.text"),
                MyBundle.message("teamcity.toolwindow.bot.safe.merge.description"),
                SafeMergeIcons.SafeMerge,
            ),
            DefaultActionGroup(
                MyBundle.message("teamcity.toolwindow.teamcity.group"),
                listOf(
                    LaunchSelectedBranchAction(),
                    LaunchSafeMergeDryRunAction(),
                    RefreshBuildsAction(),
                )
            ).apply { isPopup = true }
        )
        val runExecutor = DefaultRunExecutor.getRunExecutorInstance()
        val debugExecutor = DefaultDebugExecutor.getDebugExecutorInstance()
        val runAndApplyExecutor = RunAndApplyDiffsExecutor.getInstance()
        val testDataManagerGroup = ActionManager.getInstance().getAction("TestDataManagerGroup")
        val buildPopupMenu = createPopupMenu(
            StopSelectedBuildAction(),
            OpenBuildInTeamCityAction(),
            RemoveRememberedBuildAction(),
            RunFailedTestsAction(runExecutor),
            RunFailedTestsAction(debugExecutor),
            RunFailedTestsAction(runAndApplyExecutor),
            testDataManagerGroup,
        )
        val failedTestClassPopupMenu = createPopupMenu(
            RunFailedTestsOfClassAction(runExecutor),
            RunFailedTestsOfClassAction(debugExecutor),
            RunFailedTestsOfClassAction(runAndApplyExecutor),
            testDataManagerGroup,
            NavigateToFailedTestClassAction(),
        )

        val navigateToTestDataAction =
            object : AnActionWrapper(ActionManager.getInstance().getAction("TestData.Navigate")) {
                override fun update(e: AnActionEvent) {
                    super.update(e)
                    e.presentation.icon = AllIcons.Nodes.Folder
                }
            }
        val failedTestPopupMenu = createPopupMenu(
            RunTestLocallyAction(runExecutor),
            RunTestLocallyAction(debugExecutor),
            RunTestLocallyAction(runAndApplyExecutor),
            testDataManagerGroup,
            navigateToTestDataAction,
            NavigateToFailedTestAction(),
        )

        tree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(component: Component, x: Int, y: Int) {
                val clickedPath = treePathForContextMenuAt(tree, x, y) ?: return
                selectForContextMenu(tree, clickedPath)

                when (clickedPath.lastPathComponent) {
                    is BranchNode -> branchPopupMenu.show(component, x, y)
                    is BuildNode, is MoreFailedTestsNode -> buildPopupMenu.show(component, x, y)
                    is FailedTestClassNode -> failedTestClassPopupMenu.show(component, x, y)
                    is FailedTestNode -> failedTestPopupMenu.show(component, x, y)
                }
            }
        })

        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                return when (val node = tree.selectionPath?.lastPathComponent) {
                    is FailedTestNode -> {
                        navigateToTest(node.test)
                        true
                    }

                    else -> false
                }
            }
        }.installOn(tree)

        val messageBusConnection = project.messageBus.connect(this)

        messageBusConnection.subscribe(
            RememberedTeamCityBuildStore.CHANGED_TOPIC,
            RememberedBuildsListener { scheduleTreeRebuild() },
        )
        messageBusConnection.subscribe(
            TeamCityBuildStatusService.STATUSES_CHANGED_TOPIC,
            BuildStatusesListener {
                tree.repaint()
                scheduleTreeRebuild()
            },
        )
        messageBusConnection.subscribe(
            TeamCityTestLaunchService.LAUNCH_PROGRESS_TOPIC,
            TeamCityLaunchProgressListener { scheduleTreeRebuild() },
        )
        messageBusConnection.subscribe(
            GitHubPullRequestService.PULL_REQUESTS_CHANGED_TOPIC,
            PullRequestsListener { scheduleTreeRebuild() },
        )
        messageBusConnection.subscribe(
            TeamCityBuildStatusService.FETCH_STATE_TOPIC,
            TeamCityFetchListener { scheduleFetchUiUpdate() },
        )
        messageBusConnection.subscribe(
            GitRepository.GIT_REPO_CHANGE,
            GitRepositoryChangeListener {
                worktreesReloadRequests.trySend(Unit)
                scheduleTreeRebuild()
            },
        )
        messageBusConnection.subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun stateChanged(toolWindowManager: ToolWindowManager) {
                    updatePollingActivity()
                }
            },
        )

        /* The tool window may already be visible before the first event fires. */
        ApplicationManager.getApplication().invokeLater({ updatePollingActivity() }, project.disposed)

        rebuildTreeModel()
    }

    override fun uiDataSnapshot(sink: DataSink) {
        super.uiDataSnapshot(sink)

        val failedTests = failedTestsForContextMenu()
        if (failedTests.isNotEmpty()) {
            sink[TestDataFilesLookup.DATA_KEY] = TestDataFilesLookup { findFailedTestDataFiles(project, failedTests) }
        }

        val node = selectedFailedTest() ?: return
        val test = node.test

        sink.lazy(Location.DATA_KEY) {
            val target = findFailedTestTarget(project, test) ?: return@lazy null
            PsiLocation(target)
        }
    }

    override fun dispose() {
        navigationScope.cancel()
        elapsedTimeTimer.stop()
        project.getServiceIfCreated(TeamCityBuildStatusService::class.java)?.setPollingActive(false)
    }

    /**
     * Builds are polled only while the tool window is visible; showing it refreshes right away. The
     * pull requests are requested first, since they decide which branches the builds are fetched for.
     */
    private fun updatePollingActivity() {
        if (project.isDisposed) return

        val isVisible = toolWindow.isVisible
        if (isVisible) requestPullRequestRefresh()
        TeamCityBuildStatusService.getInstance(project).setPollingActive(isVisible)
        if (isVisible) elapsedTimeTimer.start() else elapsedTimeTimer.stop()
        updateWorktreesJob(isVisible)
    }

    /**
     * Switching the branch of another worktree changes nothing this project's Git integration
     * watches, so the worktrees are also reloaded regularly.
     */
    private fun updateWorktreesJob(isVisible: Boolean) {
        if (!isVisible) {
            worktreesJob?.cancel()
            worktreesJob = null
            return
        }
        if (worktreesJob?.isActive == true) return

        worktreesJob = navigationScope.launch(Dispatchers.IO) {
            while (true) {
                val worktreesByBranch = project.kotlinMonorepoRepository()
                    ?.let { repository -> Git.worktreesByBranch(repository) }
                    .orEmpty()
                withContext(Dispatchers.EDT) {
                    otherWorktreesByBranch = withoutCurrentWorktree(worktreesByBranch)
                    rebuildTreeModel()
                }

                withTimeoutOrNull(worktreesReloadInterval) { worktreesReloadRequests.receive() }
            }
        }
    }

    /**
     * Resolves the open or merged pull request of every listed branch through the GitHub plugin.
     */
    private fun requestPullRequestRefresh() {
        val branchNames = shownContent?.localBranchNames.orEmpty().map(::remoteBranchName)
        GitHubPullRequestService.getInstance(project).requestRefresh(branchNames)
    }

    /**
     * The name GitHub and TeamCity know the branch by that the tree lists as [listedName].
     */
    private fun remoteBranchName(listedName: String): String =
        shownContent?.remoteBranchNames?.remoteName(listedName) ?: listedName

    private fun createToolbar(): ActionToolbar {
        val actionGroup = DefaultActionGroup(
            LaunchTestRunAction(),
            RefreshStatusesAction(),
            ExpandAllBranchesAction(),
            CollapseAllBranchesAction(),
            RemoveFinishedBranchesAction(),
        )

        val actionToolbar = ActionManager.getInstance().createActionToolbar("RemoteRunToolbar", actionGroup, true)
        actionToolbar.targetComponent = this
        return actionToolbar
    }

    private inner class ExpandAllBranchesAction : AnAction(
        MyBundle.message("teamcity.toolwindow.expand.all.text"),
        MyBundle.message("teamcity.toolwindow.expand.all.description"),
        AllIcons.Actions.Expandall,
    ), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            branchExpansionState.expandBranches(branchTreePaths())
        }
    }

    private inner class CollapseAllBranchesAction : AnAction(
        MyBundle.message("teamcity.toolwindow.collapse.all.text"),
        MyBundle.message("teamcity.toolwindow.collapse.all.description"),
        AllIcons.Actions.Collapseall,
    ), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            branchExpansionState.collapseBranches(branchTreePaths())
        }
    }

    /* Toolbar action: removes the local branches whose pull request is merged or closed, after a review. */
    private inner class RemoveFinishedBranchesAction : AnAction(
        MyBundle.message("teamcity.toolwindow.remove.branches.text"),
        MyBundle.message("teamcity.toolwindow.remove.branches.description"),
        AllIcons.Actions.GC,
    ), DumbAware {
        private var job: Job? = null

        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = job?.isActive != true
        }

        override fun actionPerformed(e: AnActionEvent) {
            val repository = project.kotlinMonorepoRepository() ?: return
            val modalityState = ModalityState.current()

            job = navigationScope.launch(modalityState.asContextElement()) {
                removeFinishedPullRequestBranches(project, repository)
            }
        }
    }

    private fun scheduleFetchUiUpdate() {
        ApplicationManager.getApplication().invokeLater({ updateFetchUi() }, project.disposed)
    }

    private fun updateFetchUi() {
        val state = TeamCityBuildStatusService.getInstance(project).fetchState

        updateFetchStatusLabel(state)
        actionToolbar.updateActionsAsync()
    }

    /**
     * The fetch indicator under the tree: a spinner while fetching, an explanation when TeamCity
     * was unreachable or nothing was found, and nothing otherwise.
     */
    private fun updateFetchStatusLabel(state: TeamCityFetchState) {
        fetchStatusLabel.icon = state.icon
        fetchStatusLabel.text = state.text
        fetchStatusLabel.foreground =
            if (state == TeamCityFetchState.FAILED) SimpleTextAttributes.ERROR_ATTRIBUTES.fgColor
            else UIUtil.getContextHelpForeground()
        fetchStatusLabel.isVisible = state.text != null
    }

    private fun createPopupMenu(vararg actions: AnAction): JPopupMenu {
        val actionGroup = DefaultActionGroup(*actions)

        return ActionManager.getInstance().createActionPopupMenu("RemoteRunPopup", actionGroup).component
    }

    private fun scheduleTreeRebuild() {
        ApplicationManager.getApplication().invokeLater({ rebuildTreeModel() }, project.disposed)
    }

    /**
     * Rebuilds the tree when its content changed (git repository changes fire often).
     * Selection, collapsed groups and expanded branches survive the rebuild.
     */
    private fun rebuildTreeModel() {
        val repository = project.kotlinMonorepoRepository()
        val statusService = TeamCityBuildStatusService.getInstance(project)
        val pullRequestService = GitHubPullRequestService.getInstance(project)
        val localBranchNames = repository?.branches?.localBranches?.map { branch -> branch.name }.orEmpty()
        val currentBranchName = repository?.currentBranch?.name

        /* The services know the branches by their remote names; everything below uses the listed ones. */
        val remoteBranchNames = RemoteBranchNames(
            if (repository == null) emptyMap()
            else localBranchNames.associateWith { branchName -> Git.remoteBranchName(repository, branchName) },
        )
        val rememberedBuilds =
            remoteBranchNames.withListedNames(RememberedTeamCityBuildStore.getInstance(project).builds())
        val fetchedBuilds = remoteBranchNames.withListedNames(statusService.fetchedBranchBuilds())
        val pullRequestsByBranch = remoteBranchNames.byListedName(pullRequestService.pullRequests())
        val remotePullRequestBranchNames = remotePullRequestBranchNames(
            ownPullRequestBranchNames = pullRequestService.ownPullRequestBranches()
                .filterNotTo(mutableSetOf(), remoteBranchNames::hasLocalBranch),
            localBranchNames = localBranchNames,
            pullRequestsByBranch = pullRequestsByBranch,
        )
        val builds = buildsOfListedBranches(
            builds = mergeRememberedAndFetchedBuilds(remembered = rememberedBuilds, fetched = fetchedBuilds),
            currentBranchName = currentBranchName,
            localBranchNames = localBranchNames,
            remotePullRequestBranchNames = remotePullRequestBranchNames,
            isUnfinished = { build -> isBuildUnfinished(build, statusService.status(build.buildId)) },
        )
        val content = TreeContent(
            currentBranchName = currentBranchName,
            localBranchNames = localBranchNames,
            remoteBranchNames = remoteBranchNames,
            launchProgress = TeamCityTestLaunchService.getInstance(project).launchProgress,
            builds = builds,
            pinnedBuildIds = pinnedBuildIds(
                remembered = rememberedBuilds,
                fetched = fetchedBuilds,
                requestedBranchNames =
                    statusService.requestedBranchNames().flatMapTo(mutableSetOf(), remoteBranchNames::listedNames),
                currentBranchName = currentBranchName,
                pullRequestsByBranch = pullRequestsByBranch,
            ),
            failedTests = builds.mapNotNull { build ->
                statusService.failedTests(build.buildId)?.let { failedTests -> build.buildId to failedTests }
            }.toMap(),
            pullRequestsByBranch = pullRequestsByBranch,
            remotePullRequestBranchNames = remotePullRequestBranchNames,
            otherWorktreesByBranch = otherWorktreesByBranch,
            filterText = searchField.text,
        )
        if (content == shownContent) return
        val filterChanged = content.filterText != shownContent?.filterText
        shownContent = content

        val selectedBuildId = selectedBuild()?.buildId
        val selectedBranchName = selectedBranchName()
        val selectedGroup = (tree.selectionPath?.lastPathComponent as? BranchGroupNode)?.group
        val selectedFailedTests = selectedFailedTestNodes().map { node -> node.build.buildId to node.test }
        val selectedFailedTestClasses =
            selectedFailedTestClassNodes().map { node -> node.build.buildId to node.classFqName }
        val expandedBuildIds = branchNodes().flatMap { branchNode ->
            branchNode.children().toList().filterIsInstance<BuildNode>()
                .filter { buildNode -> tree.isExpanded(TreePath(buildNode.path)) }
                .map { buildNode -> buildNode.build.buildId }
        }.toSet()
        val expandedFailedTestClasses = branchNodes().flatMap { branchNode ->
            branchNode.children().toList().filterIsInstance<BuildNode>().flatMap { buildNode ->
                buildNode.children().toList().filterIsInstance<FailedTestClassNode>()
                    .filter { classNode -> tree.isExpanded(TreePath(classNode.path)) }
                    .map { classNode -> buildNode.build.buildId to classNode.classFqName }
            }
        }.toSet()

        /* While filtering, every group is open, so that no match is hidden. */
        branchExpansionState.restoreAfterRebuild(showAllGroups = content.filterText.isNotBlank()) {
            treeModel.setRoot(createRootNode(content))
            val root = treeModel.root as DefaultMutableTreeNode
            tree.expandPath(TreePath(root.path))

            branchNodes().map { branchNode ->
                val nestedPaths = branchNode.children().toList().filterIsInstance<BuildNode>().flatMap { buildNode ->
                    val expandedClassPaths = buildNode.children().toList().filterIsInstance<FailedTestClassNode>()
                        .filter { classNode -> (buildNode.build.buildId to classNode.classFqName) in expandedFailedTestClasses }
                        .map { classNode -> TreePath(classNode.path) }
                    val expandedBuildPath = TreePath(buildNode.path)
                        .takeIf { buildNode.build.buildId in expandedBuildIds }

                    expandedClassPaths + listOfNotNull(expandedBuildPath)
                }

                RemoteRunBranchTreePaths(
                    branchName = branchNode.branchName,
                    branchPath = TreePath(branchNode.path),
                    nestedPaths = nestedPaths,
                )
            }
        }

        if (filterChanged) {
            val bestBranchName = bestMatchingRemoteRunBranchName(
                branchNodes().map { node -> node.branchName },
                content.filterText,
                content.pullRequestTitlesByBranch,
                content.remoteBranchNames.differingRemoteNames,
            )
            val bestBranchNode = branchNodes().firstOrNull { node -> node.branchName == bestBranchName }
            if (bestBranchNode != null) {
                tree.selectionPath = TreePath(bestBranchNode.path)
                return
            }
        }

        restoreSelection(
            selectedBuildId,
            selectedBranchName,
            selectedGroup,
            selectedFailedTests,
            selectedFailedTestClasses,
        )
    }

    private fun branchGroupNodes(): List<BranchGroupNode> {
        val root = treeModel.root as DefaultMutableTreeNode
        return root.children().toList().filterIsInstance<BranchGroupNode>()
    }

    private fun branchNodes(): List<BranchNode> =
        branchGroupNodes().flatMap { groupNode -> groupNode.children().toList().filterIsInstance<BranchNode>() }

    private fun branchTreePaths(): List<RemoteRunBranchTreePaths> =
        branchNodes().map { branchNode ->
            RemoteRunBranchTreePaths(
                branchName = branchNode.branchName,
                branchPath = TreePath(branchNode.path),
            )
        }

    /**
     * Restores the selection after a rebuild: every selected failed test and failed test class that
     * still exists — falling back to the selected build row, then the selected branch — or the
     * selected group.
     */
    private fun restoreSelection(
        selectedBuildId: String?,
        selectedBranchName: String?,
        selectedGroup: RemoteRunBranchGroup?,
        selectedFailedTests: List<Pair<String, FailedTest>>,
        selectedFailedTestClasses: List<Pair<String, String>>,
    ) {
        if (selectedGroup != null) {
            val groupNode = branchGroupNodes().firstOrNull { node -> node.group == selectedGroup } ?: return
            tree.selectionPath = TreePath(groupNode.path)
            return
        }

        val restoredTestNodes = selectedFailedTests.mapNotNull { (buildId, test) -> failedTestNode(buildId, test) }
        val restoredClassNodes =
            selectedFailedTestClasses.mapNotNull { (buildId, classFqName) -> failedTestClassNode(buildId, classFqName) }
        val restoredNodes = (restoredTestNodes + restoredClassNodes).distinct()
        if (restoredNodes.isNotEmpty()) {
            tree.selectionPaths = restoredNodes.map { node -> TreePath(node.path) }.toTypedArray()
            return
        }

        val branchNode = branchNodes().firstOrNull { node -> node.branchName == selectedBranchName } ?: return
        val buildNode = branchNode.children().toList()
            .filterIsInstance<BuildNode>()
            .firstOrNull { node -> node.build.buildId == selectedBuildId }
        tree.selectionPath = TreePath((buildNode ?: branchNode).path)
    }

    private fun failedTestNode(buildId: String, test: FailedTest): FailedTestNode? =
        buildNode(buildId)?.let { build -> failedTestNodes(build).firstOrNull { node -> node.test == test } }

    private fun failedTestClassNode(buildId: String, classFqName: String): FailedTestClassNode? =
        buildNode(buildId)?.children()?.toList()?.filterIsInstance<FailedTestClassNode>()
            ?.firstOrNull { node -> node.classFqName == classFqName }

    private fun buildNode(buildId: String): BuildNode? =
        branchNodes().flatMap { branchNode -> branchNode.children().toList().filterIsInstance<BuildNode>() }
            .firstOrNull { node -> node.build.buildId == buildId }

    private fun failedTestNodes(buildNode: BuildNode): List<FailedTestNode> =
        buildNode.children().toList().flatMap { node ->
            when (node) {
                is FailedTestClassNode -> node.children().toList().filterIsInstance<FailedTestNode>()
                is FailedTestNode -> listOf(node)
                else -> emptyList()
            }
        }

    private fun createRootNode(content: TreeContent): DefaultMutableTreeNode {
        val currentBranchName = content.currentBranchName
        val launchProgress = content.launchProgress
        val buildsByBranch = content.builds.groupBy { rememberedBuild -> rememberedBuild.branchName }
        val orderedBranchNames = orderRemoteRunBranchNames(
            currentBranchName = currentBranchName,
            localBranchNames = content.localBranchNames,
            builds = content.builds,
            pendingLaunchBranchName = launchProgress?.branchName,
            remotePullRequestBranchNames = content.remotePullRequestBranchNames,
            pullRequestsByBranch = content.pullRequestsByBranch,
        ).let { branchNames ->
            filterRemoteRunBranchNames(
                branchNames,
                content.filterText,
                content.pullRequestTitlesByBranch,
                content.remoteBranchNames.differingRemoteNames,
            )
        }

        val root = DefaultMutableTreeNode("Remote Run")
        val groupNodes = mutableMapOf<RemoteRunBranchGroup, BranchGroupNode>()
        /* A new branch without commits is checked out, but not among the local branches yet. */
        val existingBranchNames = content.localBranchNames.toSet() + listOfNotNull(currentBranchName)
        val differingRemoteNames = content.remoteBranchNames.differingRemoteNames
        for (branchName in orderedBranchNames) {
            val branchPullRequest = content.pullRequestsByBranch[branchName]
            val branchBuilds = buildsByBranch[branchName].orEmpty()
            val branchNode = BranchNode(
                branchName,
                differingRemoteName = differingRemoteNames[branchName],
                isCurrent = branchName == currentBranchName,
                isRemoteOnly = branchName !in existingBranchNames,
                pullRequest = branchPullRequest,
                reviewBadge = branchPullRequest?.let(::pullRequestReviewBadge),
                otherWorktrees = content.otherWorktreesByBranch[branchName].orEmpty(),
                isPinned = branchBuilds.any { build -> build.buildId in content.pinnedBuildIds },
            )
            if (launchProgress != null && launchProgress.branchName == branchName) {
                branchNode.add(PendingLaunchNode(launchProgress))
            }

            branchBuilds
                .sortedByDescending { rememberedBuild -> rememberedBuild.launchTimestamp }
                .forEach { rememberedBuild ->
                    val failedTests = content.failedTests[rememberedBuild.buildId]
                    val buildNode = BuildNode(
                        rememberedBuild,
                        failedTests,
                        isPinned = rememberedBuild.buildId in content.pinnedBuildIds,
                    )
                    groupFailedTestsByClass(failedTests?.tests.orEmpty()).forEach { testGroup ->
                        if (testGroup.classFqName == null) {
                            testGroup.tests.forEach { failedTest ->
                                buildNode.add(
                                    FailedTestNode(
                                        rememberedBuild,
                                        failedTest
                                    )
                                )
                            }
                        } else {
                            val classNode =
                                FailedTestClassNode(rememberedBuild, testGroup.classFqName, testGroup.tests.size)
                            testGroup.tests.forEach { failedTest ->
                                classNode.add(
                                    FailedTestNode(
                                        rememberedBuild,
                                        failedTest
                                    )
                                )
                            }
                            buildNode.add(classNode)
                        }
                    }
                    failedTests?.remainingCount
                        ?.takeIf { remainingCount -> remainingCount > 0 }
                        ?.let { remainingCount -> buildNode.add(MoreFailedTestsNode(rememberedBuild, remainingCount)) }
                    branchNode.add(buildNode)
                }
            /* The branches are ordered by group, so the groups are added in order, too. */
            val group = remoteRunBranchGroup(branchPullRequest)
            groupNodes.getOrPut(group) { BranchGroupNode(group).also(root::add) }.add(branchNode)
        }

        return root
    }

    private fun selectedBranchName(): String? {
        return when (val node = tree.selectionPath?.lastPathComponent) {
            is BranchNode -> node.branchName
            is BuildNode -> node.build.branchName
            is FailedTestClassNode -> node.build.branchName
            is FailedTestNode -> node.build.branchName
            is MoreFailedTestsNode -> node.build.branchName
            else -> null
        }
    }

    private fun selectedBranchNode(): BranchNode? = tree.selectionPath?.lastPathComponent as? BranchNode

    private fun selectedBuild(): RememberedTeamCityBuild? = when (val node = tree.selectionPath?.lastPathComponent) {
        is BuildNode -> node.build
        is FailedTestClassNode -> node.build
        is FailedTestNode -> node.build
        is MoreFailedTestsNode -> node.build
        else -> null
    }

    /* Fetched builds are not remembered, so there is nothing to remove for them. */
    private fun isRememberedBuild(build: RememberedTeamCityBuild): Boolean =
        RememberedTeamCityBuildStore.getInstance(project).builds().any { rememberedBuild ->
            rememberedBuild.buildId == build.buildId
        }

    private fun selectedFailedTest(): FailedTestNode? =
        tree.selectionPath?.lastPathComponent as? FailedTestNode

    private fun selectedFailedTestClass(): FailedTestClassNode? =
        tree.selectionPath?.lastPathComponent as? FailedTestClassNode

    private fun selectedFailedTestNodes(): List<FailedTestNode> =
        tree.selectionPaths.orEmpty().mapNotNull { path -> path.lastPathComponent as? FailedTestNode }

    private fun selectedFailedTestClassNodes(): List<FailedTestClassNode> =
        tree.selectionPaths.orEmpty().mapNotNull { path -> path.lastPathComponent as? FailedTestClassNode }

    /* Toolbar action: always launches the aggregate run for the checked out branch. */
    @Suppress("DialogTitleCapitalization")
    private inner class LaunchTestRunAction : AnAction(
        MyBundle.message("teamcity.toolwindow.launch.text"),
        MyBundle.message("teamcity.toolwindow.launch.description"),
        AllIcons.Actions.Execute,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val isLaunchInFlight = TeamCityTestLaunchService.getInstance(project).isLaunchInFlight
            val targetBranchName = project.currentBranchName()

            e.presentation.isEnabled = !isLaunchInFlight && targetBranchName != null
            e.presentation.text = if (targetBranchName == null) {
                MyBundle.message("teamcity.toolwindow.launch.text")
            } else {
                MyBundle.message("teamcity.toolwindow.launch.branch.text", targetBranchName)
            }
            e.presentation.description = if (isLaunchInFlight) {
                MyBundle.message("teamcity.toolwindow.launch.in.progress")
            } else {
                MyBundle.message("teamcity.toolwindow.launch.description")
            }
        }

        override fun actionPerformed(e: AnActionEvent) {
            val branchName = project.currentBranchName() ?: return
            TeamCityTestLaunchService.getInstance(project).launchAggregateBuild(branchName)
        }
    }

    /* Context menu action: launches the aggregate run for the right-clicked branch. */
    @Suppress("DialogTitleCapitalization")
    private inner class LaunchSelectedBranchAction : AnAction(
        MyBundle.message("teamcity.toolwindow.launch.text"),
        MyBundle.message("teamcity.toolwindow.launch.selected.description"),
        AllIcons.Actions.Execute,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val isLaunchInFlight = TeamCityTestLaunchService.getInstance(project).isLaunchInFlight
            val targetBranchName = selectedBranchName()

            e.presentation.isEnabled = !isLaunchInFlight && targetBranchName != null
            e.presentation.setText(aggregateBranchActionText(targetBranchName), false)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val branchName = selectedBranchName() ?: return
            TeamCityTestLaunchService.getInstance(project).launchAggregateBuild(branchName)
        }
    }

    /* Context menu action: rebases the selected branch against master and runs the safe-merge gate without merging. */
    private inner class LaunchSafeMergeDryRunAction : AnAction(
        MyBundle.message("teamcity.toolwindow.safe.merge.dry.run.text"),
        MyBundle.message("teamcity.toolwindow.safe.merge.dry.run.description"),
        AllIcons.Actions.Execute,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            val isLaunchInFlight = TeamCityTestLaunchService.getInstance(project).isLaunchInFlight
            val targetBranchName = selectedBranchName()

            e.presentation.isEnabled = !isLaunchInFlight && targetBranchName != null
            e.presentation.setText(safeMergeDryRunBranchActionText(targetBranchName), false)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val branchName = selectedBranchName() ?: return
            TeamCityTestLaunchService.getInstance(project).launchSafeMergeDryRun(branchName)
        }
    }

    /* Context menu action: checks out the right-clicked branch in the current repository. */
    private inner class CheckoutBranchAction : AnAction(
        MyBundle.message("teamcity.toolwindow.checkout.branch.text"),
        MyBundle.message("teamcity.toolwindow.checkout.branch.description"),
        AllIcons.Actions.CheckOut,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* The branch that is already checked out offers nothing to check out. */
        override fun update(e: AnActionEvent) {
            val branchName = selectedBranchName()
            e.presentation.isVisible = branchName != null && branchName != project.currentBranchName()
        }

        override fun actionPerformed(e: AnActionEvent) {
            val repository = project.kotlinMonorepoRepository() ?: return
            val branchName = selectedBranchName() ?: return

            if (repository.branches.findLocalBranch(branchName) == null) {
                val modalityState = ModalityState.current()
                navigationScope.launch(modalityState.asContextElement()) {
                    context(project) { Git.checkoutRemoteBranch(repository, branchName) }
                }
                return
            }

            /* GitBrancher runs the Git plugin's own checkout flow: it proposes the smart
               checkout when local changes conflict and reports errors itself. */
            GitBrancher.getInstance(project).checkout(branchName, false, listOf(repository), null)
        }
    }

    /* Context menu action: shows the commits of the right-clicked branch in the main tab of the Git log. */
    private inner class ShowBranchInLogAction : AnAction(
        MyBundle.message("teamcity.toolwindow.show.branch.in.log.text"),
        MyBundle.message("teamcity.toolwindow.show.branch.in.log.description"),
        AllIcons.Vcs.History,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun actionPerformed(e: AnActionEvent) {
            val repository = project.kotlinMonorepoRepository() ?: return
            val branchName = selectedBranchName() ?: return
            val modalityState = ModalityState.current()

            navigationScope.launch(modalityState.asContextElement()) {
                context(project) { Git.showBranchInLog(repository, branchName) }
            }
        }
    }

    /* Context menu action: fetches the aggregate builds of the right-clicked branch on demand. */
    private inner class RefreshBuildsAction : AnAction(
        MyBundle.message("teamcity.toolwindow.refresh.branch.text"),
        MyBundle.message("teamcity.toolwindow.refresh.branch.description"),
        AllIcons.Actions.Refresh,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* Disabled while a fetch is in flight: the service has no re-entrancy guard. */
        override fun update(e: AnActionEvent) {
            val statusService = TeamCityBuildStatusService.getInstance(project)

            e.presentation.isEnabled = statusService.fetchState != TeamCityFetchState.IN_PROGRESS
        }

        override fun actionPerformed(e: AnActionEvent) {
            val branchName = selectedBranchName() ?: return
            TeamCityBuildStatusService.getInstance(project).requestBranchRefresh(remoteBranchName(branchName))
            requestPullRequestRefresh()
        }
    }

    private inner class StopSelectedBuildAction : AnAction(
        MyBundle.message("teamcity.toolwindow.stop.text"),
        MyBundle.message("teamcity.toolwindow.stop.description"),
        AllIcons.Actions.Suspend,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* Only unfinished builds can be stopped, so finished ones do not offer the action at all. */
        override fun update(e: AnActionEvent) {
            val build = selectedBuild()
            val status = build?.let { rememberedBuild ->
                TeamCityBuildStatusService.getInstance(project).status(rememberedBuild.buildId)
            }
            e.presentation.isVisible = build != null && isBuildUnfinished(build, status)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val build = selectedBuild() ?: return
            val confirmed = MessageDialogBuilder.yesNo(
                MyBundle.message("teamcity.toolwindow.stop.confirm.title"),
                MyBundle.message("teamcity.toolwindow.stop.confirm.message", build.buildId, build.branchName),
            ).ask(project)
            if (!confirmed) return

            TeamCityTestLaunchService.getInstance(project).stopBuilds(listOf(build))
        }
    }

    private inner class RefreshStatusesAction : AnAction(
        MyBundle.message("teamcity.toolwindow.refresh.text"),
        MyBundle.message("teamcity.toolwindow.refresh.description"),
        AllIcons.Actions.Refresh,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* While a fetch round is running, the button ignores clicks and its glyph becomes the spinner. The
           spinner is set as the disabled icon because a disabled action button rasterizes its normal icon
           once into a static image, which would not animate. */
        override fun update(e: AnActionEvent) {
            val isFetching =
                TeamCityBuildStatusService.getInstance(project).fetchState == TeamCityFetchState.IN_PROGRESS

            e.presentation.isEnabled = !isFetching
            e.presentation.disabledIcon = if (isFetching) AnimatedIcon.Default.INSTANCE else null
        }

        override fun actionPerformed(e: AnActionEvent) {
            /* The pull requests decide which branches the builds are fetched for, so they come first. */
            requestPullRequestRefresh()
            TeamCityBuildStatusService.getInstance(project).requestRefresh()
            worktreesReloadRequests.trySend(Unit)
        }
    }

    private inner class NavigateToFailedTestAction : AnAction(
        MyBundle.message("teamcity.toolwindow.navigate.to.test"),
        null,
        AllIcons.Nodes.Method,
    ) {
        override fun actionPerformed(e: AnActionEvent) {
            val failedTestNode = selectedFailedTest() ?: return
            navigateToTest(failedTestNode.test)
        }
    }

    private inner class RunTestLocallyAction(private val executor: Executor) : AnAction(
        MyBundle.message("teamcity.toolwindow.run.test.locally", executor.actionName),
        executor.description,
        executor.icon,
    ) {
        override fun actionPerformed(e: AnActionEvent) {
            failedTestsInSelection(tree).runLocally(executor)
        }
    }

    private inner class NavigateToFailedTestClassAction : AnAction(
        MyBundle.message("teamcity.toolwindow.navigate.to.class"),
        null,
        AllIcons.Nodes.Class,
    ) {
        override fun actionPerformed(e: AnActionEvent) {
            val failedTestClassNode = selectedFailedTestClass() ?: return
            navigateToClass(failedTestClassNode.classFqName)
        }
    }

    private inner class RunFailedTestsOfClassAction(private val executor: Executor) : AnAction(
        MyBundle.message("teamcity.toolwindow.run.tests.of.class.locally", executor.actionName),
        null,
        executor.icon,
    ) {
        override fun actionPerformed(e: AnActionEvent) {
            failedTestsInSelection(tree).runLocally(executor)
        }
    }

    private inner class OpenBuildInTeamCityAction : AnAction(
        MyBundle.message("teamcity.toolwindow.open.text"),
        MyBundle.message("teamcity.toolwindow.open.description"),
        AllIcons.General.Export,
    ), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            val build = selectedBuild() ?: return
            BrowserUtil.browse(build.webUrl)
        }
    }

    /* Context menu action: opens the open or merged pull request of the right-clicked branch in the browser. */
    private inner class OpenPullRequestAction : AnAction(
        MyBundle.message("teamcity.toolwindow.open.pull.request.text"),
        MyBundle.message("teamcity.toolwindow.open.pull.request.description"),
        OpenInBrowserIcon(AllIcons.Vcs.Vendors.Github),
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* Only branches with a pull request offer the action at all. */
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = selectedBranchNode()?.pullRequest != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val pullRequestUrl = selectedBranchNode()?.pullRequest?.url ?: return
            BrowserUtil.browse(pullRequestUrl)
        }
    }

    /* Context menu action: opens the open or merged pull request of the right-clicked branch in Delta. */
    private inner class OpenPullRequestInDeltaAction : AnAction(
        MyBundle.message("teamcity.toolwindow.open.pull.request.in.delta.text"),
        MyBundle.message("teamcity.toolwindow.open.pull.request.in.delta.description"),
        OpenInBrowserIcon(DeltaIcons.Delta),
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* Only branches with a pull request offer the action at all. */
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = selectedBranchNode()?.pullRequest != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val pullRequestNumber = selectedBranchNode()?.pullRequest?.number ?: return
            BrowserUtil.browse(kotlinPullRequestDeltaUrl(pullRequestNumber))
        }
    }

    /* Context menu actions: open a view of the open or merged pull request of the right-clicked
       branch through the GitHub plugin's "Pull requests" tool window. */
    private inner class OpenPullRequestInIdeAction(private val view: PullRequestView) : AnAction(
        view.actionText,
        view.actionDescription,
        AllIcons.Vcs.Vendors.Github,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* Only branches with a pull request and a configured GitHub integration offer the action. */
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = selectedBranchNode()?.pullRequest != null && canOpenKotlinPullRequestInToolWindow(project)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val pullRequest = selectedBranchNode()?.pullRequest ?: return
            val modalityState = ModalityState.current()

            /* The tool window opens the pull request in its own coroutine, so the click only waits
               for resolving it. */
            navigationScope.launch(modalityState.asContextElement()) {
                when (val result = openKotlinPullRequestInToolWindow(project, pullRequest, view)) {
                    OpenPullRequestInToolWindowResult.Opened -> {}

                    is OpenPullRequestInToolWindowResult.Failed -> project.toast(
                        MyBundle.message(
                            "teamcity.toolwindow.open.pull.request.in.ide.failed",
                            pullRequest.number,
                            StringUtil.escapeXmlEntities(result.message),
                        ),
                        MessageType.ERROR,
                    )
                }
            }
        }
    }

    /* Context menu action: opens the GitHub compare page that creates a pull request for the
       right-clicked branch. */
    private inner class CreatePullRequestAction : AnAction(
        MyBundle.message("teamcity.toolwindow.create.pull.request.text"),
        MyBundle.message("teamcity.toolwindow.create.pull.request.description"),
        AllIcons.Vcs.Vendors.Github,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        /* Only branches without an open or merged pull request offer the action; a merged pull
           request leaves nothing to compare against master. */
        override fun update(e: AnActionEvent) {
            val branchNode = selectedBranchNode()
            e.presentation.isVisible = branchNode != null && branchNode.pullRequest == null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val branchName = selectedBranchName() ?: return
            BrowserUtil.browse(kotlinPullRequestCompareUrl(remoteBranchName(branchName)))
        }
    }

    /*
     * Context menu actions: comment a kotlin-safemerge bot command on the open pull request of the
     * right-clicked branch. Both are hidden without an open pull request, and a safe merge also until
     * every code owners rule is approved.
     */
    private inner class SafeMergeBotCommandAction(
        private val command: SafeMergeBotCommand,
        text: String,
        description: String,
        icon: Icon,
    ) : AnAction(text, description, icon), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        /* Disabled while the same command is on its way to the pull request. */
        override fun update(e: AnActionEvent) {
            val pullRequest = selectedBranchNode()?.pullRequest
            val openPullRequest = (pullRequest as? BranchPullRequest.Open)?.pullRequest

            e.presentation.isVisible = isSafeMergeBotCommandAvailable(command, pullRequest)
            e.presentation.isEnabled = openPullRequest != null &&
                !SafeMergeBotCommandService.getInstance(project).isPosting(openPullRequest, command)
        }

        override fun actionPerformed(e: AnActionEvent) {
            val pullRequest = selectedBranchNode()?.pullRequest
            if (!isSafeMergeBotCommandAvailable(command, pullRequest)) return
            val openPullRequest = (pullRequest as? BranchPullRequest.Open)?.pullRequest ?: return

            SafeMergeBotCommandService.getInstance(project).post(openPullRequest, command)
        }
    }

    private inner class RunFailedTestsAction(private val executor: Executor) : AnAction(
        MyBundle.message("teamcity.toolwindow.run.failed.text", executor.actionName),
        MyBundle.message("teamcity.toolwindow.run.failed.description"),
        executor.icon,
    ) {
        override fun actionPerformed(e: AnActionEvent) {
            failedTestsOfSelectedBuilds().runLocally(executor)
        }
    }

    /**
     * The failed tests the context menu of the selection applies to: those of the selected builds in the menu of a
     * build, and the selected tests and classes in the menus of these.
     */
    private fun failedTestsForContextMenu(): List<FailedTest> = when (tree.selectionPath?.lastPathComponent) {
        is BuildNode, is MoreFailedTestsNode -> failedTestsOfSelectedBuilds()
        is FailedTestClassNode, is FailedTestNode -> failedTestsInSelection(tree)
        else -> emptyList()
    }

    private fun failedTestsOfSelectedBuilds(): List<FailedTest> {
        val service = project.getServiceIfCreated(TeamCityBuildStatusService::class.java) ?: return emptyList()
        return selectedBuildsInSelection(tree)
            .flatMap { build -> service.failedTests(build.buildId)?.tests.orEmpty() }
    }

    /**
     * NB: [MAX_FAILED_TESTS] limits the number of tests it's possible to rerun locally.
     */
    private fun List<FailedTest>.runLocally(executor: Executor) {
        if (isEmpty()) return

        val fqTests = mapNotNullTo(mutableSetOf(), ::failedTestFqName)
        val workingDirectory = project.basePath
            ?: return project.toast("Failed to get the project working directory", MessageType.ERROR)
        findAndLaunchTestsByFqReferences(
            fqTests, workingDirectory, executor, project
        )
    }

    private inner class RemoveRememberedBuildAction : AnAction(
        MyBundle.message("teamcity.toolwindow.remove.text"),
        MyBundle.message("teamcity.toolwindow.remove.description"),
        null,
    ), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = selectedBuild()?.let(::isRememberedBuild) == true
        }

        override fun actionPerformed(e: AnActionEvent) {
            val build = selectedBuild() ?: return
            RememberedTeamCityBuildStore.getInstance(project).remove(build.buildId)
        }
    }

    private fun navigateToTest(test: FailedTest) {
        navigateToTarget { findFailedTestTarget(project, test) }
    }

    private fun navigateToClass(classFqName: String) {
        navigateToTarget { findFailedTestClass(project, classFqName) }
    }

    private fun navigateToTarget(findTarget: () -> NavigatablePsiElement?) {
        val modalityState = ModalityState.current()
        navigationScope.launch(modalityState.asContextElement()) {
            val targetPointer = smartReadAction(project) {
                findTarget()?.let { target ->
                    SmartPointerManager.getInstance(project).createSmartPsiElementPointer(target)
                }
            }

            withContext(Dispatchers.EDT) {
                val target = targetPointer?.element
                target?.navigate(true)
            }
        }
    }

    private inner class BuildsTreeCellRenderer : ColoredTreeCellRenderer() {
        /**
         * The tooltip of the row rendered last. Rows that are wrapped to show badges take it from here
         * rather than from [getToolTipText], which no longer tells markup from text.
         */
        var rowToolTip: HtmlChunk? = null
            private set(value) {
                field = value
                setToolTipText(value)
            }

        override fun customizeCellRenderer(
            tree: JTree,
            value: Any,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean,
        ) {
            when (value) {
                is BranchGroupNode -> {
                    icon = value.group.icon
                    append(value.group.text)
                    append("  ${value.childCount}", SimpleTextAttributes.GRAYED_ATTRIBUTES)

                    rowToolTip = null
                }

                is BranchNode -> {
                    icon = branchIcon(value)
                    val branchNameAttributes = when {
                        value.isCurrent -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                        value.isRemoteOnly -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                        else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                    }
                    val matchingFragments = remoteRunMatchingRanges(value.branchName, searchField.text)
                    if (matchingFragments == null) {
                        append(value.branchName, branchNameAttributes)
                    } else {
                        SpeedSearchUtil.appendColoredFragments(
                            this,
                            value.branchName,
                            matchingFragments,
                            branchNameAttributes,
                            if (value.isRemoteOnly) SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES
                            else SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES,
                        )
                    }
                    value.differingRemoteName?.let { remoteName ->
                        append(" → ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        SpeedSearchUtil.appendColoredFragments(
                            this,
                            remoteName,
                            remoteRunMatchingRanges(remoteName, searchField.text).orEmpty(),
                            SimpleTextAttributes.GRAYED_ATTRIBUTES,
                            SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES,
                        )
                    }
                    if (value.isRemoteOnly) {
                        append(
                            " " + MyBundle.message("teamcity.remote.branch.marker"),
                            SimpleTextAttributes.GRAYED_ATTRIBUTES,
                        )
                    }
                    val pullRequestLine = value.pullRequest?.let { pullRequest -> pullRequest.toolTipText + "\n" }.orEmpty()
                    val remoteLine = if (value.isRemoteOnly) {
                        MyBundle.message("teamcity.window.branch.remote.tooltip") + "\n"
                    } else {
                        ""
                    }
                    val worktreesLine = checkedOutText(value.otherWorktrees)?.let { text -> text + "\n" }.orEmpty()
                    rowToolTip = remoteRunToolTip(
                        pullRequestLine + remoteLine + worktreesLine + MyBundle.message("teamcity.window.branch.tooltip")
                    )
                }

                is BuildNode -> {
                    val status = TeamCityBuildStatusService.getInstance(project).status(value.build.buildId)
                    val isScheduling = isSchedulingInProgress(value.build, status)

                    /* Safe merges carry their own icons instead of the status marks; running gates keep the spinner. */
                    icon = when {
                        isScheduling || (value.build.isSafeMerge && status?.state == BuildState.RUNNING) ->
                            AnimatedIcon.Default.INSTANCE

                        value.build.isSafeMergeDryRun -> safeMergeBuildIcon(isDryRun = true, status)
                        value.build.isSafeMerge -> safeMergeBuildIcon(isDryRun = false, status)
                        else -> buildStatusIcon(status)
                    }
                    if (isScheduling) {
                        append(
                            MyBundle.message("teamcity.build.scheduling.aggregate"),
                            SimpleTextAttributes.GRAYED_ATTRIBUTES,
                        )
                    } else {
                        appendBuildSummary(status)
                    }
                    if (value.build.isSafeMergeDryRun) {
                        append(
                            " · " + MyBundle.message("teamcity.build.safe.merge.dry.run"),
                            SimpleTextAttributes.GRAYED_ATTRIBUTES,
                        )
                    }
                    elapsedStartTimestamp(value.build, status, isScheduling)?.let { startTimestamp ->
                        val elapsed = formatElapsed(System.currentTimeMillis() - startTimestamp)
                        append(
                            " " + MyBundle.message("teamcity.build.elapsed", elapsed),
                            SimpleTextAttributes.GRAYED_ATTRIBUTES
                        )
                    }
                    append(
                        "  ${DateFormatUtil.formatDateTime(value.build.launchTimestamp)}",
                        SimpleTextAttributes.GRAYED_ATTRIBUTES,
                    )

                    rowToolTip = remoteRunBuildToolTip(value.build, status, isScheduling)
                }

                is PendingLaunchNode -> {
                    icon = AnimatedIcon.Default.INSTANCE
                    append(value.progress.stepText, SimpleTextAttributes.GRAYED_ATTRIBUTES)

                    rowToolTip = remoteRunToolTip(MyBundle.message("teamcity.toolwindow.launch.in.progress"))
                }

                is FailedTestNode -> {
                    icon = AllIcons.RunConfigurations.TestFailed
                    val testAttributes = if (value.test.isMuted) {
                        SimpleTextAttributes.GRAYED_ATTRIBUTES
                    } else {
                        SimpleTextAttributes.ERROR_ATTRIBUTES
                    }
                    append(value.test.displayName, testAttributes)
                    value.test.buildTypeName?.let { buildTypeName ->
                        append("  $buildTypeName", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    rowToolTip = remoteRunToolTip(MyBundle.message("teamcity.toolwindow.failed.test.tooltip"))
                }

                is FailedTestClassNode -> {
                    icon = AllIcons.Nodes.Class
                    append(value.classFqName)
                    append(
                        "  " + MyBundle.message("teamcity.build.tests.failed", value.testCount),
                        SimpleTextAttributes.GRAYED_ATTRIBUTES,
                    )
                    rowToolTip = remoteRunToolTip(MyBundle.message("teamcity.toolwindow.failed.test.class.tooltip"))
                }

                is MoreFailedTestsNode -> {
                    icon = buildFailureIcon
                    append(
                        MyBundle.message("teamcity.build.tests.more", value.count),
                        SimpleTextAttributes.GRAYED_ATTRIBUTES
                    )
                    rowToolTip = remoteRunToolTip(MyBundle.message("teamcity.toolwindow.open.build.tooltip"))
                }
            }
        }

        private fun branchIcon(branchNode: BranchNode): Icon {
            val latestBuild = branchNode.children().toList()
                .filterIsInstance<BuildNode>()
                .maxByOrNull { buildNode -> buildNode.build.launchTimestamp }
                ?.build
            val status =
                latestBuild?.let { build -> TeamCityBuildStatusService.getInstance(project).status(build.buildId) }
            val pendingLaunch = branchNode.children().toList().firstNotNullOfOrNull { node ->
                (node as? PendingLaunchNode)?.progress
            }

            return branchRunIndicator(latestBuild, status, pendingLaunch).icon
        }

        private fun appendBuildSummary(status: TeamCityBuildStatus?) {
            val counts = status?.testCounts
            var hasCounts = false

            fun appendCount(count: Int, messageKey: String, attributes: SimpleTextAttributes) {
                if (count <= 0) return
                if (hasCounts) append(", ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append(MyBundle.message(messageKey, count), attributes)
                hasCounts = true
            }

            if (counts != null) {
                appendCount(counts.failed, "teamcity.build.tests.failed", SimpleTextAttributes.ERROR_ATTRIBUTES)
                appendCount(counts.passed, "teamcity.build.tests.passed", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                appendCount(counts.ignored, "teamcity.build.tests.ignored", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                appendCount(counts.muted, "teamcity.build.tests.muted", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }

            if (hasCounts) return

            val fallback = status?.state?.textWithoutTests ?: MyBundle.message("teamcity.build.default.name")
            append(fallback, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        }
    }

}

private val worktreesReloadInterval = 30.seconds

/**
 * Leaves out the project's own checkout, whose branch is marked as the current one.
 */
internal fun withoutCurrentWorktree(
    worktreesByBranch: Map<String, List<BranchWorktree>>,
): Map<String, List<BranchWorktree>> = worktreesByBranch
    .mapValues { (_, worktrees) -> worktrees.filterNot { worktree -> worktree.isCurrent } }
    .filterValues { worktrees -> worktrees.isNotEmpty() }

/**
 * Tells where a branch is checked out, or null if it is not: in the project and in [otherWorktrees],
 * which are named by their folders; their paths are in the tooltip.
 */
internal fun checkoutMarker(isCurrent: Boolean, otherWorktrees: List<BranchWorktree>): String? {
    val currentMarker = if (isCurrent) MyBundle.message("teamcity.current.branch.marker") else null
    val worktreesMarker = if (otherWorktrees.isEmpty()) {
        null
    } else {
        val folderNames = otherWorktrees.joinToString { worktree -> worktree.path.name }
        MyBundle.message("teamcity.worktree.branch.marker", folderNames)
    }

    return listOfNotNull(currentMarker, worktreesMarker).joinToString(" ").ifEmpty { null }
}

/**
 * A tooltip showing [text] as it is, line breaks included: any markup in it is escaped.
 */
internal fun remoteRunToolTip(text: String): HtmlChunk = HtmlChunk.text(text).wrapWith("html")

/**
 * The branch name and the status text come from TeamCity, so they must not be interpreted as HTML.
 */
internal fun remoteRunBuildToolTip(
    build: RememberedTeamCityBuild,
    status: TeamCityBuildStatus?,
    isScheduling: Boolean,
): HtmlChunk {
    val stateText = if (isScheduling) {
        MyBundle.message("teamcity.build.state.scheduling")
    } else {
        status?.state?.text ?: MyBundle.message("teamcity.build.state.unknown")
    }

    val tooltip =
        MyBundle.message("teamcity.build.tooltip", build.branchName, stateText, status?.statusText.orEmpty())
    val safeMergeLine = when {
        build.isSafeMergeDryRun -> MyBundle.message("teamcity.build.tooltip.safe.merge.dry.run")
        build.isSafeMerge -> MyBundle.message("teamcity.build.tooltip.safe.merge")
        else -> null
    }
    val tooltipWithSafeMerge = safeMergeLine?.let { line -> "$line\n$tooltip" } ?: tooltip

    return remoteRunToolTip(tooltipWithSafeMerge.trimEnd())
}

internal fun aggregateBranchActionText(branchName: String?): String =
    if (branchName == null) {
        MyBundle.message("teamcity.toolwindow.launch.text")
    } else {
        MyBundle.message("teamcity.toolwindow.launch.selected.branch.text", branchName)
    }

internal fun safeMergeDryRunBranchActionText(branchName: String?): String =
    if (branchName == null) {
        MyBundle.message("teamcity.toolwindow.safe.merge.dry.run.text")
    } else {
        MyBundle.message("teamcity.toolwindow.safe.merge.dry.run.branch.text", branchName)
    }

/**
 * Renders the rows with badges next to their text: the branches, and the pinned builds.
 *
 * @param pullRequestIcon marks branches with a pull request; by default the GitHub plugin's icon,
 * which is looked up on every rendering, since the plugin can be loaded and unloaded.
 */
internal class RemoteRunBranchCellRenderer(
    private val pullRequestIcon: Icon? = null,
    pinIcon: Icon = AllIcons.General.Pin_tab,
) {
    /**
     * Has its own tooltip in the row: the tree asks the rendered row for the tooltip at the
     * hovered point, translated into the row.
     */
    private val panel = object : JPanel() {
        override fun getToolTipText(event: MouseEvent): String? =
            badgeToolTipTextAt(event.x) ?: super.getToolTipText(event)
    }.apply {
        layout = HorizontalLayout(0)
        isOpaque = true
        border = JBUI.Borders.emptyRight(4)
    }
    private val pullRequestBadge = JBLabel().apply {
        isOpaque = false
    }
    private val reviewBadge = JBLabel().apply {
        isOpaque = false
        border = JBUI.Borders.emptyLeft(2)
    }
    private val unresolvedThreadsBadge = JBLabel(AllIcons.General.Balloon).apply {
        isOpaque = false
        border = JBUI.Borders.emptyLeft(2)
        iconTextGap = JBUI.scale(2)
    }
    private val checkoutMarkerLabel = JBLabel().apply {
        isOpaque = false
    }
    private val pinBadge = JBLabel(pinIcon).apply {
        isOpaque = false
        border = JBUI.Borders.emptyLeft(4)
    }

    /**
     * Anyone can choose the title of a pull request, so it must not be interpreted as HTML, which,
     * unlike a label, this component never does.
     */
    private val pullRequestTitleComponent = SimpleColoredComponent().apply {
        isOpaque = false
        /* No border around the text, so that it is as close to a review icon as the text of a group is. */
        setMyBorder(null)
    }

    /**
     * The tooltips of the badges in the row rendered last; one renderer renders every row.
     */
    private val badgeToolTipTexts = mutableMapOf<JComponent, String>()

    /**
     * @param checkoutMarker tells where the branch is checked out, see [checkoutMarker].
     * @param pullRequestTitleMatches the parts of [pullRequestTitle] the search matched, if any.
     * @param pinToolTipText the tooltip of the pin icon, or null for a row that is not pinned.
     * @param unresolvedThreadCount shown next to the review icon unless it is 0.
     */
    fun render(
        branchComponent: Component,
        hasPullRequest: Boolean,
        checkoutMarker: String?,
        background: Color?,
        toolTip: HtmlChunk?,
        review: RemoteRunReviewBadge? = null,
        pullRequestTitle: String? = null,
        pullRequestTitleForeground: Color? = null,
        pullRequestTitleMatches: List<TextRange>? = null,
        pinToolTipText: String? = null,
        unresolvedThreadCount: Int = 0,
    ): JPanel {
        panel.removeAll()
        panel.background = background
        panel.isOpaque = background != null
        panel.setToolTipText(toolTip)
        badgeToolTipTexts.clear()
        pullRequestBadge.border =
            if (hasPullRequest && checkoutMarker != null) JBUI.Borders.emptyLeft(4) else null
        panel.add(branchComponent)

        if (checkoutMarker != null) {
            checkoutMarkerLabel.text = checkoutMarker
            checkoutMarkerLabel.font = branchComponent.font.deriveFont(Font.ITALIC)
            checkoutMarkerLabel.foreground = branchComponent.foreground
            panel.add(checkoutMarkerLabel)
        }

        if (pinToolTipText != null) {
            badgeToolTipTexts[pinBadge] = pinToolTipText
            panel.add(pinBadge)
        }

        if (hasPullRequest) {
            pullRequestBadge.icon = pullRequestIcon ?: githubPullRequestIcon()
            if (pullRequestBadge.icon != null) panel.add(pullRequestBadge)

            if (review != null) {
                reviewBadge.icon = review.icon
                badgeToolTipTexts[reviewBadge] = review.toolTipText
                panel.add(reviewBadge)
            }

            if (unresolvedThreadCount > 0) {
                unresolvedThreadsBadge.text = unresolvedThreadCount.toString()
                unresolvedThreadsBadge.font = branchComponent.font
                unresolvedThreadsBadge.foreground = pullRequestTitleForeground
                badgeToolTipTexts[unresolvedThreadsBadge] =
                    MyBundle.message("teamcity.window.branch.unresolved.threads.tooltip", unresolvedThreadCount)
                panel.add(unresolvedThreadsBadge)
            }

            if (!pullRequestTitle.isNullOrBlank()) {
                pullRequestTitleComponent.clear()
                /* Only the review icons have enough empty space around them to need no indent. */
                val followsReviewIcon = review != null && unresolvedThreadCount == 0
                pullRequestTitleComponent.border = if (followsReviewIcon) null else JBUI.Borders.emptyLeft(4)
                pullRequestTitleComponent.font = branchComponent.font
                SpeedSearchUtil.appendColoredFragments(
                    pullRequestTitleComponent,
                    pullRequestTitle,
                    pullRequestTitleMatches.orEmpty(),
                    SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, pullRequestTitleForeground),
                    SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, pullRequestTitleForeground),
                )
                panel.add(pullRequestTitleComponent)
            }
        }

        return panel
    }

    /**
     * The tree renders the hovered row before it asks for its tooltip, but does not lay the row
     * out; the badges sit at their preferred widths, so laying the row out again places them.
     */
    private fun badgeToolTipTextAt(x: Int): String? {
        if (badgeToolTipTexts.isEmpty()) return null

        panel.size = panel.preferredSize
        panel.doLayout()
        return badgeToolTipTexts.entries
            .firstOrNull { (badge, _) -> x >= badge.x && x < badge.x + badge.width }
            ?.value
    }
}

internal fun treePathForContextMenuAt(tree: JTree, x: Int, y: Int): TreePath? {
    if (x !in 0 until tree.width) return null

    val path = tree.getClosestPathForLocation(x, y) ?: return null
    val rowBounds = tree.getPathBounds(path) ?: return null

    return path.takeIf { y >= rowBounds.y && y < rowBounds.y + rowBounds.height }
}

/**
 * Right-clicking a row selects it first, so the popup actions apply to the clicked row; right-clicking
 * inside an existing multi-selection keeps it. Either way, the clicked row becomes the first selected
 * path, which is what the actions that handle a single node apply to.
 */
internal fun selectForContextMenu(tree: JTree, clickedPath: TreePath) {
    if (!tree.isPathSelected(clickedPath)) {
        tree.selectionPath = clickedPath
        return
    }

    val otherSelectedPaths = tree.selectionPaths.orEmpty().filter { it != clickedPath }
    tree.selectionPaths = arrayOf(clickedPath) + otherSelectedPaths
}

/**
 * The failed tests covered by the selection: a failed-test row contributes itself, a failed-test
 * class row contributes every test listed under it. Rows of other kinds contribute nothing.
 */
internal fun failedTestsInSelection(tree: JTree): List<FailedTest> =
    tree.selectionPaths.orEmpty().flatMap { path ->
        when (val node = path.lastPathComponent) {
            is FailedTestNode -> listOf(node.test)
            is FailedTestClassNode -> node.children().toList().filterIsInstance<FailedTestNode>().map { it.test }
            else -> emptyList()
        }
    }

/**
 * The builds of the selected build and "more failed tests" rows, without duplicates.
 */
internal fun selectedBuildsInSelection(tree: JTree): List<RememberedTeamCityBuild> =
    tree.selectionPaths.orEmpty().mapNotNull { path ->
        when (val node = path.lastPathComponent) {
            is BuildNode -> node.build
            is MoreFailedTestsNode -> node.build
            else -> null
        }
    }.distinct()

/**
 * The status shown next to a branch icon, summarizing the branch's latest run.
 */
internal enum class BranchRunIndicator(val icon: Icon) {
    NONE(AllIcons.Vcs.Branch),
    REMOTE_RUN_IN_PROGRESS(spinnerWithLetters("RR")),
    DRY_RUN_IN_PROGRESS(spinnerWithLetters("DR")),
    SAFE_MERGE_IN_PROGRESS(spinnerWithLetters("SM")),
    SUCCESS(buildSuccessIcon),
    FAILURE(buildFailureIcon),
}

/**
 * The loading spinner with [letters] in its bottom right corner.
 */
private fun spinnerWithLetters(letters: String): Icon = IconUtil.addText(AnimatedIcon.Default.INSTANCE, letters)

/**
 * @param pendingLaunch the launch in flight for the branch, which has no build yet.
 */
internal fun branchRunIndicator(
    latestBuild: RememberedTeamCityBuild?,
    status: TeamCityBuildStatus?,
    pendingLaunch: TeamCityLaunchProgress?,
): BranchRunIndicator = when {
    pendingLaunch != null ->
        if (pendingLaunch.isSafeMergeDryRun) {
            BranchRunIndicator.DRY_RUN_IN_PROGRESS
        } else {
            BranchRunIndicator.REMOTE_RUN_IN_PROGRESS
        }

    latestBuild == null || status == null -> BranchRunIndicator.NONE
    status.state != BuildState.FINISHED -> when {
        latestBuild.isSafeMergeDryRun -> BranchRunIndicator.DRY_RUN_IN_PROGRESS
        latestBuild.isSafeMerge -> BranchRunIndicator.SAFE_MERGE_IN_PROGRESS
        else -> BranchRunIndicator.REMOTE_RUN_IN_PROGRESS
    }

    status.isSuccessful == true -> BranchRunIndicator.SUCCESS
    else -> BranchRunIndicator.FAILURE
}

/**
 * Uses the same fuzzy matcher as the Git branches popup.
 */
internal fun remoteRunBranchMatcher(query: String): MinusculeMatcher? {
    val trimmedQuery = query.trim()
    if (trimmedQuery.isEmpty() || trimmedQuery == "/") return null

    return NameUtil.buildMatcher("*$trimmedQuery").build()
}

/**
 * The parts of [text] that [query] matches; null when it does not match or the query is blank.
 */
internal fun remoteRunMatchingRanges(text: String, query: String): List<TextRange>? =
    remoteRunBranchMatcher(query)?.match(text)?.map { fragment -> TextRange(fragment.startOffset, fragment.endOffset) }

/**
 * Keeps the branches whose name, remote name or pull request title matches [query].
 */
internal fun filterRemoteRunBranchNames(
    branchNames: List<String>,
    query: String,
    pullRequestTitlesByBranch: Map<String, String> = emptyMap(),
    remoteNamesByBranch: Map<String, String> = emptyMap(),
): List<String> {
    val matcher = remoteRunBranchMatcher(query) ?: return branchNames

    return branchNames.filter { branchName ->
        listOfNotNull(branchName, remoteNamesByBranch[branchName], pullRequestTitlesByBranch[branchName])
            .any { text -> matcher.match(text) != null }
    }
}

/**
 * The branch whose name matches [query] best or, when no name matches, whose remote name does or
 * else whose pull request title does.
 */
internal fun bestMatchingRemoteRunBranchName(
    branchNames: List<String>,
    query: String,
    pullRequestTitlesByBranch: Map<String, String> = emptyMap(),
    remoteNamesByBranch: Map<String, String> = emptyMap(),
): String? {
    val matcher = remoteRunBranchMatcher(query) ?: return null

    return bestMatchingBranchName(branchNames, matcher) { branchName -> branchName }
        ?: bestMatchingBranchName(branchNames, matcher) { branchName -> remoteNamesByBranch[branchName] }
        ?: bestMatchingBranchName(branchNames, matcher) { branchName -> pullRequestTitlesByBranch[branchName] }
}

private fun bestMatchingBranchName(
    branchNames: List<String>,
    matcher: MinusculeMatcher,
    searchedText: (branchName: String) -> String?,
): String? {
    var bestBranchName: String? = null
    var bestMatchingDegree = Int.MIN_VALUE
    var bestMatchStartOffset = Int.MAX_VALUE

    for (branchName in branchNames) {
        val text = searchedText(branchName) ?: continue
        val fragments = matcher.match(text) ?: continue
        val matchingDegree = matcher.matchingDegree(text, false, fragments)
        val matchStartOffset = fragments.first().startOffset

        if (matchingDegree > bestMatchingDegree ||
            matchingDegree == bestMatchingDegree && matchStartOffset < bestMatchStartOffset
        ) {
            bestBranchName = branchName
            bestMatchingDegree = matchingDegree
            bestMatchStartOffset = matchStartOffset
        }
    }

    return bestBranchName
}

/**
 * The groups the branches are listed in, in this order: first the pull requests whose next step is
 * up to their author, the closest to being merged first, then the ones waiting for somebody else,
 * then the finished ones. The groups of open pull requests match the review icons of the rows.
 *
 * @property icon the status icon the branches of the group show, if they show one.
 */
internal enum class RemoteRunBranchGroup(val text: String, val icon: Icon?) {
    READY_TO_MERGE(
        MyBundle.message("teamcity.toolwindow.group.ready.to.merge"),
        CodeOwnersReviewIcons.Approved,
    ),
    CHANGES_REQUESTED(
        MyBundle.message("teamcity.toolwindow.group.changes.requested"),
        CodeOwnersReviewIcons.ChangesRequested,
    ),
    MISSING_REVIEWER(
        MyBundle.message("teamcity.toolwindow.group.missing.reviewers"),
        CodeOwnersReviewIcons.MissingReviewer,
    ),
    MISSING_CODE_OWNERS_COMMENT(
        MyBundle.message("teamcity.toolwindow.group.missing.comment"),
        CodeOwnersReviewIcons.MissingComment,
    ),
    AWAITING_REVIEW(
        MyBundle.message("teamcity.toolwindow.group.awaiting.review"),
        CodeOwnersReviewIcons.AwaitingReview,
    ),
    UNKNOWN_REVIEW(MyBundle.message("teamcity.toolwindow.group.unknown.review"), icon = null),
    MERGED(MyBundle.message("teamcity.toolwindow.group.merged"), CodeOwnersReviewIcons.Merged),
    NO_PULL_REQUEST(MyBundle.message("teamcity.toolwindow.group.no.pull.request"), icon = null),
}

internal fun remoteRunBranchGroup(pullRequest: BranchPullRequest?): RemoteRunBranchGroup = when (pullRequest) {
    null -> RemoteRunBranchGroup.NO_PULL_REQUEST
    is BranchPullRequest.Merged -> RemoteRunBranchGroup.MERGED
    is BranchPullRequest.Open -> when (pullRequest.codeOwnersReview?.let(::codeOwnersReviewIndicator)) {
        CodeOwnersReviewIndicator.APPROVED -> RemoteRunBranchGroup.READY_TO_MERGE
        CodeOwnersReviewIndicator.CHANGES_REQUESTED -> RemoteRunBranchGroup.CHANGES_REQUESTED
        CodeOwnersReviewIndicator.MISSING_REVIEWER -> RemoteRunBranchGroup.MISSING_REVIEWER
        CodeOwnersReviewIndicator.MISSING_COMMENT -> RemoteRunBranchGroup.MISSING_CODE_OWNERS_COMMENT
        CodeOwnersReviewIndicator.AWAITING_REVIEW -> RemoteRunBranchGroup.AWAITING_REVIEW
        null -> RemoteRunBranchGroup.UNKNOWN_REVIEW
    }
}

/**
 * Orders the branches by the status of their pull request, see [RemoteRunBranchGroup]. Every group
 * starts with the current branch, the pending launch and the branches with runs, the latest run
 * first, followed by the remaining local branches and the remote ones, each by name.
 */
internal fun orderRemoteRunBranchNames(
    currentBranchName: String?,
    localBranchNames: List<String>,
    builds: List<RememberedTeamCityBuild>,
    pendingLaunchBranchName: String?,
    remotePullRequestBranchNames: List<String> = emptyList(),
    pullRequestsByBranch: Map<String, BranchPullRequest> = emptyMap(),
): List<String> {
    val latestBuildTimestampByBranch = builds.groupBy { build -> build.branchName }
        .mapValues { (_, branchBuilds) -> branchBuilds.maxOf { build -> build.launchTimestamp } }

    val branchesWithBuilds = (latestBuildTimestampByBranch.keys + listOfNotNull(pendingLaunchBranchName))
        .filter { branchName -> branchName != currentBranchName }
        .distinct()
        .sortedWith(
            compareBy<String> { branchName -> if (branchName == pendingLaunchBranchName) 0 else 1 }
                .thenByDescending { branchName -> latestBuildTimestampByBranch[branchName] ?: Long.MIN_VALUE }
                .thenBy { branchName -> branchName },
        )
    val otherLocalBranches = localBranchNames.asSequence()
        .distinct()
        .filter { branchName ->
            branchName != currentBranchName &&
                branchName !in latestBuildTimestampByBranch &&
                branchName != pendingLaunchBranchName
        }
        .sorted()
        .toList()

    val branchNames = buildList {
        currentBranchName?.let(::add)
        addAll(branchesWithBuilds)
        addAll(otherLocalBranches)
        addAll(remotePullRequestBranchNames.sorted())
    }

    /* The sort is stable, so it keeps the order within every group. */
    return branchNames.distinct()
        .filterNot { branchName -> branchName == MASTER_BRANCH_NAME }
        .sortedBy { branchName -> remoteRunBranchGroup(pullRequestsByBranch[branchName]) }
}

/**
 * The branches listed only because the user has an open pull request for them: they do not exist
 * locally. A branch whose pull request is not resolved yet, or not unambiguously, is left out.
 */
internal fun remotePullRequestBranchNames(
    ownPullRequestBranchNames: Set<String>,
    localBranchNames: List<String>,
    pullRequestsByBranch: Map<String, BranchPullRequest>,
): List<String> = (ownPullRequestBranchNames - localBranchNames.toSet())
    .filter { branchName -> pullRequestsByBranch[branchName] is BranchPullRequest.Open }
    .sorted()

/**
 * The builds the tree shows: the remembered launches plus the fetched branch builds.
 * Remembered launches win for the same build id, since their launch time is the local one.
 */
internal fun mergeRememberedAndFetchedBuilds(
    remembered: List<RememberedTeamCityBuild>,
    fetched: List<RememberedTeamCityBuild>,
): List<RememberedTeamCityBuild> {
    val rememberedBuildIds = remembered.map { build -> build.buildId }.toSet()

    return remembered + fetched.filterNot { build -> build.buildId in rememberedBuildIds }
}

/**
 * Leaves out the builds of branches that are gone: builds outlive the local branch they were
 * launched or fetched for, and would otherwise keep it listed. A branch that does not exist locally
 * keeps its builds while the user has an open pull request for it or while one of them is unfinished.
 */
internal fun buildsOfListedBranches(
    builds: List<RememberedTeamCityBuild>,
    currentBranchName: String?,
    localBranchNames: List<String>,
    remotePullRequestBranchNames: List<String>,
    isUnfinished: (RememberedTeamCityBuild) -> Boolean,
): List<RememberedTeamCityBuild> {
    val listedBranchNames = buildSet {
        currentBranchName?.let(::add)
        addAll(localBranchNames)
        addAll(remotePullRequestBranchNames)
        builds.filter(isUnfinished).mapTo(this) { build -> build.branchName }
    }

    return builds.filter { build -> build.branchName in listedBranchNames }
}

/**
 * The builds that are listed only because the user requested the builds of their branch: neither
 * launched from the IDE nor fetched automatically, as the builds of the checked out branch and of
 * the branches with a pull request are.
 */
internal fun pinnedBuildIds(
    remembered: List<RememberedTeamCityBuild>,
    fetched: List<RememberedTeamCityBuild>,
    requestedBranchNames: Set<String>,
    currentBranchName: String?,
    pullRequestsByBranch: Map<String, BranchPullRequest>,
): Set<String> {
    val pinnedBranchNames = requestedBranchNames.filterTo(mutableSetOf()) { branchName ->
        branchName != currentBranchName && branchName !in pullRequestsByBranch
    }
    val rememberedBuildIds = remembered.map { build -> build.buildId }.toSet()

    return fetched.filter { build -> build.branchName in pinnedBranchNames }
        .map { build -> build.buildId }
        .toSet() - rememberedBuildIds
}

internal data class RemoteRunBranchTreePaths(
    val branchName: String,
    val branchPath: TreePath,
    val nestedPaths: List<TreePath> = emptyList(),
)

/**
 * Remembers which branches are expanded and which of the groups containing them are collapsed, across
 * rebuilds of the tree: branches start collapsed, groups start expanded.
 *
 * @param groupForPath the group shown by the row at the path, or null for rows of other kinds.
 * @param branchNameForPath the branch shown by the row at the path, or null for rows of other kinds.
 */
internal class RemoteRunBranchExpansionState(
    private val tree: JTree,
    private val groupForPath: (TreePath) -> RemoteRunBranchGroup? = { null },
    private val branchNameForPath: (TreePath) -> String?,
) {
    private val expandedBranchNames = mutableSetOf<String>()
    private val collapsedGroups = mutableSetOf<RemoteRunBranchGroup>()
    private var isRestoringTree = false

    /**
     * While every group is shown regardless of [collapsedGroups], collapsing one is not remembered.
     */
    private var areAllGroupsShown = false

    init {
        tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) {
                rememberExpansion(event.path, isExpanded = true)
            }

            override fun treeCollapsed(event: TreeExpansionEvent) {
                rememberExpansion(event.path, isExpanded = false)
            }
        })
    }

    private fun rememberExpansion(path: TreePath, isExpanded: Boolean) {
        if (isRestoringTree) return

        branchNameForPath(path)?.let { branchName -> setExpanded(branchName, isExpanded) }

        val group = groupForPath(path)
        if (group != null && !areAllGroupsShown) {
            if (isExpanded) collapsedGroups.remove(group) else collapsedGroups.add(group)
        }
    }

    fun isExpanded(branchName: String): Boolean = branchName in expandedBranchNames

    fun setExpanded(branchName: String, isExpanded: Boolean) {
        if (isExpanded) expandedBranchNames.add(branchName) else expandedBranchNames.remove(branchName)
    }

    /**
     * Expands the branches along with the groups containing them.
     */
    fun expandBranches(branches: List<RemoteRunBranchTreePaths>) {
        groupPaths(branches).mapNotNull(groupForPath).forEach(collapsedGroups::remove)
        setBranchesExpanded(branches, isExpanded = true)
    }

    /**
     * Collapses the branches, but keeps the groups containing them as they are.
     */
    fun collapseBranches(branches: List<RemoteRunBranchTreePaths>) {
        val closedGroupPaths = groupPaths(branches).filterNot(tree::isExpanded)
        setBranchesExpanded(branches, isExpanded = false)
        whileRestoringTree { closedGroupPaths.forEach(tree::collapsePath) }
    }

    private fun setBranchesExpanded(branches: List<RemoteRunBranchTreePaths>, isExpanded: Boolean) {
        val root = tree.model.root as DefaultMutableTreeNode
        tree.expandPath(TreePath(root.path))

        whileRestoringTree {
            branches.forEach { branchPaths ->
                setExpanded(branchPaths.branchName, isExpanded)
                if (isExpanded) tree.expandPath(branchPaths.branchPath) else tree.collapsePath(branchPaths.branchPath)
            }
        }
    }

    /**
     * @param showAllGroups expands every group; the collapsed ones are collapsed again by the next
     * rebuild without it.
     */
    fun restoreAfterRebuild(showAllGroups: Boolean = false, rebuild: () -> List<RemoteRunBranchTreePaths>) {
        areAllGroupsShown = showAllGroups

        whileRestoringTree {
            val branches = rebuild()
            val groupPaths = groupPaths(branches)
            groupPaths.forEach(tree::expandPath)

            branches.forEach { branchPaths ->
                if (!isExpanded(branchPaths.branchName)) return@forEach

                tree.expandPath(branchPaths.branchPath)
                branchPaths.nestedPaths.forEach(tree::expandPath)
            }

            /* Expanding or collapsing a path expands all of its parents, so the groups are collapsed last. */
            if (!showAllGroups) {
                groupPaths.filter { path -> groupForPath(path) in collapsedGroups }.forEach(tree::collapsePath)
            }
        }
    }

    private fun groupPaths(branches: List<RemoteRunBranchTreePaths>): List<TreePath> =
        branches.mapNotNull { branchPaths -> branchPaths.branchPath.parentPath }
            .distinct()
            .filter { path -> groupForPath(path) != null }

    /**
     * Expansion changes made by [action] are not the user's choice, so they are not remembered.
     */
    private fun whileRestoringTree(action: () -> Unit) {
        val wasRestoringTree = isRestoringTree
        isRestoringTree = true
        try {
            action()
        } finally {
            isRestoringTree = wasRestoringTree
        }
    }
}
