package org.jetbrains.kotlin.test.helper.vcs

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.actions.SetChangesGroupingAction
import com.intellij.openapi.vcs.changes.ui.AsyncChangesTree
import com.intellij.openapi.vcs.changes.ui.ChangesBrowserBase
import com.intellij.openapi.vcs.changes.ui.ChangesBrowserNode
import com.intellij.openapi.vcs.changes.ui.ChangesBrowserNodeRenderer
import com.intellij.openapi.vcs.changes.ui.ChangesGroupingPolicy
import com.intellij.openapi.vcs.changes.ui.ChangesGroupingPolicyFactory
import com.intellij.openapi.vcs.changes.ui.ChangesTree
import com.intellij.openapi.vcs.changes.ui.SimpleChangesGroupingPolicy
import com.intellij.openapi.vcs.changes.ui.StaticFilePath
import com.intellij.openapi.vcs.changes.ui.TagChangesBrowserNode
import com.intellij.ui.SimpleTextAttributes
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration
import javax.swing.Icon
import javax.swing.tree.DefaultTreeModel

/**
 * Files produced by the test generator (`./gradlew generateTests`) live in `tests-gen` source roots.
 */
internal fun isGeneratedTestPath(path: String): Boolean =
    path.contains("/tests-gen/")

/**
 * Test data lives in `testData` directories by convention. Roots configured in the plugin settings
 * (the ones the test data editor works with) are taken into account as well, in case they are named differently.
 */
internal fun isTestDataPath(path: String, configuredRoots: Collection<String>): Boolean =
    path.contains("/testData/") || configuredRoots.any { root -> path == root || path.startsWith("$root/") }

/**
 * Groups of files that can be moved into a separate collapsed node in changes trees
 * (Git log commit details, Commit tool window, shelf, etc.), so they don't drown out hand-written changes.
 *
 * Each group is toggled via "Group By | ..." in the tree's toolbar. Within a group node, the other selected groupings
 * (module, directory, ...) still apply. Matching is purely path-based, so it also works for deleted files and files
 * from old revisions in the Git log.
 *
 * The declaration order is the order of the group nodes in the tree.
 */
internal enum class CollapsedChangesGroup(
    /** Must match the `key` of the corresponding `changesGroupingPolicy` extension in `plugin.xml`. */
    val groupingKey: String,
    private val labelKey: String,
    val icon: Icon,
) {
    TEST_DATA(
        groupingKey = "kotlin.compiler.devkit.test.data",
        labelKey = "changes.node.test.data",
        icon = AllIcons.Modules.TestResourcesRoot,
    ) {
        override fun createPathMatcher(project: Project): (String) -> Boolean {
            val configuration = TestDataPathsConfiguration.getInstance(project)
            val configuredRoots = (configuration.testDataFiles + configuration.testDataDirectories).toSet()
            return { path -> isTestDataPath(path, configuredRoots) }
        }
    },

    GENERATED_TESTS(
        groupingKey = "kotlin.compiler.devkit.generated.tests",
        labelKey = "changes.node.generated.tests",
        icon = AllIcons.Modules.GeneratedFolder,
    ) {
        override fun createPathMatcher(project: Project): (String) -> Boolean = ::isGeneratedTestPath
    };

    val label: String
        get() = MyBundle.message(labelKey)

    /** Called once per tree rebuild; the returned matcher is called for every changed file. */
    abstract fun createPathMatcher(project: Project): (String) -> Boolean
}

internal abstract class CollapsedChangesGroupingPolicyFactory(
    private val group: CollapsedChangesGroup,
) : ChangesGroupingPolicyFactory() {
    override fun createGroupingPolicy(project: Project, model: DefaultTreeModel): ChangesGroupingPolicy =
        CollapsedChangesGroupingPolicy(group, group.createPathMatcher(project), model)
}

internal class TestDataChangesGroupingPolicyFactory :
    CollapsedChangesGroupingPolicyFactory(CollapsedChangesGroup.TEST_DATA)

internal class GeneratedTestsChangesGroupingPolicyFactory :
    CollapsedChangesGroupingPolicyFactory(CollapsedChangesGroup.GENERATED_TESTS)

internal abstract class SetCollapsedChangesGroupingAction(
    private val group: CollapsedChangesGroup,
) : SetChangesGroupingAction() {
    override val groupingKey: String
        get() = group.groupingKey

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        super.setSelected(e, state)

        // Toggling a grouping rebuilds the tree, restoring only the selection, so every node ends up collapsed.
        // Expand it the same way as when a commit is selected: everything except the collapsed groups.
        val tree = findChangesTree(e) ?: return
        if (tree is AsyncChangesTree) {
            // The rebuild has already been requested by `super.setSelected`, so this runs after it.
            tree.invokeAfterRefresh { tree.expandDefaults() }
        } else {
            tree.expandDefaults()
        }
    }

    private fun findChangesTree(e: AnActionEvent): ChangesTree? =
        e.getData(ChangesBrowserBase.DATA_KEY)?.viewer
            ?: e.getData(PlatformCoreDataKeys.CONTEXT_COMPONENT) as? ChangesTree
}

internal class SetTestDataChangesGroupingAction :
    SetCollapsedChangesGroupingAction(CollapsedChangesGroup.TEST_DATA)

internal class SetGeneratedTestsChangesGroupingAction :
    SetCollapsedChangesGroupingAction(CollapsedChangesGroup.GENERATED_TESTS)

private class CollapsedChangesGroupingPolicy(
    private val group: CollapsedChangesGroup,
    private val matchesPath: (String) -> Boolean,
    model: DefaultTreeModel,
) : SimpleChangesGroupingPolicy<CollapsedChangesGroup>(model) {
    // The enum entry doubles as the key of the group node in the cache shared by all grouping policies.
    override fun getGroupRootValueFor(nodePath: StaticFilePath, node: ChangesBrowserNode<*>): CollapsedChangesGroup? =
        group.takeIf { matchesPath(nodePath.path) }

    override fun createGroupRootNode(value: CollapsedChangesGroup): ChangesBrowserNode<*> =
        CollapsedGroupNode(value).apply { markAsHelperNode() }
}

private class CollapsedGroupTag(val group: CollapsedChangesGroup) : ChangesBrowserNode.Tag {
    override fun toString(): String = group.label
}

private class CollapsedGroupNode(private val group: CollapsedChangesGroup) : TagChangesBrowserNode(
    CollapsedGroupTag(group),
    SimpleTextAttributes.GRAYED_ATTRIBUTES,
    /* expandByDefault = */ false,
) {
    override fun render(renderer: ChangesBrowserNodeRenderer, selected: Boolean, expanded: Boolean, hasFocus: Boolean) {
        super.render(renderer, selected, expanded, hasFocus)
        renderer.icon = group.icon
    }

    // Nodes of the same class are compared only by this; without it, the order would depend on the order of changes.
    override fun compareUserObjects(o2: Tag): Int =
        group.compareTo((o2 as CollapsedGroupTag).group)
}
